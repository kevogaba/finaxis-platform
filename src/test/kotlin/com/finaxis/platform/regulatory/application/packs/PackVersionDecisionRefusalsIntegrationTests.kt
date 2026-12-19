package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.APPROVED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.PENDING_APPROVAL
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The refusals of the checker's acts on a pack version (#509, the decision service), split from
 * [PackVersionDecisionServiceIntegrationTests] to keep each class under detekt's size budget: the
 * reason's bounds for return and reject (code points, not UTF-16 units), the identity refusals
 * (the author as checker, a system actor) recorded `DENIED`, and the two boundaries of approval's
 * date rules (a predecessor starting the same day, a business date equal to the effective date).
 *
 * Market `XD`, years 2044 (decision P, shared with the decision class; every pack here has its own
 * licence class from the `P5E` prefix). A business date a test moves is put back after it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionDecisionRefusalsIntegrationTests(
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
    private val versions: RegulatoryPackVersionStore,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    /** The owner's connection: the planted rows, the operators and the business dates. */
    private val dsl: DSLContext = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val schema = RegulatorySchemaFixture(dsl, dsl)

    @Test
    fun `return and reject refuse a blank reason, and one over 500 code points`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-blank")
        val checker = tenants.createPlatformOperator("checker-blank")
        val pending = proposeAndSubmit(maker, pack, JAN)
        val tooLong = SMILEY.repeat(PackVersionLimits.MAX_REASON + 1)

        for (reason in listOf("", "   ")) {
            assertEquals(
                RegulatoryPackVersionErrors.REASON_REQUIRED,
                refuse<InvalidOperationException> { returnTo(checker, pending.id, reason) },
            )
            assertEquals(
                RegulatoryPackVersionErrors.REASON_REQUIRED,
                refuse<InvalidOperationException> { rejectWith(checker, pending.id, reason) },
            )
        }
        assertEquals(
            RegulatoryPackVersionErrors.REASON_TOO_LONG,
            refuse<InvalidOperationException> { returnTo(checker, pending.id, tooLong) },
        )
        assertEquals(
            RegulatoryPackVersionErrors.REASON_TOO_LONG,
            refuse<InvalidOperationException> { rejectWith(checker, pending.id, tooLong) },
        )
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    @Test
    fun `return and reject accept a reason of exactly 500 supplementary code points`() {
        val maker = tenants.createPlatformOperator("maker-exact")
        val checker = tenants.createPlatformOperator("checker-exact")
        val exact = SMILEY.repeat(PackVersionLimits.MAX_REASON)
        val returnable = proposeAndSubmit(maker, freshPack(), JAN)
        val rejectable = proposeAndSubmit(maker, freshPack(), JAN)

        val returned = returnTo(checker, returnable.id, exact)
        val rejected = rejectWith(checker, rejectable.id, exact)

        assertEquals(exact, returned.statusReason)
        assertEquals(exact, rejected.statusReason)
    }

    @Test
    fun `return and reject refuse the author as checker, audited DENIED`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-self")
        val pending = proposeAndSubmit(maker, pack, JAN)

        assertEquals(
            RegulatoryPackVersionErrors.CHECKER_IS_AUTHOR,
            refuse<ForbiddenOperationException> { returnTo(maker, pending.id, REASON) },
        )
        assertDenied(RETURN_ACTION, pending.id, RegulatoryPackVersionErrors.CHECKER_IS_AUTHOR)
        assertEquals(
            RegulatoryPackVersionErrors.CHECKER_IS_AUTHOR,
            refuse<ForbiddenOperationException> { rejectWith(maker, pending.id, REASON) },
        )
        assertDenied(REJECT_ACTION, pending.id, RegulatoryPackVersionErrors.CHECKER_IS_AUTHOR)
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    @Test
    fun `reject refuses a system actor, audited DENIED`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-reject-system")
        val pending = proposeAndSubmit(maker, pack, JAN)

        assertEquals(
            RegulatoryPackVersionErrors.SYSTEM_ACTOR,
            refuse<ForbiddenOperationException> { rejectWith(SystemActor.ID, pending.id, REASON) },
        )
        assertDenied(REJECT_ACTION, pending.id, RegulatoryPackVersionErrors.SYSTEM_ACTOR)
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    @Test
    fun `approve refuses a predecessor that starts on the same day as the version`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-same-start")
        val checker = tenants.createPlatformOperator("checker-same-start")
        val pending = proposeAndSubmit(maker, pack, JAN)
        schema.insertVersion(
            pack.id,
            VersionRow(versionNumber = 2, effectiveFrom = JAN).asStatus(APPROVED),
        )

        assertEquals(
            RegulatoryPackVersionErrors.STARTS_BEFORE_PREDECESSOR,
            refuse<InvalidOperationException> { approve(checker, pending.id) },
        )
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    @Test
    fun `approve refuses an effective date equal to the market's current date`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-today")
        val checker = tenants.createPlatformOperator("checker-today")
        val pending = proposeAndSubmit(maker, pack, JAN)

        PackVersionTestSupport.withBusinessDate(tenants, dsl, pack.id, JAN) {
            assertEquals(
                RegulatoryPackVersionErrors.EFFECTIVE_FROM_NOT_FUTURE,
                refuse<InvalidOperationException> { approve(checker, pending.id) },
            )
        }
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    private fun approve(
        checker: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, versionId)) }

    private fun returnTo(
        checker: UUID,
        versionId: UUID,
        reason: String,
    ): RegulatoryPackVersion =
        withRequestContext {
            decisions.returnToDraft(ReturnPackVersionCommand(checker, versionId, reason))
        }

    private fun rejectWith(
        checker: UUID,
        versionId: UUID,
        reason: String,
    ): RegulatoryPackVersion =
        withRequestContext {
            decisions.reject(RejectPackVersionCommand(checker, versionId, reason))
        }

    /** Proposes the full parameter set of [pack] at [effectiveFrom] and submits it. */
    private fun proposeAndSubmit(
        maker: UUID,
        pack: PackRef,
        effectiveFrom: LocalDate,
    ): RegulatoryPackVersion {
        val set = PackVersionTestSupport.everyClassSet(pack.licenceClass)
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, effectiveFrom, "Summary", set),
                )
            }
        return withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
    }

    /** Runs [act], which must refuse with [E], and returns the refusal's code. */
    private inline fun <reified E : ApplicationException> refuse(act: () -> Any): String {
        val refusal = assertFailsWith<E>(block = { act() })
        return refusal.code
    }

    /** The one `DENIED` row of [action] on [versionId] carries [code] as its reason. */
    private fun assertDenied(
        action: String,
        versionId: UUID,
        code: String,
    ) {
        val denied =
            PackVersionTestSupport.auditRows(dsl, action, versionId).filter {
                it.get("outcome", String::class.java) == "DENIED"
            }
        assertEquals(listOf(code), denied.map { it.get("reason", String::class.java) }, action)
    }

    private fun freshPack(): PackRef {
        val licenceClass = "P5E" + counter.incrementAndGet()
        val id =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = licenceClass),
            )
        return PackRef(id, licenceClass)
    }

    /** One pack, as these tests address it. */
    private data class PackRef(
        val id: UUID,
        val licenceClass: String,
    )

    private companion object {
        const val MARKET = "XD"
        const val REGULATOR = "R509"
        const val REASON = "Needs a citation"
        const val SMILEY = "\uD83D\uDE00"
        const val RETURN_ACTION = "regulatory_pack_version.return"
        const val REJECT_ACTION = "regulatory_pack_version.reject"
        val JAN: LocalDate = LocalDate.of(2044, 1, 1)
        val counter = AtomicInteger()
    }
}
