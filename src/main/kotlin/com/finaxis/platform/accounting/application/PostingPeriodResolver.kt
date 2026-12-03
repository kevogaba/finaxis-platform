package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingDates
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.PostingDateClassification
import com.finaxis.platform.accounting.domain.PostingDatePolicy
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.util.UUID

/**
 * Resolves and locks the fiscal period a posting must commit into.
 *
 * Guarantees the linearizable outcome issue #35 requires: a posting either holds a shared lock on
 * an OPEN period for the rest of its transaction, or it fails. Never both, and never a journal
 * committed into a period the same transaction observed as closed.
 *
 * Registered as a bean in
 * [com.finaxis.platform.accounting.config.AccountingModuleConfiguration]. It was deliberately not
 * one until `accounting_fiscal_period` existed: with no [FiscalPeriodStateStore] adapter behind it,
 * a `@Service` here failed application context startup for the whole platform rather than merely
 * for accounting. The store adapter and this wiring therefore landed together.
 *
 * One statement is the whole design. [FiscalPeriodStateStore.lockCoveringForPosting] carries the
 * tenant predicate, the date-range predicate and `FOR SHARE` together, so **the decision is taken
 * from the columns of the very tuple this transaction now holds**. There is no earlier, unlocked
 * answer to be tempted by: an edit that commits before the lock is either re-read by `EvalPlanQual`
 * at `READ COMMITTED`, or refused with `40001` above it, and the posting path runs above it.
 *
 * Note what that does and does not buy. The isolation level supplies none of this — a serializable
 * posting that read the period *without* `FOR SHARE` would happily commit a journal into a period a
 * concurrent close had already closed, because there is only one rw-dependency edge and no cycle
 * for SSI to break. "No journal lands in a period closed before it committed" is a linearizability
 * requirement, and the shared row lock is the entire guarantee. See
 * `docs/adr/0025-serializable-posting-and-the-covering-period-lock.md`.
 *
 * **The same reasoning applies to the tenant business date, and [requireDayStillOpen] is where it
 * is applied.** The close-of-business gate had exactly the shape the period gate had before issue
 * #35: a plain read, decided from a snapshot pinned before a concurrent `startCob` could be seen.
 * It is a locking read too now - taken for a *current-dated* posting, whose admissibility is what
 * rests on the day, and deliberately not for a backdated one, which stays legal while the day is
 * closing and must not make the close wait. Three gates on this path, one mechanism:
 * `docs/adr/0026-real-time-gates-on-the-serializable-posting-path.md`.
 */
class PostingPeriodResolver(
    private val periods: FiscalPeriodStateStore,
    private val businessDates: AccountingBusinessDateLookup,
    private val permissions: AccountingPermissionGuard,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /** Raised when no fiscal period covers the posting date. */
    private companion object {
        // Deliberately aliases rather than re-declares: PostingErrorCodes is the public,
        // documented contract, and a private copy is how the two drift apart. An earlier revision
        // of this file declared "accounting.fiscal_period_closed" here while the public contract
        // said "accounting.period_closed" - a client keying on the published code would never
        // have matched what was actually thrown.
        const val PERIOD_NOT_FOUND = PostingErrorCodes.PERIOD_NOT_FOUND

        val log = LoggerFactory.getLogger(PostingPeriodResolver::class.java)
        const val PERIOD_CLOSED = PostingErrorCodes.PERIOD_CLOSED
        const val PERIOD_NOT_YET_OPEN = PostingErrorCodes.PERIOD_NOT_YET_OPEN
        const val BUSINESS_DATE_UNAVAILABLE = PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE

        const val RESOURCE_TYPE_FISCAL_PERIOD = "FISCAL_PERIOD"
    }

    /**
     * Resolves the accounting dates, gates a backdated posting on
     * [AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD], locks the covering period, and
     * re-validates the freshly read status.
     *
     * A convenience over [resolveDates] followed by [lockAndValidate], kept for callers - and
     * [PostingPeriodResolverTests] - that want the dates and the lock in one call. The posting
     * engine calls the two halves separately: it needs the dates before it claims the source
     * reference (`INV-7`), and must not lock or validate the period at all until it knows the claim
     * is a new request rather than a replay of one already committed.
     *
     * Requires an active transaction: the shared lock it takes must outlive this call and be held
     * until the posting commits.
     */
    fun resolveForPosting(command: ResolvePostingPeriodCommand): ResolvedPostingPeriod {
        val dates = resolveDates(command.organisationId, command.dates)
        return lockAndValidate(command.organisationId, command.actorId, dates, command.source)
    }

    /**
     * Resolves the accounting dates only: no lock, no period lookup, no permission gate, and no
     * open-day gate.
     *
     * Pure with respect to everything but the business-date read: given the same business date and
     * the same caller-supplied dates, it always answers the same [AccountingDates]. That is what
     * lets the posting engine attempt the claim before anything about the period's or the day's
     * current state is consulted - a faithful retry must not fail here merely because the period
     * has since closed or close-of-business has since started (#357). The dates it answers are the
     * ones a *new* posting records; the idempotency fingerprint is of the caller's asserted dates,
     * not of these, so a retry on a later day still matches.
     */
    fun resolveDates(
        organisationId: UUID,
        dates: PostingDateRequest,
    ): AccountingDates {
        val businessDate = requireBusinessDate(organisationId)
        return PostingDatePolicy.derive(dates, businessDate, clock.instant())
    }

    /**
     * Re-reads the business date under a lock, gates a backdated posting on
     * [AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD], locks the period covering [dates], and
     * re-validates the freshly read status.
     *
     * The order is the lock order, and it is not arbitrary: a current-dated posting establishes
     * the day from a row this transaction holds; a backdated one instead takes the break-glass
     * gate against grant rows it holds; and the covering period is locked last, closest to the
     * write. A posting therefore takes exactly one of the first two classes, never both. See ADR
     * 0023 for the whole chain and why it has no cycle.
     *
     * Takes [dates] already resolved by [resolveDates] rather than re-deriving them, so the two
     * calls a new posting makes - one before its claim, one after - never disagree about what the
     * dates are. Requires an active transaction: the shared lock it takes must outlive this call
     * and be held until the posting commits.
     *
     * [source] is required rather than nullable or defaulted, even though only a backdated posting
     * uses it: a caller that could omit it would silently record a break-glass row that no longer
     * names the posting it was exercised for, which is the exact defect
     * [recordPriorPeriodAuthority] now exists to prevent. The compiler refusing the call is the
     * cheapest place to catch that.
     */
    fun lockAndValidate(
        organisationId: UUID,
        actorId: UUID,
        dates: AccountingDates,
        source: AccountingSourceReference,
    ): ResolvedPostingPeriod {
        requireActiveTransaction()

        val classification = PostingDatePolicy.classify(dates.postingDate, dates.businessDate)
        if (classification == PostingDateClassification.CURRENT) {
            requireDayStillOpen(organisationId, dates)
        }
        if (classification == PostingDateClassification.BACKDATED) {
            try {
                permissions.requireBreakGlassPermission(
                    actorId,
                    organisationId,
                    AccountingPermissions.JOURNAL_POST_PRIOR_PERIOD,
                )
            } catch (ex: MissingPermissionException) {
                recordRefusedPriorPeriodAuthority(organisationId, actorId, source, ex)
                throw ex
            }
        }

        val period = periods.lockCoveringForPosting(organisationId, dates.postingDate)
        requireCoveringPeriod(period, dates)

        // The date predicate is inside the locking statement, so a row that comes back is a row
        // this transaction holds FOR SHARE and whose bounds satisfied the predicate at lock time.
        // The bounds check below is now an assertion against the adapter, not a guard against a
        // race: at READ COMMITTED a bounds change makes the statement return no row at all
        // (EvalPlanQual re-evaluates the quals), and above it the statement raises 40001.
        val locked = checkNotNull(period)
        requireCovers(locked, dates)
        requireOpen(locked)

        if (classification == PostingDateClassification.BACKDATED) {
            recordPriorPeriodAuthority(organisationId, actorId, dates, locked, source)
        }

        return ResolvedPostingPeriod(dates, locked, classification)
    }

    /**
     * Records that prior-period authority was exercised on an admissible backdated posting.
     *
     * Deliberately after the period is located, locked and validated, not at the permission check.
     * An earlier revision recorded `SUCCESS` at the gate, before the period was resolved — so a
     * backdated request into a closed or missing period committed a permanent row claiming a
     * successful `journal.post_prior_period` with no journal behind it.
     *
     * Recorded with `recordIndependently` so it survives a rollback of the posting that follows.
     * That is intentional, and it is why the row carries no `reason`: this row means *authority was
     * exercised on a posting the ledger accepted as admissible*, not *a journal was committed*, and
     * the action name says so. An earlier revision stored a constant sentence saying it; no
     * accounting audit row carries prose any more (#366). The journal's own outcome is issue #41's
     * to audit, which is the only place the journal id exists.
     *
     * A serialization failure re-runs the whole posting, and with it this write, so one logical
     * backdated posting can leave one row per attempt — bounded by the retry budget. Each row is
     * true on its own terms: every attempt independently located, locked and validated the period
     * before reaching here. Group by `(actorId, tenantId, sourceModule, sourceReference)` to count
     * authorities exercised rather than rows written.
     *
     * That key, and not the fiscal period with the posting date, is why [source] is carried here
     * at all. `(organisation_id, source_module, source_reference)` is the `INV-7` idempotency
     * identity: identical on every attempt of one logical posting, different for any other. The
     * period and the posting date are not — a batch of corrections backdated by one operator into
     * one period on one date is many exercises of break-glass authority wearing a single tuple, so
     * grouping on it merges them.
     *
     * The posting request's id is not the answer either: `posting_request.id` defaults to
     * `uuidv7()`, and a retry rolls its claim back and re-inserts, so every attempt would carry a
     * fresh one and each row would become its own group — the opposite error, and harder to notice
     * because it looks precise.
     *
     * A row now also answers *which posting* the authority was exercised for, which it could not
     * before at all: an auditor could previously narrow a break-glass use to a period and a date
     * and no further. That is worth having independently of anything to do with retries.
     */
    private fun recordPriorPeriodAuthority(
        organisationId: UUID,
        actorId: UUID,
        dates: AccountingDates,
        period: FiscalPeriodSnapshot,
        source: AccountingSourceReference,
    ) {
        auditService.recordIndependently(
            AccountingAuditCommands.success(
                actorId = actorId,
                organisationId = organisationId,
                action = AccountingAuditActions.JOURNAL_POST_PRIOR_PERIOD,
                resourceType = RESOURCE_TYPE_FISCAL_PERIOD,
                resourceId = period.key.fiscalPeriodId,
                severity = AuditSeverity.HIGH,
                facts =
                    mapOf(
                        AccountingAuditCommands.POSTING_DATE to dates.postingDate.toString(),
                        AccountingAuditCommands.BUSINESS_DATE to dates.businessDate.toString(),
                        AccountingAuditCommands.SOURCE_MODULE to source.sourceModule,
                        AccountingAuditCommands.SOURCE_REFERENCE to source.idempotencyKey,
                    ),
            ),
        )
    }

    /**
     * Records a refused break-glass attempt as `DENIED` (#364), independently, so it survives the
     * rollback the refusal causes. The resource is the posting's source, since no period has been
     * located yet; the row names the missing code and carries no text. Best effort, as in
     * `AccountingControls`: a write failure or a transaction that cannot be opened is logged at
     * `ERROR` (class name and refusal code only) and never replaces the refusal with a 500.
     */
    private fun recordRefusedPriorPeriodAuthority(
        organisationId: UUID,
        actorId: UUID,
        source: AccountingSourceReference,
        refusal: MissingPermissionException,
    ) {
        try {
            auditService.recordIndependently(
                AccountingAuditCommands.denied(
                    actorId = actorId,
                    organisationId = organisationId,
                    action = AccountingAuditActions.JOURNAL_POST_PRIOR_PERIOD,
                    resourceType = source.sourceType,
                    resourceId = source.sourceId,
                    refusalCode = refusal.code,
                    permissionCode = refusal.permissionCode,
                ),
            )
        } catch (ex: DataAccessException) {
            logLostRecord(refusal, ex)
        } catch (ex: TransactionException) {
            logLostRecord(refusal, ex)
        }
    }

    private fun logLostRecord(
        refusal: MissingPermissionException,
        cause: RuntimeException,
    ) {
        log.error(
            "DENIED accounting audit row not recorded for refusal {}: {}",
            refusal.code,
            cause.javaClass.name,
        )
    }

    /**
     * Re-reads the tenant's business date under a shared row lock and re-applies the
     * close-of-business gate to the row this transaction now holds.
     *
     * The window this closes is the one ADR 0026 was written for. `PostingEngine.post` pins the
     * transaction's snapshot at its second statement and resolves the dates from a plain read of
     * `business_date`; a `startCob` committing after that pin is invisible to every later plain
     * read, so a gate decided from that read could only ever re-confirm what the snapshot already
     * said. This is now the only place the open-day gate is applied at all: deriving the dates
     * before the claim no longer applies it, so a replay is answered while the day is closing
     * (#357). Measured on the pinned PostgreSQL, a current-dated journal
     * committed into a day whose close-of-business had already started.
     *
     * A locking read is the whole repair, and it repairs by *failing*: above `READ COMMITTED` a row
     * changed since the snapshot makes this statement raise `40001`, the posting rolls back with
     * its claim, and
     * [com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary] re-runs it at
     * a fresh snapshot, where the day reads `CLOSING` and the posting is refused with
     * `accounting.business_date_not_open`. The isolation level supplies none of that - a
     * serializable posting that read this row *without* `FOR SHARE` commits into a closing day,
     * because there is one rw-dependency edge and no cycle for SSI to break.
     *
     * **Only a current-dated posting takes it, and that is a correctness requirement rather than an
     * optimisation.** A backdated posting is admissible *while the day is closing* - close-of-
     * business must not deadlock corrections - so its admissibility does not rest on this row and
     * it has no business holding it. Taking the lock unconditionally inverted exactly the rule it
     * was added to serve: a long-running correction would have made `startCob` wait behind it and,
     * because PostgreSQL queues incoming requests behind a pending exclusive one, parked every new
     * posting in the tenant behind that wait.
     *
     * **The lock is per tuple, not per column, so an ordinary advance now aborts a current-dated
     * posting too.** ADR 0023 states that trade for the `organisation` row and it is the same one
     * here: any committed change to `business_date` - `startCob`, `advance`, a COB completion, a
     * reopen - conflicts with this `FOR SHARE`. For a posting that is claiming *today*, that is the
     * honest outcome rather than a cost: the day it asserted has moved, the retry resolves against
     * the day that won, and `docs/architecture/accounting-dates-and-periods.md` says so.
     */
    private fun requireDayStillOpen(
        organisationId: UUID,
        dates: AccountingDates,
    ) {
        val locked =
            businessDates.currentBusinessDateForPosting(organisationId)
                ?: throw ConflictException(
                    code = BUSINESS_DATE_UNAVAILABLE,
                    safeDetail = "The organisation has no initialized business date.",
                )
        // An assertion about this transaction, not a race guard, so it is a `check` rather than a
        // published code. Both reads come from one snapshot - `PostingEngine.post` refuses any
        // isolation below `SERIALIZABLE` - so they can only disagree if that guard has stopped
        // working, and a caller has nothing to do about it either way. An earlier revision raised a
        // public `accounting.business_date_changed` here, which was the "published code nothing can
        // raise" defect this module has been caught by once already.
        check(locked.businessDate == dates.businessDate) {
            "The locked business date ${locked.businessDate} disagrees with the resolved " +
                "${dates.businessDate}, which one snapshot makes impossible: the posting path's " +
                "snapshot-isolation guard is not doing its job."
        }
        PostingDatePolicy.requireOpenForPosting(dates.postingDate, locked)
    }

    private fun requireActiveTransaction() {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Resolving a posting period takes a row lock that must be held until commit, so it " +
                "requires an active transaction."
        }
    }

    private fun requireBusinessDate(organisationId: UUID) =
        businessDates.currentBusinessDate(organisationId)
            ?: throw ConflictException(
                code = BUSINESS_DATE_UNAVAILABLE,
                safeDetail = "The organisation has no initialized business date.",
            )

    private fun requireCoveringPeriod(
        locked: FiscalPeriodSnapshot?,
        dates: AccountingDates,
    ) {
        if (locked == null) {
            throw periodNotFound(dates)
        }
    }

    private fun requireCovers(
        period: FiscalPeriodSnapshot,
        dates: AccountingDates,
    ) {
        if (dates.postingDate < period.startDate || dates.postingDate > period.endDate) {
            throw ConflictException(
                code = PERIOD_NOT_FOUND,
                safeDetail = "No open fiscal period covers the posting date.",
            )
        }
    }

    /**
     * A `FUTURE` period gets its own code (#363, COA-14): it is provisioned and not yet opened,
     * which is the opposite situation from a closed one, and the remedy is to open it. Answering
     * `fiscal_period_closed` sent a tenant looking for a reopen that does not apply.
     */
    private fun requireOpen(locked: FiscalPeriodSnapshot) {
        when (locked.status) {
            FiscalPeriodStatus.OPEN -> {
                Unit
            }

            FiscalPeriodStatus.FUTURE -> {
                throw ConflictException(
                    code = PERIOD_NOT_YET_OPEN,
                    safeDetail = "The fiscal period covering the posting date has not been opened.",
                )
            }

            else -> {
                throw ConflictException(
                    code = PERIOD_CLOSED,
                    safeDetail = "The fiscal period covering the posting date is not open.",
                )
            }
        }
    }

    private fun periodNotFound(dates: AccountingDates) =
        ConflictException(
            code = PERIOD_NOT_FOUND,
            safeDetail = "No fiscal period covers the posting date ${dates.postingDate}.",
        )
}

/**
 * Request to resolve and lock the fiscal period for one posting.
 *
 * [source] carries no default, unlike [dates]: it is what a break-glass audit row is grouped by,
 * and a command that could be built without it would record an authority nothing identifies. See
 * [PostingPeriodResolver.lockAndValidate].
 */
data class ResolvePostingPeriodCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val source: AccountingSourceReference,
    val dates: PostingDateRequest = PostingDateRequest(),
)

/** The resolved dates plus the fiscal period now locked for the caller's transaction. */
data class ResolvedPostingPeriod(
    val dates: AccountingDates,
    val period: FiscalPeriodSnapshot,
    val classification: PostingDateClassification,
)
