package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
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
import kotlin.test.assertNotEquals

/**
 * The refusals and the retired-pack rule of the maker's acts (#509, the proposal service), split
 * from [PackVersionProposalServiceIntegrationTests] to keep each class under detekt's size budget:
 * the withdrawal reason's bounds (code points, not UTF-16 units), the summary's and the parameter
 * list's exact bounds, a system actor on amend, submit and withdraw, an effective date the market
 * has passed, and a retired pack's refusals with its withdrawal still open.
 *
 * Market `XC`, years 2043 (decision P, shared with the proposal class: every pack here has its own
 * licence class, from the `P5R` prefix, and every business date a test moves is put back). Packs
 * and versions are planted as the owner where the application role has no grant.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionProposalRefusalsIntegrationTests(
    private val proposals: PackVersionProposalService,
    private val transitionLog: RegulatoryPackVersionTransitionLog,
    private val dsl: DSLContext,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    private val ownerDsl = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val schema = RegulatorySchemaFixture(dsl, ownerDsl)

    @Test
    fun `withdraw refuses a blank or over-long reason and keeps 500 supplementary characters`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-reason")
        val draft = proposeWith(maker, pack, everyClassSet(pack.licenceClass))

        for (reason in listOf("", "   ")) {
            val refusal =
                assertFailsWith<InvalidOperationException> {
                    withRequestContext {
                        proposals.withdraw(WithdrawPackVersionCommand(maker, draft.id, reason))
                    }
                }
            assertEquals(RegulatoryPackVersionErrors.REASON_REQUIRED, refusal.code)
        }
        val tooLong = SMILEY.repeat(PackVersionLimits.MAX_REASON + 1)
        val tooLongRefusal =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    proposals.withdraw(WithdrawPackVersionCommand(maker, draft.id, tooLong))
                }
            }
        assertEquals(RegulatoryPackVersionErrors.REASON_TOO_LONG, tooLongRefusal.code)

        val exact = SMILEY.repeat(PackVersionLimits.MAX_REASON)
        val withdrawn =
            withRequestContext {
                proposals.withdraw(WithdrawPackVersionCommand(maker, draft.id, exact))
            }
        assertEquals(RegulatoryPackVersionStatus.CANCELLED, withdrawn.status)
        assertEquals(exact, withdrawn.statusReason)
    }

    @Test
    fun `propose accepts a change summary of exactly 2000 supplementary code points`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-summary-exact")
        val summary = SMILEY.repeat(PackVersionLimits.MAX_SUMMARY)

        val version =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(
                        maker,
                        pack.id,
                        FROM_JULY,
                        summary,
                        everyClassSet(pack.licenceClass),
                    ),
                )
            }

        assertEquals(summary, version.changeSummary)
    }

    @Test
    fun `propose accepts exactly 100 parameters and refuses only on the catalogue`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-hundred")
        val hundred =
            (1..PackVersionLimits.MAX_PARAMETERS).map {
                ProposedParameter("unknown_$it", null, "\"v\"", "CITE-$it")
            }

        val refusal =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    proposals.propose(
                        ProposePackVersionCommand(maker, pack.id, FROM_JULY, "Hundred", hundred),
                    )
                }
            }

        assertNotEquals(RegulatoryPackVersionErrors.TOO_MANY_PARAMETERS, refusal.code)
    }

    @Test
    fun `submit refuses a version whose effective date the market has since passed`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-passed")
        val set = everyClassSet(pack.licenceClass)
        val draft = proposeWith(maker, pack, set, effectiveFrom = FROM_DECEMBER)

        PackVersionTestSupport.withBusinessDate(
            tenants,
            ownerDsl,
            pack.id,
            FROM_DECEMBER.plusDays(1),
        ) {
            val refusal =
                assertFailsWith<InvalidOperationException> {
                    withRequestContext {
                        proposals.submit(SubmitPackVersionCommand(maker, draft.id))
                    }
                }
            assertEquals(RegulatoryPackVersionErrors.EFFECTIVE_FROM_NOT_FUTURE, refusal.code)
        }
        assertEquals(
            listOf("PROPOSE"),
            transitionLog.listForVersion(draft.id).map { it.transitionName },
        )
    }

    @Test
    fun `a system actor is refused on amend, submit and withdraw, each audited DENIED`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-system")
        val set = everyClassSet(pack.licenceClass)
        val draft = proposeWith(maker, pack, set)

        assertSystemActorRefused {
            withRequestContext {
                proposals.amend(AmendPackVersionCommand(SystemActor.ID, draft.id, set))
            }
        }
        assertSystemActorRefused {
            withRequestContext {
                proposals.submit(
                    SubmitPackVersionCommand(SystemActor.ID, draft.id),
                )
            }
        }
        assertSystemActorRefused {
            withRequestContext {
                proposals.withdraw(
                    WithdrawPackVersionCommand(SystemActor.ID, draft.id, WITHDRAWAL_REASON),
                )
            }
        }

        for (action in listOf(AMEND_ACTION, SUBMIT_ACTION, WITHDRAW_ACTION)) {
            val denied =
                auditRows(action, draft.id).filter {
                    it.get("outcome", String::class.java) == "DENIED"
                }
            assertEquals(
                listOf(RegulatoryPackVersionErrors.SYSTEM_ACTOR),
                denied.map { it.get("reason", String::class.java) },
                action,
            )
        }
        assertEquals(
            listOf("PROPOSE"),
            transitionLog.listForVersion(draft.id).map { it.transitionName },
        )
    }

    @Test
    fun `amend and submit on a retired pack are refused, and withdraw still succeeds`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-retired-pack")
        val set = everyClassSet(pack.licenceClass)
        val draft = proposeWith(maker, pack, set)
        retire(pack.id)
        val changed = set.map { it.copy(sourceCitation = CHANGED_CITATION) }

        val amendRefusal =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    proposals.amend(AmendPackVersionCommand(maker, draft.id, changed))
                }
            }
        assertEquals(RegulatoryPackVersionErrors.PACK_RETIRED, amendRefusal.code)
        val submitRefusal =
            assertFailsWith<ConflictException> {
                withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
            }
        assertEquals(RegulatoryPackVersionErrors.PACK_RETIRED, submitRefusal.code)

        val withdrawn =
            withRequestContext {
                proposals.withdraw(WithdrawPackVersionCommand(maker, draft.id, WITHDRAWAL_REASON))
            }
        assertEquals(RegulatoryPackVersionStatus.CANCELLED, withdrawn.status)
    }

    private fun assertSystemActorRefused(act: () -> Unit) {
        val refusal = assertFailsWith<ForbiddenOperationException>(block = act)
        assertEquals(RegulatoryPackVersionErrors.SYSTEM_ACTOR, refusal.code)
    }

    /** Retires [packId] as the owner, the status a retirement sets (ADR 0060 D3). */
    private fun retire(packId: UUID) {
        ownerDsl
            .update(REGULATORY_PACK)
            .set(REGULATORY_PACK.STATUS, "RETIRED")
            .where(REGULATORY_PACK.ID.eq(packId))
            .execute()
    }

    /** The refusals' pack: a fresh pack of [MARKET] with a licence class of its own. */
    private fun freshPack(): PackRef {
        val licenceClass = "P5R" + counter.incrementAndGet()
        val id =
            schema.insertPackRow(
                PackDraft(
                    marketCode = MARKET,
                    regulator = REGULATOR,
                    licenceClass = licenceClass,
                    name = "Refusal pack $licenceClass",
                ),
            )
        return PackRef(id, licenceClass)
    }

    private fun proposeWith(
        maker: UUID,
        pack: PackRef,
        set: List<ProposedParameter>,
        effectiveFrom: LocalDate = FROM_JULY,
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.propose(
                ProposePackVersionCommand(maker, pack.id, effectiveFrom, "Initial", set),
            )
        }

    /** Every `audit_event` row of [action] on [resourceId], read after the act's commit. */
    private fun auditRows(
        action: String,
        resourceId: UUID,
    ) = dsl
        .fetch(
            "SELECT outcome, severity, reason, organisation_id FROM public.audit_event " +
                "WHERE action = ? AND entity_id = ? ORDER BY event_time",
            action,
            resourceId,
        ).toList()

    /** One planted or proposed pack and its licence class. */
    private data class PackRef(
        val id: UUID,
        val licenceClass: String,
    )

    private companion object {
        const val MARKET = "XC"
        const val REGULATOR = "R509"
        const val AMEND_ACTION = "regulatory_pack_version.amend"
        const val SUBMIT_ACTION = "regulatory_pack_version.submit"
        const val WITHDRAW_ACTION = "regulatory_pack_version.withdraw"
        const val WITHDRAWAL_REASON = "Superseded by a later draft"
        const val CHANGED_CITATION = "ADR 0060 D12 (amended)"
        val FROM_JULY: LocalDate = LocalDate.of(2043, 7, 1)
        val FROM_DECEMBER: LocalDate = LocalDate.of(2043, 12, 1)
        val counter = AtomicInteger()

        /** U+1F600, a supplementary character: two UTF-16 units, one code point. */
        const val SMILEY = "\uD83D\uDE00"

        /**
         * Every parameter the catalogue requires of every licence class (the identity keys), with
         * the valid values of [CatalogueSamples]; an unknown class needs exactly these.
         */
        fun everyClassSet(licenceClass: String): List<ProposedParameter> {
            val every =
                CatalogueSamples
                    .validVersion(RegulatoryLicenceClasses.TIER3A)
                    .filter { parameter ->
                        RegulatoryParameterCatalog
                            .definition(parameter.parameterKey)
                            ?.requiredFor
                            ?.containsAll(RegulatoryLicenceClasses.ALL) == true
                    }
            return if (licenceClass in RegulatoryLicenceClasses.ALL) {
                CatalogueSamples.validVersion(licenceClass)
            } else {
                every
            }
        }
    }
}
