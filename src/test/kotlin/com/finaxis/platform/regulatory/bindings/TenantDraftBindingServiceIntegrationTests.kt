package com.finaxis.platform.regulatory.bindings

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.records.OrganisationRegulatoryBindingRecord
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import com.finaxis.platform.regulatory.application.bindings.RegulatoryBindingErrors
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tenant draft's regulatory binding (#512): [TenantRegulatoryBindings] as implemented by
 * `TenantDraftBindingService`. A draft names a pack, the pack's market and status are checked
 * against the deployment, the tenant's approval activates the binding, and the audit and change
 * rows of each act are written in the act's transaction. Market `XP`, dated in the reserved years
 * 2053 to 2058.
 *
 * Tenants are written as the owner, so no provisioning binds one. Actors are real platform users,
 * because `audit_event` names its actor through a foreign key to `user_account`. Each act runs in
 * its own [TransactionTemplate] transaction, as lifecycle's does. An approval or rejection is made
 * of a tenant in `PENDING_APPROVAL`, the status its checker acts on; a proposal is made of a
 * `DRAFT` or of that same tenant.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantDraftBindingServiceIntegrationTests(
    private val bindings: TenantRegulatoryBindings,
    organisations: OrganisationProvisioningService,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val ownerDsl = database.ownerDsl
    private val support = RegulatoryBindingTestSupport(dsl, ownerDsl)
    private val actors = TenantAdminOrganisationFixture(organisations, dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a draft with a pack inserts one pending binding, one request row and two ADD changes`() {
        val organisation = draft()
        val requester = actor()
        val pack = support.insertPack(MARKET)

        propose(organisation, MARKET, codeOf(pack), requester)

        val pending = pendingOf(organisation)
        assertEquals(pack, pending.packId)
        assertEquals(requester, pending.requestedBy)
        assertNull(pending.effectiveFrom)
        val request = auditRows(REQUEST_ACTION, pending.id).single()
        assertEquals("SUCCESS", request.outcome)
        assertEquals("HIGH", request.severity)
        assertEquals(organisation, request.organisationId)
        val changes = changeRows(pending.id)
        assertEquals(2, changes.size)
        assertTrue(changes.all { it.kind == KIND_ADD })
        assertEquals(setOf("status", "pack_id"), changes.map { it.column }.toSet())
    }

    @Test
    fun `a system actor's proposal is refused binding_system_actor and recorded DENIED`() {
        val organisation = draft()
        val pack = support.insertPack(MARKET)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                propose(organisation, MARKET, codeOf(pack), SystemActor.ID)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, refusal.code)
        val denied = auditRowsOf(organisation, REQUEST_ACTION).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, denied.reason)
        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `a system actor's approval is refused binding_system_actor and recorded DENIED`() {
        val organisation = pendingTenant()
        propose(organisation, MARKET, codeOf(support.insertPack(MARKET)), actor())
        val pending = pendingOf(organisation)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                transactions.execute {
                    bindings.activateForApproval(organisation, MARKET, OPENING, SystemActor.ID)
                }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, refusal.code)
        val denied = auditRowsOf(organisation, APPROVE_ACTION).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, denied.reason)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `a pack of another market is refused binding_market_mismatch`() {
        val organisation = draft()
        val pack = support.insertPack(OTHER_MARKET)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                propose(organisation, MARKET, codeOf(pack), actor())
            }

        assertEquals(RegulatoryBindingErrors.BINDING_MARKET_MISMATCH, refusal.code)
        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `a country the deployment does not serve is refused even with no pack`() {
        val organisation = draft(UNDEPLOYED_MARKET)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                propose(organisation, UNDEPLOYED_MARKET, null, actor())
            }

        assertEquals(RegulatoryBindingErrors.MARKET_NOT_DEPLOYED, refusal.code)
    }

    @Test
    fun `an unknown pack code is refused binding_pack_not_found`() {
        val organisation = draft()

        val refusal =
            assertFailsWith<InvalidOperationException> {
                propose(organisation, MARKET, "no-such-pack-${uuidV7()}", actor())
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PACK_NOT_FOUND, refusal.code)
    }

    @Test
    fun `a retired pack is refused binding_pack_retired`() {
        val organisation = draft()
        val pack = support.insertPack(MARKET)
        retire(pack)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                propose(organisation, MARKET, codeOf(pack), actor())
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PACK_RETIRED, refusal.code)
    }

    @Test
    fun `the platform organisation is refused binding_platform_organisation`() {
        val refusal =
            assertFailsWith<ConflictException> {
                propose(PlatformOrganisation.ID, MARKET, null, actor())
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PLATFORM_ORGANISATION, refusal.code)
    }

    @Test
    fun `an unknown tenant is refused binding_tenant_not_found and writes no audit row`() {
        val unknown = uuidV7()
        val pack = support.insertPack(MARKET)

        val refusal =
            assertFailsWith<ResourceNotFoundException> {
                propose(unknown, MARKET, codeOf(pack), actor())
            }

        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_FOUND, refusal.code)
        assertTrue(auditRowsOf(unknown, REQUEST_ACTION).isEmpty())
    }

    @Test
    fun `a proposal for an ACTIVE tenant is refused tenant_not_operating and recorded DENIED`() {
        val organisation = tenantWithStatus(ACTIVE_STATUS)
        val pack = support.insertPack(MARKET)

        val refusal =
            assertFailsWith<ConflictException> {
                propose(organisation, MARKET, codeOf(pack), actor())
            }

        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_OPERATING, refusal.code)
        val denied = auditRowsOf(organisation, REQUEST_ACTION).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_OPERATING, denied.reason)
        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `an amend by the requester to another pack withdraws the old binding and requests it`() {
        val organisation = draft()
        val requester = actor()
        val first = support.insertPack(MARKET)
        val second = support.insertPack(MARKET)
        propose(organisation, MARKET, codeOf(first), requester)
        val old = pendingOf(organisation)

        propose(organisation, MARKET, codeOf(second), requester)

        val withdrawn = bindingById(old.id)
        assertEquals(RegulatoryBindingStatus.WITHDRAWN, withdrawn.status)
        assertNull(withdrawn.approvedBy)
        assertNotNull(withdrawn.decidedAt)
        assertEquals("SUCCESS", auditRows(WITHDRAW_ACTION, old.id).single().outcome)
        val withdrawal = changeRows(old.id).filter { it.kind == KIND_MODIFY }
        assertEquals(listOf("status"), withdrawal.map { it.column })
        assertNull(withdrawal.single().approvedBy)
        val replacement = pendingOf(organisation)
        assertEquals(second, replacement.packId)
        assertEquals(requester, replacement.requestedBy)
    }

    @Test
    fun `an amend by someone else naming another pack is refused, and its row survives`() {
        val organisation = draft()
        val requester = actor()
        val first = support.insertPack(MARKET)
        val second = support.insertPack(MARKET)
        propose(organisation, MARKET, codeOf(first), requester)
        val pending = pendingOf(organisation)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                propose(organisation, MARKET, codeOf(second), actor())
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PACK_CHANGE_NOT_REQUESTER, refusal.code)
        val denied = auditRows(REQUEST_ACTION, pending.id).single { it.outcome == "DENIED" }
        assertEquals(RegulatoryBindingErrors.BINDING_PACK_CHANGE_NOT_REQUESTER, denied.reason)
        assertEquals(first, pendingOf(organisation).packId)
    }

    @Test
    fun `the requester changes the country and names a pack of the new market, which replaces`() {
        val organisation = draft()
        val requester = actor()
        val first = support.insertPack(MARKET)
        val second = support.insertPack(OTHER_MARKET)
        propose(organisation, MARKET, codeOf(first), requester)
        val old = pendingOf(organisation)
        ownerDsl
            .update(ORGANISATION)
            .set(ORGANISATION.COUNTRY_CODE, OTHER_MARKET)
            .where(ORGANISATION.ID.eq(organisation))
            .execute()

        propose(organisation, OTHER_MARKET, codeOf(second), requester)

        assertEquals(RegulatoryBindingStatus.WITHDRAWN, bindingById(old.id).status)
        val replacement = pendingOf(organisation)
        assertEquals(second, replacement.packId)
        assertEquals(requester, replacement.requestedBy)
    }

    @Test
    fun `proposing the pack already pending again is a no-op with no new audit or change rows`() {
        val organisation = draft()
        val requester = actor()
        val other = actor()
        val pack = support.insertPack(MARKET)
        propose(organisation, MARKET, codeOf(pack), requester)
        val pending = pendingOf(organisation)
        val auditBefore = auditRowsOf(organisation, REQUEST_ACTION).size
        val changesBefore = changeRows(pending.id).size

        propose(organisation, MARKET, codeOf(pack), requester)
        propose(organisation, MARKET, codeOf(pack), other)

        assertEquals(pending.id, pendingOf(organisation).id)
        assertEquals(auditBefore, auditRowsOf(organisation, REQUEST_ACTION).size)
        assertEquals(changesBefore, changeRows(pending.id).size)
    }

    @Test
    fun `an amend that changes the country without a pack is refused binding_market_mismatch`() {
        val organisation = draft()
        val requester = actor()
        propose(organisation, MARKET, codeOf(support.insertPack(MARKET)), requester)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                propose(organisation, OTHER_MARKET, null, requester)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_MARKET_MISMATCH, refusal.code)
    }

    @Test
    fun `submission without a pending binding is refused binding_required`() {
        val organisation = draft()

        val refusal =
            assertFailsWith<ConflictException> {
                transactions.execute { bindings.requireForSubmission(organisation, MARKET) }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_REQUIRED, refusal.code)
    }

    @Test
    fun `submission passes with a pending binding of a pack still ACTIVE`() {
        val organisation = draft()
        val pack = support.insertPack(MARKET)
        propose(organisation, MARKET, codeOf(pack), actor())

        transactions.execute { bindings.requireForSubmission(organisation, MARKET) }

        assertEquals(pack, pendingOf(organisation).packId)
    }

    @Test
    fun `submission re-checks the pack and refuses binding_pack_retired after its retirement`() {
        val organisation = draft()
        val pack = support.insertPack(MARKET)
        propose(organisation, MARKET, codeOf(pack), actor())
        retire(pack)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                transactions.execute { bindings.requireForSubmission(organisation, MARKET) }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PACK_RETIRED, refusal.code)
    }

    @Test
    fun `activation makes the pending binding ACTIVE from the opening date, by the checker`() {
        val organisation = pendingTenant()
        val requester = actor()
        val checker = actor()
        propose(organisation, MARKET, codeOf(support.insertPack(MARKET)), requester)
        val pending = pendingOf(organisation)

        transactions.execute {
            bindings.activateForApproval(organisation, MARKET, OPENING, checker)
        }

        val active = bindingById(pending.id)
        assertEquals(RegulatoryBindingStatus.ACTIVE, active.status)
        assertEquals(OPENING, active.effectiveFrom)
        assertEquals(checker, active.approvedBy)
        assertNull(active.effectiveTo)
        val approved = auditRows(APPROVE_ACTION, pending.id).single()
        assertEquals("SUCCESS", approved.outcome)
        assertEquals("01-03-2054", approved.metadata.getValue("effectiveFrom"))
        assertEquals("TENANT_DRAFT", approved.metadata.getValue("origin"))
        val approval = changeRows(pending.id).filter { it.approvedBy != null }
        assertEquals(setOf("status", "effective_from"), approval.map { it.column }.toSet())
        assertTrue(approval.all { it.approvedBy == checker })
    }

    @Test
    fun `activation with no pending binding is refused binding_required`() {
        val organisation = pendingTenant()
        val approver = actor()

        val refusal =
            assertFailsWith<ConflictException> {
                transactions.execute {
                    bindings.activateForApproval(organisation, MARKET, OPENING, approver)
                }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_REQUIRED, refusal.code)
    }

    @Test
    fun `activation re-checks the pack and refuses binding_pack_retired after its retirement`() {
        val organisation = pendingTenant()
        val pack = support.insertPack(MARKET)
        propose(organisation, MARKET, codeOf(pack), actor())
        val pending = pendingOf(organisation)
        retire(pack)
        val checker = actor()

        val refusal =
            assertFailsWith<InvalidOperationException> {
                transactions.execute {
                    bindings.activateForApproval(organisation, MARKET, OPENING, checker)
                }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PACK_RETIRED, refusal.code)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `activation by the requester is refused checker_is_requester and recorded DENIED`() {
        val organisation = pendingTenant()
        val requester = actor()
        propose(organisation, MARKET, codeOf(support.insertPack(MARKET)), requester)
        val pending = pendingOf(organisation)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                transactions.execute {
                    bindings.activateForApproval(organisation, MARKET, OPENING, requester)
                }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER, refusal.code)
        assertEquals("DENIED", auditRows(APPROVE_ACTION, pending.id).single().outcome)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `activation for an ACTIVE tenant is refused tenant_not_operating and recorded DENIED`() {
        val organisation = tenantWithStatus(ACTIVE_STATUS)
        val checker = actor()

        val refusal =
            assertFailsWith<ConflictException> {
                transactions.execute {
                    bindings.activateForApproval(organisation, MARKET, OPENING, checker)
                }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_OPERATING, refusal.code)
        val denied = auditRowsOf(organisation, APPROVE_ACTION).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_OPERATING, denied.reason)
    }

    @Test
    fun `rejection writes REJECTED with the reason, and the audit row holds only its length`() {
        val organisation = pendingTenant()
        val checker = actor()
        propose(organisation, MARKET, codeOf(support.insertPack(MARKET)), actor())
        val pending = pendingOf(organisation)
        val reason = "The pack is not the one this licence needs."

        transactions.execute { bindings.rejectWithDraft(organisation, checker, reason) }

        val rejected = bindingById(pending.id)
        assertEquals(RegulatoryBindingStatus.REJECTED, rejected.status)
        assertEquals(checker, rejected.approvedBy)
        assertEquals(reason, decisionReasonOf(pending.id))
        val row = auditRows(REJECT_ACTION, pending.id).single()
        assertEquals(reason.length.toString(), row.metadata.getValue("reasonLength"))
        assertNull(row.reason)
        assertTrue(!row.metadataText.contains(reason))
        val decision = changeRows(pending.id).filter { it.approvedBy != null }
        assertEquals(listOf("status"), decision.map { it.column })
        assertEquals(KIND_MODIFY, decision.single().kind)
        assertEquals(checker, decision.single().approvedBy)
    }

    @Test
    fun `rejection by the requester is refused checker_is_requester and recorded DENIED`() {
        val organisation = pendingTenant()
        val requester = actor()
        propose(organisation, MARKET, codeOf(support.insertPack(MARKET)), requester)
        val pending = pendingOf(organisation)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                transactions.execute {
                    bindings.rejectWithDraft(organisation, requester, "a reason")
                }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER, refusal.code)
        val denied = auditRows(REJECT_ACTION, pending.id).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER, denied.reason)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `rejection for an ACTIVE tenant is refused tenant_not_operating and recorded DENIED`() {
        val organisation = tenantWithStatus(ACTIVE_STATUS)
        val rejecter = actor()

        val refusal =
            assertFailsWith<ConflictException> {
                transactions.execute {
                    bindings.rejectWithDraft(organisation, rejecter, "a reason")
                }
            }

        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_OPERATING, refusal.code)
        val denied = auditRowsOf(organisation, REJECT_ACTION).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_OPERATING, denied.reason)
    }

    @Test
    fun `rejecting a tenant with no pending binding leaves it alone`() {
        val organisation = pendingTenant()
        val rejecter = actor()

        transactions.execute { bindings.rejectWithDraft(organisation, rejecter, "unused reason") }

        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `a second proposal racing the first is refused binding_pending_exists`() {
        val organisation = draft()
        val pack = codeOf(support.insertPack(MARKET))
        val first = actor()
        val second = actor()
        val racer = Executors.newSingleThreadExecutor()
        try {
            var racing: Future<Unit>? = null
            // The first proposal inserts its pending row and stays uncommitted. The racing one
            // reads no pending row (READ COMMITTED sees none), inserts, and waits on the first
            // transaction at the pending unique index. Commit only once that wait is visible, so
            // the second insert necessarily fails on the constraint, deterministically.
            transactions.execute {
                bindings.proposeForDraft(organisation, MARKET, pack, first)
                racing = racer.submit<Unit> { propose(organisation, MARKET, pack, second) }
                awaitLockWaiter()
            }

            val failure =
                assertFailsWith<ExecutionException> {
                    checkNotNull(racing).get(WAIT_SECONDS, TimeUnit.SECONDS)
                }
            val refusal = assertIs<ConflictException>(failure.cause)
            assertEquals(RegulatoryBindingErrors.BINDING_PENDING_EXISTS, refusal.code)
            assertEquals(first, pendingOf(organisation).requestedBy)
            assertEquals(1, auditRowsOf(organisation, REQUEST_ACTION).size)
        } finally {
            racer.shutdownNow()
        }
    }

    @Test
    fun `another tenant's pending binding is never seen by this tenant`() {
        val owner = pendingTenant()
        val other = pendingTenant()
        val requester = actor()
        val checker = actor()
        propose(owner, MARKET, codeOf(support.insertPack(MARKET)), requester)
        val pending = pendingOf(owner)

        assertNull(bindings.packCodeOf(other, null))
        val submission =
            assertFailsWith<ConflictException> {
                transactions.execute { bindings.requireForSubmission(other, MARKET) }
            }
        assertEquals(RegulatoryBindingErrors.BINDING_REQUIRED, submission.code)
        val approval =
            assertFailsWith<ConflictException> {
                transactions.execute {
                    bindings.activateForApproval(other, MARKET, OPENING, checker)
                }
            }
        assertEquals(RegulatoryBindingErrors.BINDING_REQUIRED, approval.code)
        transactions.execute { bindings.rejectWithDraft(other, checker, "unused reason") }

        assertEquals(pending.id, pendingOf(owner).id)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `packCodeOf names the pending pack, else the pack in force on the date`() {
        val pendingOrg = draft()
        val pending = support.insertPack(MARKET)
        propose(pendingOrg, MARKET, codeOf(pending), actor())
        assertEquals(codeOf(pending), bindings.packCodeOf(pendingOrg, null))

        val bound = draft()
        val inForce = support.insertPack(MARKET)
        support.insertBinding(
            bound,
            inForce,
            RegulatoryBindingStatus.ACTIVE.name,
            effectiveFrom = LocalDate.of(2054, 1, 1),
        )
        assertEquals(codeOf(inForce), bindings.packCodeOf(bound, LocalDate.of(2054, 6, 1)))
        assertNull(bindings.packCodeOf(bound, LocalDate.of(2053, 6, 1)))
        assertNull(bindings.packCodeOf(bound, null))
        assertNull(bindings.packCodeOf(draft(), LocalDate.of(2054, 6, 1)))
    }

    @Test
    fun `a bound tenant with a pending change shows the pack in force, not the requested one`() {
        val bound = draft()
        val inForce = support.insertPack(MARKET)
        support.insertBinding(
            bound,
            inForce,
            RegulatoryBindingStatus.ACTIVE.name,
            effectiveFrom = LocalDate.of(2054, 1, 1),
        )
        support.insertBinding(
            bound,
            support.insertPack(MARKET),
            PENDING,
            effectiveFrom = LocalDate.of(2054, 7, 1),
        )

        assertEquals(codeOf(inForce), bindings.packCodeOf(bound, LocalDate.of(2054, 6, 1)))
        assertEquals(codeOf(inForce), bindings.packCodeOf(bound, LocalDate.of(2054, 8, 1)))
    }

    /** Runs one proposal in its own transaction, as lifecycle does for a draft write. */
    private fun propose(
        organisation: UUID,
        country: String,
        packCode: String?,
        actor: UUID,
    ) {
        transactions.execute {
            bindings.proposeForDraft(organisation, country, packCode, actor)
        }
    }

    /** Retires [pack] as the owner, so a later check of it refuses `binding_pack_retired`. */
    private fun retire(pack: UUID) {
        ownerDsl
            .update(REGULATORY_PACK)
            .set(REGULATORY_PACK.STATUS, RegulatoryPackStatus.RETIRED.name)
            .where(REGULATORY_PACK.ID.eq(pack))
            .execute()
    }

    /** A tenant of [market] in `DRAFT`, written as the owner. */
    private fun draft(market: String = MARKET): UUID = support.insertOrganisation(market = market)

    /** A tenant of [MARKET] in `PENDING_APPROVAL`, the status its checker acts on. */
    private fun pendingTenant(): UUID = tenantWithStatus(AWAITING_APPROVAL_STATUS)

    /** A tenant of [MARKET] in [status], written as the owner. */
    private fun tenantWithStatus(status: String): UUID =
        support.insertOrganisation(market = MARKET, status = status)

    /** A real platform user, the actor of a binding act. */
    private fun actor(): UUID = actors.createPlatformOperator("binding-${uuidV7()}")

    /**
     * Waits until another transaction waits on a lock that is not granted, which is the racing
     * insert waiting on the first proposal's pending row. Fails after [WAIT_SECONDS], so a test
     * that never races does not hang.
     */
    private fun awaitLockWaiter() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (ownerDsl.fetch(WAITING_LOCK_SQL).isEmpty()) {
            check(System.nanoTime() < deadline) { "the racing proposal never waited on the first" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    /** The code of [packId], read as the owner. */
    private fun codeOf(packId: UUID): String =
        checkNotNull(
            ownerDsl
                .select(REGULATORY_PACK.PACK_CODE)
                .from(REGULATORY_PACK)
                .where(REGULATORY_PACK.ID.eq(packId))
                .fetchSingle()
                .value1(),
        )

    /** The one pending binding of [organisation], read as the owner. */
    private fun pendingOf(organisation: UUID): Binding =
        checkNotNull(pendingOrNull(organisation)) { "no pending binding" }

    /** The pending binding of [organisation], read as the owner, or null. */
    private fun pendingOrNull(organisation: UUID): Binding? =
        ownerDsl
            .selectFrom(ORGANISATION_REGULATORY_BINDING)
            .where(
                ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                    .eq(organisation)
                    .and(ORGANISATION_REGULATORY_BINDING.STATUS.eq(PENDING)),
            ).fetchOne()
            ?.let(::toBinding)

    private fun bindingById(id: UUID): Binding =
        checkNotNull(
            ownerDsl
                .selectFrom(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ID.eq(id))
                .fetchOne()
                ?.let(::toBinding),
        )

    private fun decisionReasonOf(id: UUID): String? =
        ownerDsl
            .select(ORGANISATION_REGULATORY_BINDING.DECISION_REASON)
            .from(ORGANISATION_REGULATORY_BINDING)
            .where(ORGANISATION_REGULATORY_BINDING.ID.eq(id))
            .fetchSingle()
            .value1()

    /** Every `audit_event` row of [action] on [entityId], read as the owner, oldest first. */
    private fun auditRows(
        action: String,
        entityId: UUID,
    ): List<AuditRow> = auditRowsWhere("action = ? AND entity_id = ?", action, entityId)

    /**
     * Every `audit_event` row of [action] under [organisation], including those with no binding
     * id (a refusal of a tenant before any binding), read as the owner, oldest first.
     */
    private fun auditRowsOf(
        organisation: UUID,
        action: String,
    ): List<AuditRow> = auditRowsWhere("organisation_id = ? AND action = ?", organisation, action)

    private fun auditRowsWhere(
        clause: String,
        vararg bindValues: Any,
    ): List<AuditRow> =
        ownerDsl
            .fetch(
                "SELECT outcome, severity, reason, organisation_id, metadata_jsonb::text AS meta " +
                    "FROM public.audit_event WHERE $clause ORDER BY event_time",
                *bindValues,
            ).map {
                AuditRow(
                    outcome = it.get("outcome", String::class.java),
                    severity = it.get("severity", String::class.java),
                    reason = it.get("reason", String::class.java),
                    organisationId = it.get("organisation_id", UUID::class.java),
                    metadataText = it.get("meta", String::class.java),
                )
            }

    /**
     * The configuration change rows of [bindingId], read as the owner, ordered by column. The set
     * spans every act of the binding: its request, then its approval, withdrawal or rejection.
     */
    private fun changeRows(bindingId: UUID): List<ChangeRow> =
        ownerDsl
            .fetch(
                "SELECT column_affected, change_kind, approved_by " +
                    "FROM public.configuration_change WHERE entity_id = ? ORDER BY column_affected",
                bindingId,
            ).map {
                ChangeRow(
                    column = it.get("column_affected", String::class.java),
                    kind = it.get("change_kind", String::class.java),
                    approvedBy = it.get("approved_by", UUID::class.java),
                )
            }

    private fun toBinding(record: OrganisationRegulatoryBindingRecord) =
        Binding(
            id = checkNotNull(record.id),
            organisationId = checkNotNull(record.organisationId),
            packId = checkNotNull(record.packId),
            status = RegulatoryBindingStatus.valueOf(checkNotNull(record.status)),
            requestedBy = checkNotNull(record.requestedBy),
            approvedBy = record.approvedBy,
            effectiveFrom = record.effectiveFrom,
            effectiveTo = record.effectiveTo,
            decidedAt = record.decidedAt,
        )

    /** One binding row as the test reads it. */
    private data class Binding(
        val id: UUID,
        val organisationId: UUID,
        val packId: UUID,
        val status: RegulatoryBindingStatus,
        val requestedBy: UUID,
        val approvedBy: UUID?,
        val effectiveFrom: LocalDate?,
        val effectiveTo: LocalDate?,
        val decidedAt: OffsetDateTime?,
    )

    /** One configuration change row as the test reads it. */
    private data class ChangeRow(
        val column: String,
        val kind: String,
        val approvedBy: UUID?,
    )

    /** One `audit_event` row as the test reads it. */
    private class AuditRow(
        val outcome: String,
        val severity: String,
        val reason: String?,
        val organisationId: UUID,
        val metadataText: String,
    ) {
        /** The metadata's keys mapped to the text of their values. */
        val metadata: Map<String, String> by lazy {
            val node: JsonNode = JSON.readTree(metadataText)
            node.properties().associate { it.key to it.value.asText() }
        }
    }

    private companion object {
        const val MARKET = "XP"
        const val OTHER_MARKET = "XT"
        const val UNDEPLOYED_MARKET = "XW"
        const val PENDING = "PENDING_APPROVAL"
        const val ACTIVE_STATUS = "ACTIVE"
        const val AWAITING_APPROVAL_STATUS = "PENDING_APPROVAL"
        const val KIND_ADD = "ADD"
        const val KIND_MODIFY = "MODIFY"
        const val REQUEST_ACTION = "regulatory_binding.request"
        const val WITHDRAW_ACTION = "regulatory_binding.withdraw"
        const val APPROVE_ACTION = "regulatory_binding.approve"
        const val REJECT_ACTION = "regulatory_binding.reject"
        const val WAITING_LOCK_SQL =
            "SELECT 1 FROM pg_catalog.pg_locks l JOIN pg_catalog.pg_stat_activity a " +
                "ON a.pid = l.pid WHERE NOT l.granted AND l.locktype = 'transactionid' " +
                "AND a.datname = pg_catalog.current_database()"
        const val WAIT_SECONDS = 20L
        const val POLL_MILLIS = 20L
        val OPENING: LocalDate = LocalDate.of(2054, 3, 1)
        val JSON = ObjectMapper()
    }
}
