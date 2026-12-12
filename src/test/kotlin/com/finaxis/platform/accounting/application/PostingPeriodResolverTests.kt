package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingBranchVisibility
import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.PostingDateClassification
import com.finaxis.platform.accounting.domain.PostingDatePolicy
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Resolver behaviour, driven with fakes so the decision logic is testable without a database.
 *
 * The case that matters most is
 * [a period closed under the lock is rejected even when the unlocked lookup saw it open] - the
 * unit-level twin of the S2 concurrency scenario. It is the assertion that proves the decision uses
 * the status read *under the lock* rather than the earlier lookup.
 */
class PostingPeriodResolverTests {
    private val periods = FakeFiscalPeriodStateStore()
    private val businessDates = FakeBusinessDateLookup()
    private val permissions = RecordingPermissionGuard()
    private val audits = RecordingAuditRepositoryForPostingPeriod()
    private val clock = Clock.fixed(RECORDED_AT, ZoneOffset.UTC)
    private val resolver =
        AuditService(audits, clock).let { auditService ->
            PostingPeriodResolver(
                periods,
                businessDates,
                AccountingControls(permissions, NoAmbientContext, auditService),
                auditService,
                clock,
            )
        }

    @AfterEach
    fun clearTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(false)
    }

    @Test
    fun `a current-dated posting into an open period resolves without a permission check`() {
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)

        val resolved = resolver.resolveForPosting(command())

        assertEquals(PostingDateClassification.CURRENT, resolved.classification)
        assertEquals(FiscalPeriodStatus.OPEN, resolved.period.status)
        assertTrue(permissions.required.isEmpty(), "a same-day posting needs no extra permission")
    }

    @Test
    fun `a backdated posting requires the prior-period permission`() {
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)

        resolver.resolveForPosting(command(PostingDateRequest(postingDate = TODAY.minusDays(3))))

        assertEquals(listOf(AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD), permissions.required)
        assertEquals(
            listOf(AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD),
            permissions.breakGlass,
            "the break-glass path must be used, not the ordinary tenant check - the ordinary one " +
                "short-circuits to allow for system actors",
        )
    }

    @Test
    fun `a refused backdated posting leaves one DENIED row through the shared controls`() {
        // #389: the resolver used to keep its own DENIED writer and its own lost-record logger.
        // It now asks AccountingControls, so the row is the same shape as every other refusal:
        // the attempted act's action, the posting's source as the resource, the codes and no text.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)
        permissions.refuseBreakGlass = true

        val refused =
            assertFailsWith<MissingPermissionException> {
                resolver.resolveForPosting(
                    command(PostingDateRequest(postingDate = TODAY.minusDays(3))),
                )
            }

        assertEquals(AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD, refused.permissionCode)
        val denied = audits.saved.single()
        assertEquals(AuditOutcome.DENIED, denied.outcome)
        assertEquals(AccountingAuditActions.JOURNAL_POST_PRIOR_PERIOD, denied.action)
        assertEquals(SOURCE.sourceType, denied.resourceType)
        assertEquals(SOURCE.sourceId.toString(), denied.resourceId)
        assertEquals(
            mapOf(
                "refusalCode" to refused.code,
                "permissionCode" to AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD,
            ),
            denied.metadata,
        )
        assertNull(denied.reason)
        assertEquals(0, periods.lockedCalls, "the period is not locked after the refusal")
    }

    @Test
    fun `exercising prior-period authority is recorded`() {
        // Enforcement without a record is the finding an auditor leads with: this asserts the
        // control and its evidence ship together, and that the row carries the two dates that
        // make it meaningful - what was posted into, and what the tenant's day actually was.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)
        val postingDate = TODAY.minusDays(3)

        resolver.resolveForPosting(command(PostingDateRequest(postingDate = postingDate)))

        val recorded = audits.saved.single()
        assertEquals(AccountingAuditActions.JOURNAL_POST_PRIOR_PERIOD, recorded.action)
        assertEquals(ACTOR_ID.toString(), recorded.actorId)
        assertEquals(ORGANISATION_ID.toString(), recorded.tenantId)
        assertEquals(postingDate.toString(), recorded.metadata["postingDate"])
        assertEquals(TODAY.toString(), recorded.metadata["businessDate"])
        // Nothing was typed, and the action already says what happened: no prose rides along on
        // a row that is kept for seven years and read by audit.view holders (#366).
        assertNull(recorded.reason)
    }

    @Test
    fun `the recorded authority names the posting it was exercised for`() {
        // The two halves of the INV-7 idempotency identity, which is what ADR 0025 tells an
        // auditor to group these rows by. Without them the row identifies only a period and a
        // date, which two different backdated postings by one operator share.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)

        resolver.resolveForPosting(command(PostingDateRequest(postingDate = TODAY.minusDays(3))))

        val recorded = audits.saved.single()
        assertEquals(SOURCE.sourceModule, recorded.metadata["sourceModule"])
        assertEquals(
            SOURCE.idempotencyKey,
            recorded.metadata["sourceReference"],
            "the idempotency key is what posting_request.source_reference holds, so the audit " +
                "row and the claim it was exercised against name the same posting",
        )
    }

    @Test
    fun `a backdated posting keyed by a spaced document number records its authority`() {
        // The key is caller-supplied and the posting contract admits spaces; the real audit
        // factory must too, or this resolution throws inside the posting transaction (#386).
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)
        val spaced = SOURCE.copy(idempotencyKey = "INV 2026/001")

        resolver.resolveForPosting(
            ResolvePostingPeriodCommand(
                ORGANISATION_ID,
                ACTOR_ID,
                spaced,
                PostingDateRequest(postingDate = TODAY.minusDays(3)),
            ),
        )

        val recorded = audits.saved.single()
        assertEquals(AuditOutcome.SUCCESS, recorded.outcome)
        assertEquals("INV 2026/001", recorded.metadata["sourceReference"])
    }

    @Test
    fun `a backdated posting into a closed period records no authority-exercised event`() {
        // The audit says prior-period authority was exercised on an ADMISSIBLE posting, so it must
        // not fire when the posting is rejected. An earlier revision recorded it at the permission
        // check, before the period was resolved - which left a permanent SUCCESS row claiming a
        // prior-period posting that never happened, and recordIndependently means it survives the
        // rollback that follows.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.CLOSED)

        assertFailsWith<ConflictException> {
            resolver.resolveForPosting(
                command(PostingDateRequest(postingDate = TODAY.minusDays(3))),
            )
        }

        assertEquals(
            emptyList(),
            audits.saved,
            "a rejected backdated posting must leave no authority-exercised record",
        )
        assertEquals(
            listOf(AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD),
            permissions.breakGlass,
            "the permission was still checked - only the record is withheld",
        )
    }

    @Test
    fun `an ordinary current-dated posting records nothing`() {
        // The negative control. Without it the assertion above would also pass if the resolver
        // audited every posting, which would bury break-glass use in routine noise.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)

        resolver.resolveForPosting(command())

        assertEquals(emptyList(), audits.saved)
    }

    @Test
    fun `a day closed under the lock is rejected even when the unlocked read saw it open`() {
        // The business-date twin of the period scenario below, and the unit-level statement of
        // issue #125: the decision must come from the row the transaction holds, not from the
        // plain read taken before the claim. Above READ COMMITTED those two are the same snapshot
        // in production, which is exactly why the second read has to lock.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)
        businessDates.locked = closedDay()

        val failure = assertFailsWith<ConflictException> { resolver.resolveForPosting(command()) }

        assertEquals(PostingDatePolicy.BUSINESS_DATE_NOT_OPEN, failure.code)
        assertEquals(1, businessDates.lockedReads, "the decision must use the locking read")
    }

    @Test
    fun `a backdated posting is still admitted while the day is closing`() {
        // Close-of-business must not deadlock corrections. Without this the test above passes for
        // a locking read that refused everything once the day left OPEN, which is a different
        // defect with the same green build.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)
        businessDates.current = closedDay()

        val resolved =
            resolver.resolveForPosting(
                command(PostingDateRequest(postingDate = TODAY.minusDays(3))),
            )

        assertEquals(PostingDateClassification.BACKDATED, resolved.classification)
    }

    @Test
    fun `a business date that disagrees under the lock is an assertion, not a client error`() {
        // One snapshot answers both reads, so a disagreement means the posting path's isolation
        // guard has stopped working - something a caller can do nothing about and must not be
        // handed a published code for. An earlier revision raised a public
        // `accounting.business_date_changed` here, which no production interleaving could reach:
        // the "published code nothing can raise" defect this module was caught by once already.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)
        businessDates.locked =
            AccountingBusinessDate(ORGANISATION_ID, TODAY.plusDays(1), postingAllowed = true)

        assertFailsWith<IllegalStateException> { resolver.resolveForPosting(command()) }
    }

    @Test
    fun `a backdated posting neither reads nor holds the business-date row`() {
        // The rule this enforces is the one the lock was added to serve, and taking it
        // unconditionally inverted it: a backdated correction stays legal while the day is closing,
        // so close-of-business must not queue behind one. A posting that holds the row is a
        // posting a close waits for - and, because PostgreSQL queues incoming requests behind a
        // pending exclusive one, so does every new posting in the tenant.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)

        resolver.resolveForPosting(command(PostingDateRequest(postingDate = TODAY.minusDays(3))))

        assertEquals(
            0,
            businessDates.lockedReads,
            "a backdated posting took the business-date lock, so close-of-business now queues " +
                "behind exactly the corrections it must not deadlock",
        )
    }

    @Test
    fun `a day closed under the lock is refused before the period is ever locked`() {
        // Ordering, not merely outcome. The business date is what the classification rests on, so
        // it is established from a held row before anything is classified, gated or locked - which
        // is also the order ADR 0023's lock chain records.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)
        businessDates.locked = closedDay()

        assertFailsWith<ConflictException> { resolver.resolveForPosting(command()) }

        assertEquals(0, periods.lockedCalls, "the period must not be locked after the day refused")
        assertEquals(emptyList(), permissions.required, "nor any permission checked")
    }

    @Test
    fun `a period closed under the lock is rejected even when the unlocked lookup saw it open`() {
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.CLOSED)

        val failure = assertFailsWith<ConflictException> { resolver.resolveForPosting(command()) }

        assertEquals("accounting.fiscal_period_closed", failure.code)
    }

    @Test
    fun `a period that is provisioned but not yet opened has its own code, not the closed one`() {
        // COA-14: a FUTURE period is not closed, and the remedy is the opposite one (open it).
        // Answering "closed" sent a tenant looking for a reopen that does not apply.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.FUTURE)
        periods.locked = snapshot(FiscalPeriodStatus.FUTURE)

        val failure = assertFailsWith<ConflictException> { resolver.resolveForPosting(command()) }

        assertEquals("accounting.fiscal_period_not_yet_open", failure.code)
    }

    @Test
    fun `a closed period is rejected even for an actor holding the prior-period permission`() {
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.CLOSED)
        periods.locked = snapshot(FiscalPeriodStatus.CLOSED)

        val failure =
            assertFailsWith<ConflictException> {
                resolver.resolveForPosting(
                    command(PostingDateRequest(postingDate = TODAY.minusDays(3))),
                )
            }

        assertEquals(
            "accounting.fiscal_period_closed",
            failure.code,
            "reopening is an explicit audited operation, never an implicit consequence of " +
                "holding a permission",
        )
    }

    @Test
    fun `a posting with no covering period is rejected`() {
        inTransaction()
        periods.covering = null

        val failure = assertFailsWith<ConflictException> { resolver.resolveForPosting(command()) }

        assertEquals("accounting.fiscal_period_not_found", failure.code)
    }

    @Test
    fun `a period whose bounds moved under the lock no longer covers the posting date`() {
        // The unit twin of the coverage race. The lookup found a period covering the posting date,
        // but the snapshot read under the lock has different bounds - someone corrected them and
        // committed in between. Coverage is exactly as stale as status was, so it is re-checked
        // against the locked snapshot; deciding from the lookup would commit a journal into a
        // period that does not contain its posting date.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked =
            snapshot(FiscalPeriodStatus.OPEN).copy(
                startDate = TODAY.plusMonths(1).withDayOfMonth(1),
                endDate = TODAY.plusMonths(1).withDayOfMonth(TODAY.plusMonths(1).lengthOfMonth()),
            )

        val failure = assertFailsWith<ConflictException> { resolver.resolveForPosting(command()) }

        assertEquals("accounting.fiscal_period_not_found", failure.code)
    }

    @Test
    fun `a posting into a locked period is rejected`() {
        // LOCKED is terminal, and distinct from CLOSED: a closed period may be reopened, a locked
        // one may not. Posting must refuse both, so this pins that requireOpen rejects on "not
        // OPEN" rather than on "== CLOSED", which would silently admit postings into locked books.
        inTransaction()
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.LOCKED)

        val failure = assertFailsWith<ConflictException> { resolver.resolveForPosting(command()) }

        assertEquals("accounting.fiscal_period_closed", failure.code)
    }

    @Test
    fun `a missing business date is rejected`() {
        inTransaction()
        businessDates.current = null

        val failure = assertFailsWith<ConflictException> { resolver.resolveForPosting(command()) }

        assertEquals("accounting.business_date_unavailable", failure.code)
    }

    @Test
    fun `resolving outside a transaction fails rather than taking a lock that is released`() {
        periods.covering = snapshot(FiscalPeriodStatus.OPEN)
        periods.locked = snapshot(FiscalPeriodStatus.OPEN)

        assertFailsWith<IllegalStateException> { resolver.resolveForPosting(command()) }
    }

    private fun inTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true)
    }

    private fun command(dates: PostingDateRequest = PostingDateRequest()) =
        ResolvePostingPeriodCommand(ORGANISATION_ID, ACTOR_ID, SOURCE, dates)

    private fun snapshot(status: FiscalPeriodStatus) =
        FiscalPeriodSnapshot(
            key = FiscalPeriodKey(ORGANISATION_ID, PERIOD_ID),
            startDate = TODAY.withDayOfMonth(1),
            endDate = TODAY.withDayOfMonth(TODAY.lengthOfMonth()),
            status = status,
        )

    private fun closedDay() = AccountingBusinessDate(ORGANISATION_ID, TODAY, postingAllowed = false)

    private class FakeFiscalPeriodStateStore : FiscalPeriodStateStore {
        var covering: FiscalPeriodSnapshot? = null
        var locked: FiscalPeriodSnapshot? = null
        var lockedCalls = 0

        override fun findById(key: FiscalPeriodKey) = covering

        override fun findCovering(
            organisationId: UUID,
            postingDate: LocalDate,
        ) = covering

        override fun lockCoveringForPosting(
            organisationId: UUID,
            postingDate: LocalDate,
        ): FiscalPeriodSnapshot? {
            lockedCalls++
            return locked
        }

        override fun lockForStateChange(key: FiscalPeriodKey) = locked

        override fun updateStatus(
            key: FiscalPeriodKey,
            newStatus: FiscalPeriodStatus,
            actorId: UUID,
            reason: String?,
        ) = true
    }

    private class FakeBusinessDateLookup : AccountingBusinessDateLookup {
        var current: AccountingBusinessDate? =
            AccountingBusinessDate(ORGANISATION_ID, TODAY, true)

        /**
         * What the locking re-read answers, defaulting to [current] so that every scenario which
         * does not care about the window behaves as it did before the lock existed.
         */
        var locked: AccountingBusinessDate? = null
        var lockedReads = 0

        override fun currentBusinessDate(organisationId: UUID) = current

        override fun currentBusinessDateForPosting(organisationId: UUID): AccountingBusinessDate? {
            lockedReads++
            return locked ?: current
        }
    }

    private class RecordingPermissionGuard : AccountingPermissionGuard {
        val required = mutableListOf<String>()
        val breakGlass = mutableListOf<String>()
        var refuseBreakGlass = false

        override fun requireTenantPermission(
            actorId: UUID,
            organisationId: UUID,
            permissionCode: String,
        ) {
            required += permissionCode
        }

        override fun requireBreakGlassPermission(
            actorId: UUID,
            organisationId: UUID,
            permissionCode: String,
        ) {
            required += permissionCode
            breakGlass += permissionCode
            if (refuseBreakGlass) {
                throw MissingPermissionException(permissionCode)
            }
        }

        override fun requireBranchPermission(
            actorId: UUID,
            organisationId: UUID,
            branchId: UUID,
            permissionCode: String,
        ) {
            required += permissionCode
        }

        override fun branchVisibility(
            actorId: UUID,
            organisationId: UUID,
            permissionCode: String,
        ): AccountingBranchVisibility {
            required += permissionCode
            return AccountingBranchVisibility.TenantWide
        }
    }

    private companion object {
        val ORGANISATION_ID: UUID = uuidV7()
        val ACTOR_ID: UUID = uuidV7()
        val PERIOD_ID: UUID = uuidV7()
        val SOURCE =
            AccountingSourceReference("savings", "SAVINGS_DEPOSIT", uuidV7(), "dep-resolver")
        val TODAY: LocalDate = LocalDate.of(2026, 8, 31)
        val RECORDED_AT: Instant = Instant.parse("2026-08-31T09:15:00Z")
    }
}

private class RecordingAuditRepositoryForPostingPeriod : AuditEventRepository {
    val saved = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        saved.add(event)
    }
}
