package com.finaxis.platform.accounting.application.revaluation

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.FxRevaluationOutcome
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Asks for a period-end revaluation, or previews one, of one fiscal period. */
data class FxRevaluationCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val fiscalPeriodId: UUID,
)

/** What a revaluation would do at [asOf], computed and not written. */
data class FxRevaluationPreview(
    val fiscalPeriodId: UUID,
    val asOf: LocalDate,
    val functionalCurrencyCode: String,
    val plan: RevaluationPlan,
)

/** A run's evidence row with the lines it wrote. */
data class FxRevaluationRunResult(
    val run: FxRevaluationRunRecord,
    val lines: List<FxRevaluationLineRecord>,
)

/** One page of a run's lines beside the run. */
data class FxRevaluationRunDetail(
    val run: FxRevaluationRunRecord,
    val lines: HistoryPage<FxRevaluationLineRecord>,
)

/** Lists runs, optionally of one fiscal period. */
data class ListFxRevaluationRunsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val fiscalPeriodId: UUID?,
    val page: Int,
    val pageSize: Int?,
)

/** Reads one run with a page of its lines. */
data class GetFxRevaluationRunQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val runId: UUID,
    val page: Int,
    val pageSize: Int?,
)

/**
 * The period-end foreign-currency revaluation run (ADR 0055 decisions 1, 5, 6 and 8).
 *
 * A run rolls every monetary foreign account's functional balance forward to the approved `CLOSING`
 * rate dated the period end, posting **one `REVALUATION` journal per branch scope** that has an
 * adjustment, dated the period end, and records the evidence (`fx_revaluation_run` and one
 * `fx_revaluation_line` per position considered, the amounts living there and never in
 * `audit_event`). Because the target is the closing rate applied to the whole balance, a repeat
 * posts only the difference a later posting made, and an unchanged ledger posts nothing: a repeat
 * is an evidence row with zero adjustments.
 *
 * It runs inside the `SERIALIZABLE` transaction the idempotency boundary opened, holds the period
 * `FOR SHARE` through the posting path (so a close, which takes it exclusively, serialises with
 * it) and refuses a `CLOSED` or `LOCKED` period. It needs no `journal.post_prior_period`: the
 * `REVALUATION` entry type is waived by the engine, so a run for a period that is no longer the
 * business date's still posts.
 */
@Service
@Suppress("LongParameterList")
class FxRevaluationService(
    private val store: FxRevaluationStore,
    private val planner: FxRevaluationPlanner,
    private val periods: FiscalPeriodStateStore,
    private val accounts: GlAccountStore,
    private val tenants: AccountingTenantLookup,
    private val businessDates: AccountingBusinessDateLookup,
    private val engine: PostingEngine,
    private val permissions: AccountingPermissionGuard,
    private val auditService: AuditService,
    private val snapshots: SnapshotIsolationGuard,
    private val controls: AccountingControls,
    private val pagination: PaginationProperties,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) {
    /**
     * Computes what a run would do, writing nothing.
     *
     * Needs `fx_revaluation.view`. The same planner the run and the close readiness read, so the
     * preview cannot promise what the run then does not do.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun preview(command: FxRevaluationCommand): FxRevaluationPreview {
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.FX_REVALUATION_VIEW,
        )
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Previewing a revaluation",
        )
        val period =
            periods.findById(FiscalPeriodKey(command.organisationId, command.fiscalPeriodId))
                ?: throw periodNotFound()
        val functional = functionalCurrencyOf(command.organisationId)
        return FxRevaluationPreview(
            fiscalPeriodId = period.key.fiscalPeriodId,
            asOf = period.endDate,
            functionalCurrencyCode = functional,
            plan = planner.plan(command.organisationId, period.endDate, functional),
        )
    }

    /**
     * Runs the revaluation, joining the `SERIALIZABLE` transaction its caller already opened
     * through the accounting boundary (the shape an `@IdempotentMutation(transaction =
     * SERIALIZABLE)` route needs). `MANDATORY`: a call with no transaction open is a wiring defect.
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun runInTransaction(command: FxRevaluationCommand): FxRevaluationRunResult {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.FX_REVALUATION_RUN,
        )
        controls.requireAccountableActor(
            ControlAttempt(
                actorId = command.actorId,
                organisationId = command.organisationId,
                action = AccountingAuditActions.FX_REVALUATION_RUN,
                resourceType = RESOURCE_TYPE,
                resourceId = command.fiscalPeriodId,
            ),
        )
        snapshots.requireStableSnapshot(RequiredSnapshotIsolation.SERIALIZABLE, "Revaluing")
        val period = lockPeriod(command)
        val functional = functionalCurrencyOf(command.organisationId)
        val plan = planner.plan(command.organisationId, period.endDate, functional)
        requireRates(plan, period.endDate)
        // The run row goes first: its database-generated id is the source of the journals (ADR
        // 0055 decision 5), and the counts it records come from the plan.
        val run = store.insertRun(newRun(command, period, functional, plan))
        val journals = postJournals(command, period, plan, run.id)
        val lines = recordLines(command, run, plan, journals)
        auditRun(command, run)
        telemetry.fxRevaluationRun(
            if (run.linesAdjusted ==
                0
            ) {
                FxRevaluationOutcome.CURRENT
            } else {
                FxRevaluationOutcome.ADJUSTED
            },
        )
        return FxRevaluationRunResult(run, lines)
    }

    /** One bounded page of runs, newest first. Needs `fx_revaluation.view`. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun listRuns(query: ListFxRevaluationRunsQuery): HistoryPage<FxRevaluationRunRecord> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.FX_REVALUATION_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Listing revaluation runs",
        )
        val filter = FxRevaluationRunFilter(query.fiscalPeriodId)
        return HistoryPage(
            items = store.listRuns(query.organisationId, filter, query.page.toLong() * size, size),
            page = query.page,
            pageSize = size,
            totalItems = store.countRuns(query.organisationId, filter),
        )
    }

    /** One run with a bounded page of its lines. Needs `fx_revaluation.view`. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun getRun(query: GetFxRevaluationRunQuery): FxRevaluationRunDetail {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.FX_REVALUATION_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading a revaluation run",
        )
        val run =
            store.findRun(query.organisationId, query.runId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.FX_REVALUATION_RUN_NOT_FOUND,
                    safeDetail = "The revaluation run does not exist.",
                )
        return FxRevaluationRunDetail(
            run,
            HistoryPage(
                items =
                    store.listLines(
                        query.organisationId,
                        query.runId,
                        query.page.toLong() * size,
                        size,
                    ),
                page = query.page,
                pageSize = size,
                totalItems = store.countLines(query.organisationId, query.runId),
            ),
        )
    }

    // ---- mechanics --------------------------------------------------------------------------

    private fun newRun(
        command: FxRevaluationCommand,
        period: FiscalPeriodSnapshot,
        functional: String,
        plan: RevaluationPlan,
    ) = NewFxRevaluationRun(
        organisationId = command.organisationId,
        fiscalPeriodId = period.key.fiscalPeriodId,
        revaluationDate = period.endDate,
        functionalCurrencyCode = functional,
        linesConsidered = plan.lines.size,
        linesAdjusted = plan.adjustments.size,
        journalsPosted =
            plan.adjustments
                .map { it.position.branchId }
                .distinct()
                .size,
        createdBy = command.actorId,
    )

    private fun recordLines(
        command: FxRevaluationCommand,
        run: FxRevaluationRunRecord,
        plan: RevaluationPlan,
        journals: Map<UUID?, UUID>,
    ): List<FxRevaluationLineRecord> {
        store.insertLines(
            plan.lines
                .filter { it.rate != null && it.target != null }
                .map {
                    NewFxRevaluationLine(
                        runId = run.id,
                        organisationId = command.organisationId,
                        line = it,
                        journalEntryId =
                            if (it.needsAdjustment) journals[it.position.branchId] else null,
                        createdBy = command.actorId,
                    )
                },
        )
        return store.listLines(
            command.organisationId,
            run.id,
            0,
            plan.lines.size.coerceAtLeast(1),
        )
    }

    private fun auditRun(
        command: FxRevaluationCommand,
        run: FxRevaluationRunRecord,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = command.actorId,
                organisationId = command.organisationId,
                action = AccountingAuditActions.FX_REVALUATION_RUN,
                resourceType = RESOURCE_TYPE,
                resourceId = run.id,
                severity = AuditSeverity.MEDIUM,
                facts =
                    mapOf(
                        AccountingAuditCommands.FISCAL_PERIOD_ID to run.fiscalPeriodId.toString(),
                        AccountingAuditCommands.END_DATE to run.revaluationDate.toString(),
                        AccountingAuditCommands.LINES_CONSIDERED to run.linesConsidered,
                        AccountingAuditCommands.LINES_ADJUSTED to run.linesAdjusted,
                        AccountingAuditCommands.JOURNALS_POSTED to run.journalsPosted,
                    ),
            ),
        )
    }

    /**
     * The period, locked `FOR SHARE` by the posting-lock read, and refused unless it is `OPEN`
     * and has ended by the business date. Another tenant's id reads as unknown.
     */
    private fun lockedPeriod(command: FxRevaluationCommand): FiscalPeriodSnapshot {
        val known =
            periods.findById(FiscalPeriodKey(command.organisationId, command.fiscalPeriodId))
                ?: throw periodNotFound()
        return periods
            .lockCoveringForPosting(command.organisationId, known.endDate)
            ?.takeIf { it.key.fiscalPeriodId == command.fiscalPeriodId }
            ?: throw periodNotFound()
    }

    private fun lockPeriod(command: FxRevaluationCommand): FiscalPeriodSnapshot {
        val period = lockedPeriod(command)
        statusRefusal(period.status)?.let { throw it }
        val today = businessDates.currentBusinessDate(command.organisationId)?.businessDate
        if (today == null || period.endDate.isAfter(today)) {
            throw ConflictException(
                code = PostingErrorCodes.FX_REVALUATION_PERIOD_NOT_ENDED,
                safeDetail = "The fiscal period has not ended by the business date.",
            )
        }
        return period
    }

    private fun statusRefusal(status: FiscalPeriodStatus): ConflictException? =
        when (status) {
            FiscalPeriodStatus.OPEN -> {
                null
            }

            FiscalPeriodStatus.FUTURE -> {
                ConflictException(
                    code = PostingErrorCodes.PERIOD_NOT_YET_OPEN,
                    safeDetail = "The fiscal period is not open yet.",
                )
            }

            FiscalPeriodStatus.CLOSED -> {
                ConflictException(
                    code = PostingErrorCodes.PERIOD_CLOSED,
                    safeDetail = "The fiscal period is closed; reopen it to revalue it.",
                )
            }

            FiscalPeriodStatus.LOCKED -> {
                ConflictException(
                    code = PostingErrorCodes.PERIOD_LOCKED,
                    safeDetail = "The fiscal period is locked.",
                )
            }
        }

    private fun requireRates(
        plan: RevaluationPlan,
        asOf: LocalDate,
    ) {
        if (plan.missingRateCurrencies.isNotEmpty()) {
            throw ConflictException(
                code = PostingErrorCodes.FX_REVALUATION_CLOSING_RATE_MISSING,
                safeDetail =
                    "No approved CLOSING rate dated $asOf exists for " +
                        "${plan.missingRateCurrencies.joinToString(", ")}.",
            )
        }
    }

    /** Posts one journal per branch scope with an adjustment; returns the journal by branch. */
    private fun postJournals(
        command: FxRevaluationCommand,
        period: FiscalPeriodSnapshot,
        plan: RevaluationPlan,
        runId: UUID,
    ): Map<UUID?, UUID> {
        val byBranch = plan.adjustments.groupBy { it.position.branchId }
        if (byBranch.isEmpty()) {
            return emptyMap()
        }
        val counterAccount =
            accounts.findDesignated(command.organisationId, GlAccountDesignation.FX_REVALUATION)
                ?: throw InvalidOperationException(
                    code = PostingErrorCodes.FX_REVALUATION_ACCOUNT_MISSING,
                    safeDetail = "The organisation has no FX revaluation account designated.",
                )
        val functional = functionalCurrencyOf(command.organisationId)
        val ordered = byBranch.keys.sortedBy { it?.toString().orEmpty() }
        return ordered.associateWith { branchId ->
            val adjustments = byBranch.getValue(branchId)
            val branchKey = branchId?.toString() ?: HEAD_OFFICE
            engine
                .post(
                    LedgerPostingRequest(
                        context =
                            AccountingContext(
                                command.organisationId,
                                branchId,
                                command.actorId,
                            ),
                        source =
                            AccountingSourceReference(
                                AccountingSourceReference.ACCOUNTING_MODULE,
                                SOURCE_TYPE,
                                runId,
                                "fx-revaluation:$runId:$branchKey",
                            ),
                        eventCode = EVENT_CODE,
                        entryType = JournalEntryType.REVALUATION,
                        dates =
                            PostingDateRequest(
                                transactionDate = period.endDate,
                                valueDate = period.endDate,
                                postingDate = period.endDate,
                            ),
                        narrative = "FX revaluation as of ${period.endDate}",
                    ),
                ) { ResolvedLegs(legsOf(adjustments, counterAccount.id, functional), null) }
                .journalEntryId
        }
    }

    private fun legsOf(
        adjustments: List<RevaluationLine>,
        counterAccountId: UUID,
        functional: String,
    ): List<PostingLeg> {
        val legs =
            adjustments.map { line ->
                val adjustment = requireNotNull(line.adjustment)
                PostingLeg(
                    accountId = line.position.accountId,
                    side = if (adjustment.signum() > 0) PostingSide.DEBIT else PostingSide.CREDIT,
                    amount = MonetaryAmount(BigDecimal.ZERO, line.position.currencyCode),
                    functionalPerUnitRate = requireNotNull(line.rate).functionalPerUnitRate,
                    functionalAmount = adjustment.abs(),
                )
            }
        val net =
            adjustments.fold(BigDecimal.ZERO) { sum, line ->
                sum +
                    requireNotNull(line.adjustment)
            }
        if (net.signum() == 0) {
            return legs
        }
        return legs +
            PostingLeg(
                accountId = counterAccountId,
                side = if (net.signum() > 0) PostingSide.CREDIT else PostingSide.DEBIT,
                amount = MonetaryAmount(net.abs(), functional),
            )
    }

    private fun functionalCurrencyOf(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw InvalidOperationException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    private fun periodNotFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.PERIOD_NOT_FOUND,
            safeDetail = "The fiscal period does not exist.",
        )

    private companion object {
        const val RESOURCE_TYPE = "FX_REVALUATION_RUN"
        const val SOURCE_TYPE = "FX_REVALUATION_RUN"
        const val EVENT_CODE = "FX_REVALUATION"
        const val HEAD_OFFICE = "head-office"
    }
}
