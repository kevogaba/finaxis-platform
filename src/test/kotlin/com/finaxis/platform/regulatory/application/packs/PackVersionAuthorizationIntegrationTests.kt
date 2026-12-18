package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The authorisation of the pack-version acts (#509, decisions B, C and D; CLAUDE.md "A mutation
 * implies its view"): every act without its permission is a named 403 before any lookup, a holder
 * of the code without its view is refused naming the view, the propose and approve permissions
 * are separate, the system actor and a tenant-only administrator are refused.
 *
 * Market `XF`, years 2046 (decision P). Maker and checker are operators of their own; the callers
 * with a narrower grant are bare user accounts that hold nothing platform-wide.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionAuthorizationIntegrationTests(
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
    private val versions: RegulatoryPackVersionStore,
    private val transitionLog: RegulatoryPackVersionTransitionLog,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    private val dsl: DSLContext = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val schema = RegulatorySchemaFixture(dsl, dsl)

    @Test
    fun `every act without its permission is a named 403, for an unknown id as for a real one`() {
        val maker = tenants.createPlatformOperator("maker-named")
        val pack = freshPack()
        val real = pending(maker, pack)
        val nobody = bareUser("nobody")

        for (versionId in listOf(UUID(0, 1), real.id)) {
            for ((code, act) in acts(nobody, pack, versionId)) {
                assertEquals(code, missingPermission(versionId, act), "$code for $versionId")
            }
        }
    }

    @Test
    fun `the code without its view is refused, naming the view`() {
        val maker = tenants.createPlatformOperator("maker-view")
        val pack = freshPack()
        val pendingVersion = pending(maker, pack)
        val proposer = bareUser("proposer-no-view")
        val approver = bareUser("approver-no-view")
        tenants.grantPlatformPermissionsExactly(proposer, PROPOSE_CODE)
        tenants.grantPlatformPermissionsExactly(approver, APPROVE_CODE)

        val watched = pendingVersion.id
        assertEquals(VIEW_CODE, missingPermission(watched) { propose(proposer, pack) })
        assertEquals(VIEW_CODE, missingPermission(watched) { amend(proposer, pack, watched) })
        assertEquals(VIEW_CODE, missingPermission(watched) { approve(approver, watched) })
    }

    @Test
    fun `a holder of propose alone cannot check, and a holder of approve alone cannot propose`() {
        val maker = tenants.createPlatformOperator("maker-split")
        val pack = freshPack()
        val pendingVersion = pending(maker, pack)
        val proposer = bareUser("proposer-only")
        val approver = bareUser("approver-only")
        tenants.grantPlatformPermissionsWithViews(proposer, PROPOSE_CODE)
        tenants.grantPlatformPermissionsWithViews(approver, APPROVE_CODE)

        val watched = pendingVersion.id
        assertEquals(APPROVE_CODE, missingPermission(watched) { returnTo(proposer, watched) })
        assertEquals(APPROVE_CODE, missingPermission(watched) { rejectWith(proposer, watched) })
        assertEquals(APPROVE_CODE, missingPermission(watched) { approve(proposer, watched) })
        assertEquals(PROPOSE_CODE, missingPermission(watched) { propose(approver, pack) })
        assertEquals(PROPOSE_CODE, missingPermission(watched) { amend(approver, pack, watched) })
    }

    @Test
    fun `the system actor is refused on propose and approve, each refusal audited DENIED`() {
        val maker = tenants.createPlatformOperator("maker-system")
        val pack = freshPack()
        val pendingVersion = pending(maker, pack)

        val watched = pendingVersion.id
        assertEquals(
            RegulatoryPackVersionErrors.SYSTEM_ACTOR,
            refusalCode(watched) { propose(SystemActor.ID, pack) },
        )
        assertEquals(
            RegulatoryPackVersionErrors.SYSTEM_ACTOR,
            refusalCode(watched) { approve(SystemActor.ID, watched) },
        )

        val proposeDenied = deniedProposals(pack.id)
        assertEquals(listOf(RegulatoryPackVersionErrors.SYSTEM_ACTOR), proposeDenied.reasons())
        assertEquals(listOf(pack.id.toString()), proposeDenied.packIds())
        val approveDenied = deniedApprovals(watched)
        assertEquals(listOf(RegulatoryPackVersionErrors.SYSTEM_ACTOR), approveDenied.reasons())
    }

    @Test
    fun `a tenant-only administrator of an ordinary tenant holds no platform permission`() {
        val maker = tenants.createPlatformOperator("maker-tenant-only")
        val tenantAdmin = bareUser("tenant-admin")
        tenants.createActiveOrganisation("xf-tenant", tenantAdmin)
        val pack = freshPack()
        val pendingVersion = pending(maker, pack)
        val watched = pendingVersion.id

        assertEquals(PROPOSE_CODE, missingPermission(watched) { propose(tenantAdmin, pack) })
        assertEquals(PROPOSE_CODE, missingPermission(watched) { amend(tenantAdmin, pack, watched) })
    }

    /** Each act of a version, with the code it names first when [actor] lacks it. */
    private fun acts(
        actor: UUID,
        pack: Pack,
        versionId: UUID,
    ): List<Pair<String, () -> Any>> {
        val submit = { withRequestContext { proposals.submit(submitOf(actor, versionId)) } }
        val withdraw = { withRequestContext { proposals.withdraw(withdrawOf(actor, versionId)) } }
        return listOf(
            PROPOSE_CODE to { propose(actor, pack) },
            PROPOSE_CODE to { amend(actor, pack, versionId) },
            PROPOSE_CODE to submit,
            PROPOSE_CODE to withdraw,
            APPROVE_CODE to { returnTo(actor, versionId) },
            APPROVE_CODE to { rejectWith(actor, versionId) },
            APPROVE_CODE to { approve(actor, versionId) },
        )
    }

    /**
     * Runs [act], which must be refused with a named 403 for a missing permission, and returns the
     * code it names. The refusal changes nothing: see [unchangedAfter].
     */
    private fun missingPermission(
        watched: UUID,
        act: () -> Any,
    ): String =
        unchangedAfter(watched) {
            assertFailsWith<MissingPermissionException>(block = { act() }).permissionCode
        }

    /** Runs [act], which must be refused, and returns its code. Changes nothing, as above. */
    private fun refusalCode(
        watched: UUID,
        act: () -> Any,
    ): String =
        unchangedAfter(watched) {
            assertFailsWith<ApplicationException>(block = { act() }).code
        }

    /**
     * Runs [refusal] and asserts that the version [watched] and its transition log are what they
     * were before it (decision D: nothing is written before the check). An unknown id has neither,
     * before or after.
     */
    private fun unchangedAfter(
        watched: UUID,
        refusal: () -> String,
    ): String {
        val before = versions.findById(watched)
        val logBefore = transitionLog.listForVersion(watched).size
        val code = refusal()
        assertEquals(before, versions.findById(watched), "the version changed on a refusal")
        assertEquals(
            logBefore,
            transitionLog.listForVersion(watched).size,
            "the transition log grew on a refusal",
        )
        return code
    }

    private fun propose(
        actor: UUID,
        pack: Pack,
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.propose(
                ProposePackVersionCommand(actor, pack.id, JAN, SUMMARY, everyClass(pack)),
            )
        }

    private fun amend(
        actor: UUID,
        pack: Pack,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.amend(AmendPackVersionCommand(actor, versionId, everyClass(pack)))
        }

    private fun submitOf(
        actor: UUID,
        versionId: UUID,
    ): SubmitPackVersionCommand = SubmitPackVersionCommand(actor, versionId)

    private fun withdrawOf(
        actor: UUID,
        versionId: UUID,
    ): WithdrawPackVersionCommand = WithdrawPackVersionCommand(actor, versionId, REASON)

    private fun returnTo(
        actor: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext {
            decisions.returnToDraft(ReturnPackVersionCommand(actor, versionId, REASON))
        }

    private fun rejectWith(
        actor: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext { decisions.reject(RejectPackVersionCommand(actor, versionId, REASON)) }

    private fun approve(
        actor: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext { decisions.approve(ApprovePackVersionCommand(actor, versionId)) }

    private fun pending(
        maker: UUID,
        pack: Pack,
    ): RegulatoryPackVersion {
        val draft = propose(maker, pack)
        return withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
    }

    private fun everyClass(pack: Pack): List<ProposedParameter> =
        PackVersionTestSupport.everyClassSet(pack.licenceClass)

    /**
     * The `DENIED` propose rows of [packId] written by the system actor, read after the refusal.
     * The refused propose has no version id, so the pack in the row's metadata scopes it.
     */
    private fun deniedProposals(packId: UUID): List<DeniedRow> =
        deniedRows(PROPOSE_ACTION, "metadata_jsonb ->> 'packId'", packId.toString())

    /** The `DENIED` approve rows of [versionId] written by the system actor, after the refusal. */
    private fun deniedApprovals(versionId: UUID): List<DeniedRow> =
        deniedRows(APPROVE_ACTION, "entity_id::text", versionId.toString())

    /**
     * The `DENIED` audit rows of [action] written by the system actor whose [scope] expression
     * equals [scopeValue]. Other classes write rows of the same action into the shared database, so
     * a test names the row it expects by the pack or version it refused.
     */
    private fun deniedRows(
        action: String,
        scope: String,
        scopeValue: String,
    ): List<DeniedRow> =
        dsl
            .fetch(
                "SELECT reason, metadata_jsonb ->> 'packId' AS pack_id FROM public.audit_event " +
                    "WHERE action = ? AND actor_type = 'SYSTEM' AND outcome = 'DENIED' " +
                    "AND $scope = ? ORDER BY event_time",
                action,
                scopeValue,
            ).map {
                DeniedRow(
                    reason = it.get("reason", String::class.java),
                    packId = it.get("pack_id", String::class.java),
                )
            }

    private fun List<DeniedRow>.reasons(): List<String?> = map { it.reason }

    private fun List<DeniedRow>.packIds(): List<String> = map { checkNotNull(it.packId) }

    /** A user account with no grant of any kind, as the owner inserts it. */
    private fun bareUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@platform-operator.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun freshPack(): Pack {
        val licenceClass = "P5F" + counter.incrementAndGet()
        val id =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = licenceClass),
            )
        return Pack(id, licenceClass)
    }

    /** One denied audit row: its stable code and the pack it names. */
    private data class DeniedRow(
        val reason: String?,
        val packId: String?,
    )

    /** One pack, as these tests address it. */
    private data class Pack(
        val id: UUID,
        val licenceClass: String,
    )

    private companion object {
        const val MARKET = "XF"
        const val REGULATOR = "R509"
        const val SUMMARY = "Authorisation summary"
        const val REASON = "Needs a citation"
        const val PROPOSE_CODE = "regulatory_pack.propose"
        const val APPROVE_CODE = "regulatory_pack.approve"
        const val PROPOSE_ACTION = "regulatory_pack_version.propose"
        const val APPROVE_ACTION = "regulatory_pack_version.approve"
        const val VIEW_CODE = "regulatory_pack.view"
        val JAN: LocalDate = LocalDate.of(2046, 1, 1)
        val counter = AtomicInteger()
    }
}
