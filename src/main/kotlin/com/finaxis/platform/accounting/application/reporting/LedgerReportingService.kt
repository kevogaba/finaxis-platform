package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.balances.AccountBalanceQuery
import com.finaxis.platform.accounting.application.balances.SignedBalances
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.IntegrityCheck
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The accounting read models: trial balance, general-ledger account ledger, journal drill-down and
 * chart roll-up.
 *
 * ## Derived, never a second ledger
 *
 * Nothing here writes. Every number is computed from `journal_line`, or from the daily-balance
 * projection which is itself rebuildable from `journal_line`, so there is no read model that can
 * disagree with the journal and still be believed (`INV-13`).
 *
 * Reversals need no special handling anywhere in this class, and that is the point rather than an
 * omission. A reversal is an ordinary journal of opposite lines (`INV-6`), so it nets out of every
 * sum here by construction — which is exactly what issue #49's *"read models must never hide
 * reversals"* asks for. A read model that filtered reversed journals out would be reporting a
 * history the ledger does not have.
 *
 * ## An opening balance is a checkpoint plus a bounded delta
 *
 * Opening is the closing balance of the day before the range starts. It is read as the projection's
 * latest checkpoint on or before that day plus the journal's movement after it — the shape issue
 * #47 built the projection for, and the reason a trial balance does not scan an account's lines
 * from inception. Closing is opening plus the range's movement, computed and never stored twice.
 *
 * ## Every read is bounded
 *
 * A date range is mandatory, its width is capped, and a page size is capped by
 * `finaxis.pagination.max-page-size`. `INV-15` is not a style rule here: an unbounded ledger read
 * at the design envelope means scanning toward a billion rows, and the request that does it is the
 * one that takes the database down.
 */
@Service
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("TooManyFunctions", "LongParameterList")
class LedgerReportingService(
    private val ledger: LedgerReportingQueries,
    private val chart: ChartReportingQueries,
    private val balanceSnapshot: LedgerBalanceSnapshot,
    private val balances: AccountBalanceQuery,
    private val periods: FiscalPeriodStateStore,
    private val tenants: AccountingTenantLookup,
    private val permissions: AccountingPermissionGuard,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
    private val cursors: LedgerPageCursors,
    private val businessDates: AccountingBusinessDateLookup,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) {
    /**
     * A trial balance for the scope, proven balanced before it is returned.
     *
     * **It refuses rather than reports when the columns disagree.** A trial balance is the
     * instrument a ledger is checked with, so one that quietly presents unequal totals is worse
     * than an error: the assurance is the entire reason the reader opened it. `INV-4` makes the
     * equality true of any sound ledger, so a failure here is evidence that something upstream is
     * wrong and wants investigating, not formatting.
     *
     * Every account with a balance appears, not only those that moved. An account carrying an
     * opening balance and no movement in the range still belongs to the totals, and leaving it out
     * is the most direct way to produce a trial balance that cannot balance.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun trialBalance(query: TrialBalanceQuery): TrialBalance {
        requireReportView(query.actorId, query.organisationId, query.branchId)
        // Several statements across two stores make one report, and under READ COMMITTED each
        // could see a different snapshot. A journal committing mid-report between the checkpoint
        // and the delta lands in neither, and because a whole balanced journal goes missing the
        // columns still agree - so the balanced check cannot catch it and the report is wrong and
        // says it is sound. One snapshot for the whole report is the only thing that closes this.
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "A trial balance",
        )
        val scope = resolveScope(query)
        requireBranchInOrganisation(query.organisationId, query.branchId)
        val currency = functionalCurrencyOf(query.organisationId)
        val lines = trialBalanceLines(query, scope, currency)
        return provenBalanced(
            query.organisationId,
            TrialBalance(
                organisationId = query.organisationId,
                functionalCurrencyCode = currency,
                branchId = query.branchId,
                fiscalPeriodId = scope.fiscalPeriodId,
                fromDate = scope.fromDate,
                toDate = scope.toDate,
                lines = lines,
                totalDebit =
                    lines.fold(BigDecimal.ZERO) { sum, line -> sum.add(line.closingDebit) },
                totalCredit =
                    lines.fold(BigDecimal.ZERO) { sum, line -> sum.add(line.closingCredit) },
            ),
        )
    }

    /**
     * One account's balance as of the tenant's business date, in the functional currency and in
     * the account's own (ADR 0053 decision 9).
     *
     * Authorised like the reports (`accounting_report.view` at the branch the query names, or
     * tenant-wide, asked before the branch is looked up so an unknown and a forbidden branch read
     * alike). Both figures come from one checkpoint plus its bounded delta, in one
     * `REPEATABLE_READ` transaction, so they describe the same ledger. The date is the business
     * date, never the caller's.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun accountBalance(query: AccountBalanceReadQuery): AccountBalanceView {
        requireReportView(query.actorId, query.organisationId, query.branchId)
        requireBranchInOrganisation(query.organisationId, query.branchId)
        val account = requireAccount(query.organisationId, query.accountId)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "An account balance",
        )
        val asOf =
            businessDates.currentBusinessDate(query.organisationId)?.businessDate
                ?: throw ConflictException(
                    code = PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE,
                    safeDetail = "The organisation has no initialised business date.",
                )
        val reading =
            balances.balancesAsOf(query.organisationId, query.accountId, query.branchId, asOf)
        return AccountBalanceView(
            accountId = account.accountId,
            branchId = query.branchId,
            asOfDate = asOf,
            functionalCurrencyCode = functionalCurrencyOf(query.organisationId),
            balanceSigned = reading.functional,
            accountCurrencyCode = account.currencyCode,
            accountCurrencyBalanceSigned = reading.accountCurrency,
        )
    }

    private fun trialBalanceLines(
        query: TrialBalanceQuery,
        scope: ReportScope,
        currency: String,
    ): List<TrialBalanceLine> {
        val accounts = chart.accountsById(query.organisationId)
        val foreignAccountIds =
            accounts.values
                .filter { it.currencyCode != currency }
                .map { it.accountId }
                .toSet()
        val openings =
            balanceSnapshot.balancesAsOf(
                organisationId = query.organisationId,
                branchId = query.branchId,
                currencyCode = currency,
                asOfDate = scope.fromDate.minusDays(1),
            )
        val movements =
            ClosingMovements
                .without(
                    ledger.movementsByAccount(
                        query.organisationId,
                        query.branchId,
                        scope.fromDate,
                        scope.toDate,
                    ),
                    if (query.excludeClosingJournals) {
                        ledger.closingMovementsByAccount(
                            query.organisationId,
                            query.branchId,
                            scope.fromDate,
                            scope.toDate,
                        )
                    } else {
                        emptyList()
                    },
                ).associateBy { it.accountId }
        // A functional-currency account's own-currency movement is its functional movement; only a
        // foreign account's is read, from `amount`, for the accounts named (ADR 0053 decision 4).
        val ownMovements =
            ledger
                .accountCurrencyMovements(
                    query.organisationId,
                    query.branchId,
                    scope.fromDate,
                    scope.toDate,
                    foreignAccountIds,
                ).associateBy { it.accountId }
        return (openings.keys + movements.keys)
            .mapNotNull { accountId ->
                val account = accounts[accountId] ?: return@mapNotNull null
                trialBalanceLine(
                    account,
                    currency,
                    openings[accountId] ?: SignedBalances(BigDecimal.ZERO, BigDecimal.ZERO),
                    movements[accountId],
                    ownMovements[accountId],
                )
            }.filterNot { it.isDormant }
            .sortedBy { it.accountCode }
    }

    private fun trialBalanceLine(
        account: ReportingAccount,
        functionalCurrency: String,
        opening: SignedBalances,
        movement: AccountMovement?,
        ownMovement: AccountCurrencyMovement?,
    ): TrialBalanceLine {
        val debit = movement?.debit ?: BigDecimal.ZERO
        val credit = movement?.credit ?: BigDecimal.ZERO
        val foreign = account.currencyCode != functionalCurrency
        val ownDebit = if (foreign) ownMovement?.debit ?: BigDecimal.ZERO else debit
        val ownCredit = if (foreign) ownMovement?.credit ?: BigDecimal.ZERO else credit
        return TrialBalanceLine(
            accountId = account.accountId,
            accountCode = account.accountCode,
            accountName = account.accountName,
            accountClass = account.accountClass,
            openingSigned = opening.functional,
            debitMovement = debit,
            creditMovement = credit,
            closingSigned = opening.functional.add(debit).subtract(credit),
            accountCurrencyCode = account.currencyCode,
            accountCurrencyOpeningSigned = opening.accountCurrency,
            accountCurrencyDebitMovement = ownDebit,
            accountCurrencyCreditMovement = ownCredit,
            accountCurrencyClosingSigned =
                opening.accountCurrency.add(ownDebit).subtract(ownCredit),
        )
    }

    /**
     * One keyset page of an account's ledger, with a running balance carried from the opening.
     *
     * ## The cursor is sealed, and a walk that was outrun is refused (BAL-04)
     *
     * The running balance of a later page is the previous page's closing balance, which this
     * service seals into [AccountLedgerPage.nextCursor] with an HMAC ([LedgerPageCursors]). The
     * caller hands back **only that opaque token**: there is no balance for it to supply, so a page
     * can never be opened from a number this service did not write, for this actor, account,
     * branch and window.
     *
     * `(posting_date, id)` ascending sorts a line backdated onto a day an earlier page already
     * served *before* the cursor, so no later page can reach it, and the walk would end short by it
     * with a closing balance that disagrees with a fresh as-of read and nothing to say so.
     *
     * ## One snapshot per page, sealed into the next cursor
     *
     * Every page reads in one `REPEATABLE_READ` transaction and takes **that transaction's own**
     * snapshot token before it reads, then seals it into the cursor it returns. The next page asks
     * the ledger whether it holds a line, inside the window, at or before the cursor that was not
     * visible in the token the cursor carries: if so the page is refused with
     * [PostingErrorCodes.REPORT_CURSOR_STALE] and the walk restarts. Three cases follow, all by
     * construction rather than by ordering:
     *
     * - A line recorded *after* the cursor is forward progress: the page that reaches it serves it,
     *   and because that page sealed its own snapshot, which already shows the line, the page after
     *   it does not mistake it for one it missed. (Carrying the *first* page's token unchanged
     *   would refuse every walk that served a late line on a page that is not the last.)
     * - A line recorded behind the cursor *between* two pages is not visible in the earlier page's
     *   snapshot and is visible in the later page's, so the later page refuses it.
     * - A line committed *while* a page is read is not in that page's snapshot, so it is in neither
     *   the page nor its token, and the next page refuses it (or serves it, if it sorts after the
     *   cursor). It is never skipped silently, **because the token and the page's reads share one
     *   snapshot**: a token minted in a fresher one would count the line as already read.
     *
     * A running balance sealed by page `k` is therefore the balance of the window's lines up to its
     * cursor as of page `k`'s snapshot, or the walk was refused. A line dated *before* the window
     * is outside what the walk reads and does not refuse it, so a walk's closing balance can differ
     * from a fresh as-of read by a line recorded before the window mid-walk: its opening was
     * sealed with the first page.
     *
     * The accumulation is one pass over the page, never a query per row.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun accountLedger(query: AccountLedgerQuery): AccountLedgerPage {
        requireReportView(query.actorId, query.organisationId, query.branchId)
        requireRange(query.fromDate, query.toDate)
        requireBranchInOrganisation(query.organisationId, query.branchId)
        val account = requireAccount(query.organisationId, query.accountId)
        val pageSize = requirePageSize(query.pageSize)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "An account ledger page",
        )
        val scope = query.scope()
        val resume = query.cursor?.let { cursors.open(it, scope) }
        // This page's own snapshot, which the page's reads below share (`REPEATABLE_READ`, checked
        // above); it is sealed into the next cursor, never the previous page's carried forward.
        val snapshot = ledger.snapshotToken()
        if (resume != null) {
            requireNotOutrun(query, resume)
        }
        // Only on the first page. A later page already knows where it starts, and recomputing the
        // as-of opening only to discard it pays for a checkpoint read and, on a tenant with
        // nothing projected, a scan from inception - once per page of the walk. Both currencies
        // come from one checkpoint and one delta (ADR 0053 decision 4).
        val opening =
            resume?.let { OpeningBalances(it.runningBalance, it.accountCurrencyRunningBalance) }
                ?: balances
                    .balancesAsOf(
                        organisationId = query.organisationId,
                        accountId = query.accountId,
                        branchId = query.branchId,
                        asOfDate = query.fromDate.minusDays(1),
                    ).let { OpeningBalances(it.functional, it.accountCurrency) }
        // One row more than the page, so "is there a next page" is answered by the same read
        // rather than by a count over the remainder of the range.
        val fetched =
            ledger.movementsForAccount(
                organisationId = query.organisationId,
                accountId = query.accountId,
                branchId = query.branchId,
                fromDate = query.fromDate,
                toDate = query.toDate,
                after = resume?.after,
                pageSize = pageSize + 1,
            )
        return pageOf(
            query,
            PageRead(
                opening = opening,
                fetched = fetched,
                pageSize = pageSize,
                snapshot = snapshot,
                functionalCurrencyCode = functionalCurrencyOf(query.organisationId),
                account = account,
            ),
        )
    }

    /**
     * The page: each row's running balance accumulated in one pass from [PageRead.opening], and the
     * sealed cursor for the next page when the read held a row more than the page size.
     */
    private fun pageOf(
        query: AccountLedgerQuery,
        read: PageRead,
    ): AccountLedgerPage {
        var running = read.opening.functional
        var runningOwn = read.opening.accountCurrency
        val movements =
            read.fetched.take(read.pageSize).map { movement ->
                running = running.add(movement.debit).subtract(movement.credit)
                runningOwn =
                    runningOwn.add(movement.accountCurrencyDebit).subtract(
                        movement.accountCurrencyCredit,
                    )
                movement.copy(
                    runningBalanceSigned = running,
                    accountCurrencyRunningBalanceSigned = runningOwn,
                )
            }
        val hasMore = read.fetched.size > read.pageSize
        return AccountLedgerPage(
            account = read.account,
            branchId = query.branchId,
            fromDate = query.fromDate,
            toDate = query.toDate,
            functionalCurrencyCode = read.functionalCurrencyCode,
            openingSigned = read.opening.functional,
            accountCurrencyOpeningSigned = read.opening.accountCurrency,
            movements = movements,
            closingSigned = running,
            accountCurrencyClosingSigned = runningOwn,
            nextCursor =
                movements.lastOrNull().takeIf { hasMore }?.let {
                    cursors.seal(
                        query.scope(),
                        LedgerPageResume(
                            after = LedgerCursor(it.postingDate, it.lineId),
                            runningBalance = running,
                            accountCurrencyRunningBalance = runningOwn,
                            recordedThrough = read.snapshot,
                        ),
                    )
                },
        )
    }

    /**
     * Refuses a page whose walk the ledger has outrun: a line was recorded behind its cursor since
     * the snapshot the previous page read in.
     */
    private fun requireNotOutrun(
        query: AccountLedgerQuery,
        resume: LedgerPageResume,
    ) {
        val outrun =
            ledger.recordedBehindCursor(
                organisationId = query.organisationId,
                accountId = query.accountId,
                branchId = query.branchId,
                fromDate = query.fromDate,
                behind = LedgerWalkPosition(resume.after, resume.recordedThrough),
            )
        if (outrun) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_CURSOR_STALE,
                safeDetail =
                    "The ledger recorded a line behind this page's cursor; restart from the " +
                        "first page.",
            )
        }
    }

    /** One journal and its lines, by the gapless entry number an accountant quotes. */
    @Transactional(readOnly = true)
    @GatedRead
    fun journalByEntryNumber(query: JournalLookupQuery): JournalDetail {
        requireJournalView(query.actorId, query.organisationId)
        return ledger.journalByEntryNumber(query.organisationId, query.entryNumber)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.JOURNAL_NOT_FOUND,
                safeDetail = "No journal with that entry number exists for this organisation.",
            )
    }

    /** The same journal by identity, for a drill-down that already holds one. */
    @Transactional(readOnly = true)
    @GatedRead
    fun journalById(
        organisationId: UUID,
        journalEntryId: UUID,
        actorId: UUID,
    ): JournalDetail {
        requireJournalView(actorId, organisationId)
        return ledger.journalById(organisationId, journalEntryId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.JOURNAL_NOT_FOUND,
                safeDetail = "No such journal exists for this organisation.",
            )
    }

    /**
     * The chart beneath a root, each node carrying its own movement and its subtree's.
     *
     * One recursive descent for the structure and one aggregate for the movement, joined in memory
     * — never a query per node. The subtree total is accumulated by walking the nodes
     * deepest-first, which is what [ChartReportingQueries.hierarchy] returns the depth for.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun rollup(query: AccountRollupQuery): AccountRollup {
        requireReportView(query.actorId, query.organisationId, query.branchId)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "A chart roll-up",
        )
        val scope = resolveScope(query.asTrialBalanceScope())
        requireBranchInOrganisation(query.organisationId, query.branchId)
        query.rootAccountId?.let { requireAccount(query.organisationId, it) }
        val nodes = chart.hierarchy(query.organisationId, query.rootAccountId)
        val own =
            ledger
                .movementsByAccount(
                    query.organisationId,
                    query.branchId,
                    scope.fromDate,
                    scope.toDate,
                ).associateBy({ it.accountId }, { it.debit.subtract(it.credit) })
        return AccountRollup(
            functionalCurrencyCode = functionalCurrencyOf(query.organisationId),
            branchId = query.branchId,
            fiscalPeriodId = scope.fiscalPeriodId,
            fromDate = scope.fromDate,
            toDate = scope.toDate,
            nodes = rolledUp(nodes, own),
        )
    }

    /**
     * Accumulates each node's subtree total from the leaves up, in one pass over the nodes.
     *
     * Deepest-first, so every child has already been folded into its parent by the time the parent
     * is reached. A node whose parent is outside the requested subtree contributes to nothing,
     * which is what makes a roll-up rooted below the top of the chart total correctly.
     */
    private fun rolledUp(
        nodes: List<ReportingAccountNode>,
        own: Map<UUID, BigDecimal>,
    ): List<AccountRollupNode> {
        val subtree =
            nodes.associateTo(mutableMapOf()) { node ->
                node.account.accountId to (own[node.account.accountId] ?: BigDecimal.ZERO)
            }
        nodes.sortedByDescending { it.depth }.forEach { node ->
            val parent = node.parentAccountId ?: return@forEach
            val carried = subtree[node.account.accountId] ?: return@forEach
            subtree.computeIfPresent(parent) { _, total -> total.add(carried) }
        }
        return nodes.map { node ->
            AccountRollupNode(
                accountId = node.account.accountId,
                accountCode = node.account.accountCode,
                accountName = node.account.accountName,
                accountClass = node.account.accountClass,
                parentAccountId = node.parentAccountId,
                depth = node.depth,
                ownSigned = own[node.account.accountId] ?: BigDecimal.ZERO,
                subtreeSigned = subtree[node.account.accountId] ?: BigDecimal.ZERO,
            )
        }
    }

    private fun provenBalanced(
        organisationId: UUID,
        balance: TrialBalance,
    ): TrialBalance {
        if (!balance.balanced) {
            telemetry.integrityViolation(IntegrityCheck.TRIAL_BALANCE, organisationId)
            throw ConflictException(
                code = PostingErrorCodes.TRIAL_BALANCE_UNBALANCED,
                safeDetail =
                    "The trial balance for this scope does not balance; the ledger needs " +
                        "investigation before the report can be trusted.",
            )
        }
        return balance
    }

    /**
     * Resolves a report's window from either a fiscal period or an explicit date range.
     *
     * Exactly one of the two, because they are different questions: a period is the tenant's own
     * calendar boundary and a range is an arbitrary window, and a request carrying both would
     * silently prefer one. Naming a period is the safer form, since a statutory report is a report
     * of a period rather than of dates that happen to resemble one.
     */
    private fun resolveScope(query: TrialBalanceQuery): ReportScope =
        query.fiscalPeriodId?.let { periodScope(query, it) } ?: dateScope(query)

    /** The window a period defines, taken from the period itself and never from the caller. */
    private fun periodScope(
        query: TrialBalanceQuery,
        fiscalPeriodId: UUID,
    ): ReportScope {
        if (query.fromDate != null || query.toDate != null) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_SCOPE_INVALID,
                safeDetail = "Name either a fiscal period or a date range, not both.",
            )
        }
        val period =
            periods.findById(FiscalPeriodKey(query.organisationId, fiscalPeriodId))
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.PERIOD_NOT_FOUND,
                    safeDetail = "No such fiscal period exists for this organisation.",
                )
        // A period's own bounds are not self-evidently narrow. The calendar permits a fiscal year
        // and its periods to be any length, so naming one must not become the way to ask for a
        // report the explicit date path would refuse - which is how a bounded-query rule turns
        // into a bounded-query rule with one unguarded door.
        requireRange(period.startDate, period.endDate)
        return ReportScope(period.startDate, period.endDate, fiscalPeriodId)
    }

    /** The window an explicit range defines, once both ends are present and sane. */
    private fun dateScope(query: TrialBalanceQuery): ReportScope {
        val fromDate = query.fromDate
        val toDate = query.toDate
        if (fromDate == null || toDate == null) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_SCOPE_INVALID,
                safeDetail = "Name either a fiscal period or both ends of a date range.",
            )
        }
        requireRange(fromDate, toDate)
        return ReportScope(fromDate, toDate, null)
    }

    private fun requireRange(
        fromDate: LocalDate,
        toDate: LocalDate,
    ) = ReportWindowPolicy.require(fromDate, toDate)

    private fun requirePageSize(pageSize: Int?): Int {
        val resolved = pageSize ?: pagination.defaultPageSize
        if (resolved < 1 || resolved > pagination.maxPageSize) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_PAGE_SIZE_INVALID,
                safeDetail = "The page size must be between 1 and ${pagination.maxPageSize}.",
            )
        }
        return resolved
    }

    private fun requireBranchInOrganisation(
        organisationId: UUID,
        branchId: UUID?,
    ) {
        if (branchId != null && !tenants.branchBelongsTo(organisationId, branchId)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
                safeDetail = "The branch does not belong to this organisation.",
            )
        }
    }

    private fun requireAccount(
        organisationId: UUID,
        accountId: UUID,
    ): ReportingAccount =
        chart.find(organisationId, accountId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
                safeDetail = "No such account exists for this organisation.",
            )

    private fun functionalCurrencyOf(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw InvalidOperationException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    /**
     * `accounting_report.view` for the report's scope (ADR 0051 decision 9, ADR 0030 point 5): at
     * [branchId] when the report names one, tenant-wide when it does not. A tenant-wide grant
     * satisfies either; a branch-scope grant (the seeded `BRANCH_MANAGER`'s) satisfies only a
     * report of its own `ACTIVE` branch. Asked **before** the branch is looked up, so a
     * branch-scoped caller gets the same 403 for an unknown branch as for one it may not see, and
     * only a tenant-wide caller learns, as `accounting.branch_not_in_organisation`, that a branch
     * is not the tenant's. Mirrored in the other report service, which a private method cannot
     * share (the read-gate rule follows only a class's own methods to its guard).
     */
    private fun requireReportView(
        actorId: UUID,
        organisationId: UUID,
        branchId: UUID?,
    ) {
        if (branchId == null) {
            permissions.requireTenantPermission(
                actorId,
                organisationId,
                AccountingPermissions.ACCOUNTING_REPORT_VIEW,
            )
        } else {
            permissions.requireBranchPermission(
                actorId,
                organisationId,
                branchId,
                AccountingPermissions.ACCOUNTING_REPORT_VIEW,
            )
        }
    }

    private fun requireJournalView(
        actorId: UUID,
        organisationId: UUID,
    ) = permissions.requireTenantPermission(
        actorId,
        organisationId,
        AccountingPermissions.JOURNAL_VIEW,
    )
}

/** A walk's opening balance in the two currencies. */
private data class OpeningBalances(
    val functional: BigDecimal,
    val accountCurrency: BigDecimal,
)

/** What one ledger page was read as: its opening balances, its rows and its own snapshot token. */
private data class PageRead(
    val opening: OpeningBalances,
    val fetched: List<LedgerMovement>,
    val pageSize: Int,
    val snapshot: String,
    val functionalCurrencyCode: String,
    val account: ReportingAccount,
)

/** A resolved reporting window, whichever way the caller named it. */
private data class ReportScope(
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val fiscalPeriodId: UUID?,
)

/**
 * A trial balance over one tenant and one window, optionally within one branch.
 *
 * The window is **either** [fiscalPeriodId] **or** both of [fromDate] and [toDate]; naming both
 * forms is refused rather than resolved, so a caller never gets a period report over dates it did
 * not choose.
 *
 * A trial balance is **post-closing** by default: the year-end close's `CLOSING` journals are in
 * the balances like any other. [excludeClosingJournals] asks for the pre-closing view an auditor
 * wants, with the window's closing journals left out of its movements (ADR 0059 decision 9).
 */
data class TrialBalanceQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val branchId: UUID? = null,
    val fiscalPeriodId: UUID? = null,
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
    val excludeClosingJournals: Boolean = false,
)

/**
 * One page of an account's ledger.
 *
 * [cursor] is the opaque token the previous page returned as [AccountLedgerPage.nextCursor], and
 * nothing else: absent on the first page, and never a position or a balance the caller composes.
 * The running balance the page continues from is sealed inside it by the service (BAL-04).
 */
data class AccountLedgerQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val branchId: UUID? = null,
    val cursor: String? = null,
    val pageSize: Int? = null,
) {
    internal fun scope() =
        LedgerPageScope(
            organisationId = organisationId,
            actorId = actorId,
            accountId = accountId,
            branchId = branchId,
            fromDate = fromDate,
            toDate = toDate,
        )
}

/** One journal by its gapless entry number. */
data class JournalLookupQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val entryNumber: Long,
)

/** The chart beneath a root, with movement over a window named the same two ways. */
data class AccountRollupQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val rootAccountId: UUID? = null,
    val branchId: UUID? = null,
    val fiscalPeriodId: UUID? = null,
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
) {
    internal fun asTrialBalanceScope() =
        TrialBalanceQuery(
            organisationId = organisationId,
            actorId = actorId,
            branchId = branchId,
            fiscalPeriodId = fiscalPeriodId,
            fromDate = fromDate,
            toDate = toDate,
        )
}

/** One account's balance as of the business date, optionally within one branch. */
data class AccountBalanceReadQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val branchId: UUID? = null,
)

/** An account's signed balance in the functional currency and in its own, as of [asOfDate]. */
data class AccountBalanceView(
    val accountId: UUID,
    val branchId: UUID?,
    val asOfDate: LocalDate,
    val functionalCurrencyCode: String,
    val balanceSigned: BigDecimal,
    val accountCurrencyCode: String,
    val accountCurrencyBalanceSigned: BigDecimal,
)
