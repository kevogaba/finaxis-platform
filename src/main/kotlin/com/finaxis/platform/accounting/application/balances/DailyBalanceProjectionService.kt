package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.AccountingDayRollover
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.ProjectionBuildKind
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Builds, rebuilds and proves `gl_account_daily_balance`, the one derived balance projection the
 * accounting foundation approves.
 *
 * **The journal is the system of record and this is not.** Every row here is recomputed from
 * `journal_line` by the documented query, and when the two disagree the journal wins and the
 * projection is rebuilt (`INV-13`). Nothing in the posting path reads or writes it, so a projection
 * that is stale, missing or wrong can delay a report but cannot make a posting wrong.
 *
 * ## Why a build enumerates by business date and rebuilds by posting date
 *
 * The two dates do different jobs. `posting_date` is the day amounts belong to and is this table's
 * grain; `journal_entry.business_date` is the day a posting was *recorded*. Only the second sees a
 * backdated correction, because a correction recorded today into an earlier open period carries
 * today's business date on its header and the earlier date on its lines.
 *
 * So [settleDay] asks *"which series did this tenant move on business date B"*, takes the earliest
 * posting date each was moved on, and **recomputes that series from that date forward**. A
 * backdated correction is therefore repaired by the same code path that handles the day's ordinary
 * postings — there is no separate repair path, because a repair path that runs only when someone
 * notices is how a projection becomes a second ledger that diverges silently.
 *
 * ## Three bounds
 *
 * A carried-forward opening balance makes every later row of a series depend on every earlier one,
 * which is what makes a late arrival expensive. Three things bound it:
 *
 * 1. **The watermark, plus a trailing re-scan behind it.** The window starts at the latest
 *    business date the projection has settled, not at a fixed offset from the day being built, so
 *    a day whose build was never enqueued is caught up by the next build that runs rather than
 *    being skipped forever once the watermark passes it. `advance` takes the `business_date` row
 *    lock exclusively and a current-dated posting holds it shared, so no current-dated posting
 *    straddles the advance — but a *backdated* one takes no lock on that row at all, so one that
 *    read business date `B` before the advance may commit after it.
 *    [AccountingProperties.dailyBalanceTrailingDays] re-scans behind the watermark for that case,
 *    and costs only the series that moved, because the recompute is idempotent by construction.
 * 2. **The oldest open fiscal period** bounds how far back a rebuild can be asked to reach, because
 *    a backdated posting needs an open covering period and a closed one refuses it whatever
 *    permission the actor holds. That bound is a property of the ledger rather than a setting
 *    somebody has to keep right.
 * 3. **A per-tenant advisory lock**, so a retry and a scheduled build cannot interleave on one
 *    series — which matters because a rebuild deletes a series' tail before reinserting it, and the
 *    interleaving window is one in which that series has no rows at all.
 *
 * ## One transaction per day, and what that costs
 *
 * [settleDay] rebuilds every affected series in a single transaction, and holds the tenant's build
 * lock for its whole length. That is the simple choice and it is stated here rather than discovered
 * later: a day that moved many series, or a backdated correction reaching a long way back, makes
 * one long-running transaction that holds the lock and accumulates WAL.
 *
 * It is acceptable because of what the projection is. Per-series transactions would bound the
 * length, but a partial build would then be a state nothing records, and the lock would stop
 * serialising the thing it exists to serialise. One transaction means a failed build leaves the
 * projection exactly as it was, and the retry is the same work rather than a different one. The
 * cost is bounded by the oldest open fiscal period — a closed period refuses the backdated posting
 * that would reach behind it — and the remedy, if a deployment ever needs one, is to close periods
 * promptly rather than to split the transaction.
 *
 * If this does become a problem it will show up as build duration in #53's monitoring, which is the
 * right place to learn it.
 */
@Service
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class DailyBalanceProjectionService(
    private val store: DailyBalanceStore,
    private val journal: LedgerMovementSource,
    private val lock: DailyBalanceProjectionLock,
    private val tenants: AccountingTenantLookup,
    private val permissions: AccountingPermissionGuard,
    private val properties: AccountingProperties,
    private val clock: Clock,
    private val auditService: AuditService,
    private val controls: AccountingControls,
    private val rebuilds: DailyBalanceRebuildLog,
    private val accounts: GlAccountStore,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) : AccountingDayRollover {
    /**
     * Settles the projection for the journals [organisationId] recorded on [businessDate].
     *
     * Runs in one transaction, holding the tenant's build lock for its whole length. Takes no
     * permission check: its caller is the business-date rollover, which is machinery rather than an
     * actor, and there is no actor to check. The operator-facing entry points — [rebuild] and
     * [proveAccount] — do check, and they are the ones a person can reach.
     */
    @Transactional
    override fun settleDay(
        organisationId: UUID,
        businessDate: LocalDate,
    ) {
        telemetry.timedProjectionBuild(ProjectionBuildKind.SETTLE_DAY) {
            lock.lockForBuild(organisationId)
            val currency = requireFunctionalCurrency(organisationId)
            val from = buildWindowStart(organisationId, businessDate) ?: return@timedProjectionBuild
            journal
                .seriesAffectedBetween(organisationId, from, businessDate, currency)
                .groupBy { it.key }
                .map { (key, seen) -> AffectedSeries(key, seen.minOf { it.fromDate }) }
                .groupBy { it.key.accountId }
                .forEach { (accountId, series) -> rebuildAccount(accountId, series, businessDate) }
        }
    }

    /**
     * Rebuilds every affected series of one account, reading the journal **once** for all of them.
     *
     * An account that moved in several branches on a day yields one affected series per branch,
     * and rebuilding each from its own query rescans the account's whole date tail per branch:
     * `branch_id` is an `INCLUDE` payload of `idx_journal_line_account_date`, not a key column, so
     * the scan cannot be narrowed to one branch. One grouped read from the earliest date any of
     * them needs, partitioned here, reads that range once instead of once per branch.
     */
    private fun rebuildAccount(
        accountId: UUID,
        series: List<AffectedSeries>,
        businessDate: LocalDate,
    ) {
        val first = series.minOf { it.fromDate }
        val currency = series.first().key.currencyCode
        val organisationId = series.first().key.organisationId
        val accountCurrency = accountCurrencyOf(organisationId, accountId)
        val byKey =
            journal
                .movementsForAccountFrom(
                    organisationId,
                    accountId,
                    first,
                    currency,
                    accountCurrency,
                ).groupBy { it.key }
        series.forEach { affected ->
            val movements =
                byKey[affected.key]
                    .orEmpty()
                    .filter { !it.postingDate.isBefore(affected.fromDate) }
            rebuildSeries(affected, businessDate, accountCurrency, movements)
        }
    }

    /**
     * The account's own currency (`gl_account.currency_code`, `V48`), which picks the build's read:
     * a foreign-currency account reads `amount` from the journal, a functional-currency one copies
     * its functional sums and stays index-only (ADR 0053 decision 3).
     *
     * The projection row's foreign key refuses any other value, so an absent account is a defect
     * and not a case to guess a currency for.
     */
    private fun accountCurrencyOf(
        organisationId: UUID,
        accountId: UUID,
    ): String =
        checkNotNull(accounts.findById(organisationId, accountId)) {
            "The projection was asked to build an account the chart does not hold."
        }.currencyCode

    /**
     * The earliest business date this build must cover, or null when the tenant has never posted.
     *
     * **Driven by the watermark rather than by a fixed trailing count**, because the two failures
     * a trailing window has to absorb are not both one day wide. A backdated posting straddling
     * the advance is — it commits shortly after the build queried its date — but a *lost* build is
     * not: an enqueue registered after the advance commits is gone if the process dies before the
     * callback runs, and nothing else revisits that day. With a fixed window of one, two such
     * losses leave a day permanently unprojected while a later build advances the watermark past
     * it, and the `business_date >= W` delta can no longer see it. Starting from the watermark
     * instead means every unsettled day is caught up by the next build that runs, however many
     * have accumulated.
     *
     * [AccountingProperties.dailyBalanceTrailingDays] still applies, now as a re-scan *behind* the
     * watermark for the straddling-posting case rather than as the whole window. The reader's
     * guard starts at the same date ([ProjectionWindow.rescanFrom]), so a straggler this build has
     * not yet caught is in the as-of read's delta rather than missing from it (BAL-02).
     *
     * With no watermark the projection has never been built, so the floor is the tenant's earliest
     * journal business date: a cold start over a journal that already holds history is a full
     * backfill, and it has to be, because the watermark it leaves behind claims every journal
     * recorded up to it is projected. That is a one-time cost proportional to the tenant's
     * history, and an operator who does not want it inside a rollover can pay it in advance
     * through [rebuild].
     */
    private fun buildWindowStart(
        organisationId: UUID,
        businessDate: LocalDate,
    ): LocalDate? {
        // The same date the as-of read stops trusting the projection at (`ProjectionWindow`), so
        // the build re-reads exactly what the reader treats as unprojected (BAL-02).
        val floor =
            ProjectionWindow.rescanFrom(
                store.projectionWatermark(organisationId),
                properties.dailyBalanceTrailingDays,
            ) ?: journal.earliestBusinessDate(organisationId)
        return floor?.let { minOf(it, businessDate) }
    }

    /**
     * Rebuilds one account's projection from [fromDate] forward, for an operator repairing drift.
     *
     * Deliberately the same code path [settleDay] uses, so the repair cannot behave differently
     * from the routine build — a repair with its own implementation is a second thing to keep
     * correct, and the one nobody exercises.
     *
     * Guarded by `reconciliation.run`: this is the "prove and repair the ledger's derived state"
     * family, and it is the same authority that runs a control-account proof.
     *
     * The command's reason is mandatory. A blank one is refused with
     * [PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_REQUIRED] and recorded as a `DENIED` audit
     * row, after the permission check (so a stranger learns nothing about the rule) and before the
     * tenant's build lock is taken or anything is read or written. A reason longer than
     * [AccountingControls.MAX_REASON_LENGTH] characters (code points, as the column's
     * `char_length` counts) is refused with
     * [PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_TOO_LONG] at the same point and recorded
     * `DENIED` the same way.
     *
     * The target is checked next, still before the lock and before anything is read or written:
     * an account the tenant does not have is refused with [PostingErrorCodes.GL_ACCOUNT_NOT_FOUND],
     * and a named branch that is not one of the tenant's with
     * [PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION]. Both lookups are tenant-filtered, so another
     * tenant's id reads exactly as an unknown one. Neither refusal is audited and neither writes an
     * evidence row: a malformed target is a bad request, not a missing control, and without the
     * check it would end in a foreign-key violation on the evidence row instead (#387). A
     * branch-less rebuild (a null branch) covers every series of the account and is not checked.
     *
     * An accepted rebuild appends its evidence to `gl_account_daily_balance_rebuild` in the same
     * transaction (#387): who, why, over which account, branch and date, and what it rebuilt. The
     * reason's text lives there and only there; [DailyBalanceRebuildHistoryService] reads it back.
     */
    @Transactional
    fun rebuild(command: RebuildDailyBalancesCommand): Int =
        telemetry.timedProjectionBuild(ProjectionBuildKind.REBUILD) {
            controls.reconcile(command.actorId, command.organisationId)
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                AccountingPermissions.RECONCILIATION_RUN,
            )
            requireReason(command)
            requireTarget(command)
            lock.lockForBuild(command.organisationId)
            val currency = requireFunctionalCurrency(command.organisationId)
            val series =
                store
                    .seriesOf(command.organisationId, command.accountId, command.branchId)
                    .ifEmpty {
                        journal.journalSeriesOf(
                            command.organisationId,
                            command.accountId,
                            command.branchId,
                            currency,
                        )
                    }
            val stamp = repairStamp(command)
            val accountCurrency = accountCurrencyOf(command.organisationId, command.accountId)
            series.forEach {
                rebuildSeries(AffectedSeries(it, command.fromDate), stamp, accountCurrency)
            }
            recordRebuild(command, series.size, stamp)
            series.size
        }

    /** Appends the rebuild's evidence row and its audit row, in the rebuild's transaction. */
    private fun recordRebuild(
        command: RebuildDailyBalancesCommand,
        seriesRebuilt: Int,
        stamp: LocalDate,
    ) {
        // The operator's reason is free text, and the audit row is read by every audit.view
        // holder and kept for seven years, so the row carries its length and not its text
        // (#366). The text goes to the rebuild's own evidence row, read under
        // reconciliation.view (#387).
        rebuilds.record(
            DailyBalanceRebuild(
                organisationId = command.organisationId,
                accountId = command.accountId,
                branchId = command.branchId,
                fromDate = command.fromDate,
                reason = command.reason,
                seriesRebuilt = seriesRebuilt,
                builtForBusinessDate = stamp,
                actorId = command.actorId,
                rebuiltAt = clock.instant(),
            ),
        )
        auditService.record(
            AccountingAuditCommands.success(
                actorId = command.actorId,
                organisationId = command.organisationId,
                branchId = command.branchId,
                action = AccountingAuditActions.DAILY_BALANCE_REBUILD,
                resourceType = RESOURCE_TYPE,
                resourceId = command.accountId,
                severity = AuditSeverity.CRITICAL,
                facts =
                    AccountingAuditCommands.reasonLength(command.reason) +
                        mapOf(
                            AccountingAuditCommands.FROM_DATE to command.fromDate.toString(),
                            AccountingAuditCommands.SERIES_REBUILT to seriesRebuilt.toString(),
                            AccountingAuditCommands.BUILT_FOR_BUSINESS_DATE to stamp.toString(),
                        ),
            ),
        )
    }

    private fun requireReason(command: RebuildDailyBalancesCommand) {
        val attempt =
            ControlAttempt(
                actorId = command.actorId,
                organisationId = command.organisationId,
                action = AccountingAuditActions.DAILY_BALANCE_REBUILD,
                resourceType = RESOURCE_TYPE,
                resourceId = command.accountId,
                // No branch: it is not validated yet, and a foreign one would fail
                // `fk_audit_event_branch` and lose the refusal's record.
                branchId = null,
            )
        controls.requireReason(
            attempt,
            command.reason,
            failure = {
                InvalidOperationException(
                    code = PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_REQUIRED,
                    safeDetail = "A daily-balance rebuild requires a reason.",
                )
            },
            tooLong = {
                AccountingControls.reasonTooLong(
                    PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_TOO_LONG,
                )
            },
        )
    }

    /**
     * Refuses a rebuild whose account or branch is not the tenant's, before anything is locked.
     *
     * Both reads are tenant-filtered, so an id that exists in another tenant is refused exactly as
     * an unknown one, and the codes are the ones the ledger reports use for the same mistake.
     */
    private fun requireTarget(command: RebuildDailyBalancesCommand) {
        if (accounts.findById(command.organisationId, command.accountId) == null) {
            throw ResourceNotFoundException(
                code = PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
                safeDetail = "No such account exists for this organisation.",
            )
        }
        val branchId = command.branchId ?: return
        if (!tenants.branchBelongsTo(command.organisationId, branchId)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
                safeDetail = "The branch does not belong to this organisation.",
            )
        }
    }

    /**
     * The `built_for_business_date` a repair stamps on the rows it replaces.
     *
     * **A repair must never raise the tenant's watermark**, and stamping `command.fromDate` did:
     * that is a *posting* date chosen by the operator, while the watermark is the latest *business*
     * date every account's build has settled. Repairing one account with a recent `fromDate` would
     * assert tenant-wide that journals recorded up to it are projected, and every other account's
     * as-of balance would then silently drop the journals that claim covers but nothing built.
     *
     * So the existing watermark is preserved. `MAX` over the table is unchanged by a row stamped
     * at or below it, which makes the repair invisible to the reader's bound — which is correct,
     * because repairing one account tells the reader nothing new about the rest.
     *
     * Where nothing is projected at all there is no watermark to preserve, and the tenant's
     * earliest journal business date is used: any later value would claim coverage the repair has
     * not established, and this one leaves the reader maximally conservative instead.
     */
    private fun repairStamp(command: RebuildDailyBalancesCommand): LocalDate =
        store.projectionWatermark(command.organisationId)
            ?: journal.earliestBusinessDate(command.organisationId)
            ?: command.fromDate

    /**
     * The projection-versus-journal proof, for one account over one bounded date range.
     *
     * **A sound projection returns an empty list.** The query behind it is a `FULL OUTER JOIN`
     * rather than an inner one, because the two failure directions are opposite and both matter: a
     * day the journal has and the projection does not is a missed build, and a day the projection
     * has and the journal does not is a phantom that would be added into a balance.
     *
     * [query]'s `toDate` is clamped to [provableToDate] before the proof runs, so a range reaching
     * past the build frontier is not reported as drift for days the build has simply not answered
     * yet - see that method's KDoc for why the clamp cannot reuse
     * [ProjectionCheckpointRule]'s guard directly. When the clamp would
     * otherwise push the effective `toDate` before `fromDate` - meaning the whole requested range
     * lies past the frontier - an empty result is returned directly, rather than handing the store
     * a query whose bounds have inverted.
     *
     * This is the backstop and not the mechanism. A projection whose correctness depended on
     * someone running this would be the second independent ledger issue #47 forbids.
     */
    @Transactional(readOnly = true)
    fun proveAccount(query: ProveDailyBalancesQuery): List<ProjectionDrift> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.RECONCILIATION_VIEW,
        )
        requireBoundedRange(query.fromDate, query.toDate)
        return driftOver(query.organisationId, query.accountId, query.fromDate, query.toDate)
    }

    private fun driftOver(
        organisationId: UUID,
        accountId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
    ): List<ProjectionDrift> {
        val provableTo = provableToDate(organisationId, toDate)
        if (provableTo.isBefore(fromDate)) {
            return emptyList()
        }
        return store.drift(organisationId, accountId, fromDate, provableTo)
    }

    /**
     * Both projection proofs over one bounded range, for the scheduled sweep (#362); asks no
     * actor's permission, because its caller is the platform's own job and there is no actor.
     *
     * The same two proofs [proveAccount] and [proveOpeningChain] run, by the same code, so the
     * sweep cannot judge a projection differently from an operator. Only
     * [com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof] may
     * call it (`ScheduledProofRuleTests`): it reads and writes nothing, and the range is bounded
     * like an operator's.
     *
     * **A tenant whose projection has never been built has nothing to prove**, and is reported
     * sound: with no watermark there is no frontier to clamp the drift proof to, so the proof would
     * call every journal line of the window missing from a projection nobody has started. The
     * business-date advance builds it, and the reconciliation then reads the whole balance from the
     * journal, which is correct and no slower than before. Sound is not the same as proven,
     * though, so the answer says so: [ProjectionProof.projectionNotBuilt] is set, and the sweep
     * counts it (#392), so a projection that never got built is visible to an alert (#53) instead
     * of looking exactly like one that was built and checked.
     */
    @Transactional(readOnly = true)
    fun proveAsSystem(
        organisationId: UUID,
        accountId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
    ): ProjectionProof {
        requireBoundedRange(fromDate, toDate)
        if (store.projectionWatermark(organisationId) == null) {
            return ProjectionProof(emptyList(), emptyList(), projectionNotBuilt = true)
        }
        return ProjectionProof(
            drift = driftOver(organisationId, accountId, fromDate, toDate),
            openingChainBreaks =
                store.openingChainBreaks(organisationId, accountId, fromDate, toDate),
        )
    }

    /**
     * The latest date [proveAccount] may safely compare against the journal, never later than
     * [toDate] - and possibly earlier than the query's `fromDate`, which [proveAccount] itself
     * checks for, since this method only ever moves the upper bound.
     *
     * **Bounded by the build frontier, not by [ProjectionCheckpointRule]'s guard**, even though
     * the two look like the same problem restated. The rule takes the date the build re-scans from,
     * `W - trailingDays`, as the conservative edge of what might still be missing, because a
     * backdated posting takes no lock on `business_date` and one recorded with a business date at
     * or behind `W` can still be racing the builds that settled it. It can afford that margin for
     * free: whatever it excludes from the checkpoint is picked up again by the live
     * [LedgerMovementSource.signedMovement] delta it always runs afterwards, so retreating the
     * checkpoint costs a wider delta scan and never a wrong answer.
     *
     * A proof has no such delta to fall back on - a day this clamp excludes is a day nothing checks
     * at all. Reusing `W` itself as the edge would exclude the watermark's *own* business date from
     * every proof, which is both the day an operator most needs to check right after a build
     * settles it and a day [settleDay] has already fully covered: it builds its window through
     * `businessDate` inclusive, so every journal recorded with `business_date <= W` was in scope
     * for the build that produced `W`. Only a journal recorded **after** `W` was not, so the
     * frontier here sits one business day later than the reader's - at `W + 1`, the earliest
     * business date [settleDay] has not yet had the chance to see.
     *
     * `P` is [LedgerMovementSource.earliestPostingDateRecordedAfter] from that point: the earliest
     * posting date touched by any journal recorded on or after `W + 1`. Every day up to and
     * including `P - 1` was covered by every build that has run; `P` itself, and every day after
     * it, may yet gain a line no build has seen, so the proof stops at `P - 1`. With nothing
     * recorded since `W`, `P` is null and the requested [toDate] is returned unchanged.
     */
    private fun provableToDate(
        organisationId: UUID,
        toDate: LocalDate,
    ): LocalDate {
        val watermark = store.projectionWatermark(organisationId) ?: return toDate
        val earliestUnbuilt =
            journal.earliestPostingDateRecordedAfter(organisationId, watermark.plusDays(1))
                ?: return toDate
        return minOf(toDate, earliestUnbuilt.minusDays(1))
    }

    /**
     * The opening-balance chain proof, for one account over one bounded date range.
     *
     * **A sound projection returns an empty list.** The sibling of [proveAccount] and deliberately
     * not folded into it: that one asks whether each projected day matches the journal, this one
     * asks whether each row continues the one before it, and the second failure is invisible to the
     * first. A carried-forward opening makes every row depend on its predecessor, so one wrong
     * opening — or a first row starting from anything but zero — displaces every later closing
     * balance by a constant and leaves every day's debit, credit and line count correct. The
     * journal comparison passes, and [DailyBalanceReader] then takes one of those closing balances
     * as its checkpoint.
     *
     * Guarded by `reconciliation.view`, the same authority [proveAccount] takes.
     */
    @Transactional(readOnly = true)
    fun proveOpeningChain(query: ProveDailyBalancesQuery): List<OpeningChainBreak> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.RECONCILIATION_VIEW,
        )
        requireBoundedRange(query.fromDate, query.toDate)
        return store.openingChainBreaks(
            query.organisationId,
            query.accountId,
            query.fromDate,
            query.toDate,
        )
    }

    /**
     * Recomputes one series from a date forward: delete the tail, replay the movements, carry the
     * opening balance through.
     *
     * The opening comes from the series' last row **strictly before** [series] `fromDate`, read
     * before the delete. Reading it after would find nothing, because the delete has just removed
     * every row from that date on — and the row that supplies the opening is the one immediately
     * before that boundary, which the delete does not touch.
     *
     * Where there is no such row the opening is summed from the journal rather than assumed to be
     * zero. Zero is right only when the series genuinely has no history before `fromDate`, and it
     * is silently wrong whenever it does — on a cold start over an existing journal above all.
     * Such a projection chains consistently from a false origin, so every row is out by the same
     * amount and neither proof reports it: both compare a day's debit, credit and line totals,
     * which an opening offset leaves untouched.
     *
     * Both currencies are carried together: the own-currency opening comes from the same previous
     * row, or from the same journal read, as the functional one, and the identity CHECK refuses a
     * functional-currency account whose two sets of figures differ.
     */
    private fun rebuildSeries(
        series: AffectedSeries,
        builtForBusinessDate: LocalDate,
        accountCurrency: String,
        movements: List<DailyMovement> =
            journal.movementsFrom(series.key, series.fromDate, accountCurrency),
    ) {
        val previous = store.lastRowBefore(series.key, series.fromDate)
        val opening =
            previous?.let {
                SignedBalances(
                    it.closingSignedFunctional,
                    it.closingSignedAccountCurrency,
                )
            }
                ?: journal.signedBalanceBefore(series.key, series.fromDate, accountCurrency)
        store.deleteFrom(series.key, series.fromDate)
        var running = opening
        val rows =
            movements.sortedBy { it.postingDate }.map { movement ->
                val row =
                    DailyBalanceRow(
                        key = series.key,
                        postingDate = movement.postingDate,
                        accountCurrencyCode = accountCurrency,
                        openingSignedFunctional = running.functional,
                        debitFunctional = movement.debitFunctional,
                        creditFunctional = movement.creditFunctional,
                        openingSignedAccountCurrency = running.accountCurrency,
                        debitAccountCurrency = movement.debitAccountCurrency,
                        creditAccountCurrency = movement.creditAccountCurrency,
                        lineCount = movement.lineCount,
                    )
                running =
                    SignedBalances(row.closingSignedFunctional, row.closingSignedAccountCurrency)
                row
            }
        if (rows.isNotEmpty()) {
            store.insertAll(rows, clock.instant(), builtForBusinessDate)
        }
    }

    private fun requireFunctionalCurrency(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail =
                    "The organisation has no functional currency, so no balance can be expressed.",
            )

    private companion object {
        const val RESOURCE_TYPE = "GL_ACCOUNT_DAILY_BALANCE"
    }

    private fun requireBoundedRange(
        fromDate: LocalDate,
        toDate: LocalDate,
    ) {
        if (toDate.isBefore(fromDate)) {
            throw ConflictException(
                code = PostingErrorCodes.PROJECTION_RANGE_INVALID,
                safeDetail = "The proof range must end on or after it starts.",
            )
        }
        val maximumDays = AccountingProperties.MAXIMUM_PROOF_WINDOW_DAYS
        if (ChronoUnit.DAYS.between(fromDate, toDate) >= maximumDays) {
            throw ConflictException(
                code = PostingErrorCodes.PROJECTION_RANGE_INVALID,
                safeDetail = "The proof range may span at most $maximumDays days.",
            )
        }
    }
}

/**
 * Repairs one account's projection from a date forward, on an operator's authority.
 *
 * [reason] is mandatory: [DailyBalanceProjectionService.rebuild] refuses a blank one and records
 * the refusal as a `DENIED` audit row, and the audit trail of an accepted rebuild records that one
 * was given and how long it was. A rebuild discards derived financial rows and recomputes them, so
 * the question an auditor asks afterwards is never *"was this person allowed to"* — the permission
 * check settles that — but *"why did they"*, and a field that may be omitted is one that is
 * omitted. The text itself is not stored on the audit row (#366): it is free text, `audit.view`
 * holders read it with no accounting permission and the row is kept for seven years. It is kept on
 * the rebuild's evidence row instead (`gl_account_daily_balance_rebuild`, #387), at most 500
 * characters, read under `reconciliation.view`.
 */
data class RebuildDailyBalancesCommand(
    val organisationId: UUID,
    val accountId: UUID,
    val branchId: UUID? = null,
    val fromDate: LocalDate,
    val actorId: UUID,
    val reason: String,
)

/**
 * What the two projection proofs found over one range; both lists are empty when it is sound.
 *
 * [projectionNotBuilt] is true when the tenant has no projection at all, so there was nothing to
 * compare and the two empty lists mean "not checked", not "checked and clean" (#392).
 */
data class ProjectionProof(
    val drift: List<ProjectionDrift>,
    val openingChainBreaks: List<OpeningChainBreak>,
    val projectionNotBuilt: Boolean = false,
) {
    /** Whether the projection agreed with the journal and with itself. */
    val sound: Boolean
        get() = drift.isEmpty() && openingChainBreaks.isEmpty()
}

/** Proves one account's projection against the journal over a bounded range. */
data class ProveDailyBalancesQuery(
    val organisationId: UUID,
    val accountId: UUID,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val actorId: UUID,
)
