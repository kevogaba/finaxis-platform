package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.classification.ClassificationRequirements
import com.finaxis.platform.accounting.application.classification.GlAccountClassificationStore
import com.finaxis.platform.accounting.application.classification.IncompleteAccountsQuery
import com.finaxis.platform.accounting.application.classification.ReportingLineFilter
import com.finaxis.platform.accounting.application.classification.ReportingLineStore
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.IntegrityCheck
import com.finaxis.platform.accounting.application.opening.OpeningBatchStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.CashFlowSection
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The cash flow and the changes in equity, read through the classifications of the tenant's pack
 * (ADR 0061 D12, W6, B6, #526).
 *
 * Balances are [LedgerBalanceSnapshot]'s, the balance sheet's own, and the movement that is set
 * apart is [StatementMovementQueries.movementsByClass]. An account a statement would have to
 * drop is refused by name, by the completeness report's own rule, and each figure set is checked
 * against the ledger before it is returned. There is never an "other" line.
 */
@Service
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class ClassifiedStatementService(
    private val balanceSnapshot: LedgerBalanceSnapshot,
    private val movements: StatementMovementQueries,
    private val chart: ChartReportingQueries,
    private val requirements: ClassificationRequirements,
    private val lines: ReportingLineStore,
    private val classifications: GlAccountClassificationStore,
    private val openings: OpeningBatchStore,
    private val windows: ReportWindowResolver,
    private val tenants: AccountingTenantLookup,
    private val permissions: AccountingPermissionGuard,
    private val snapshots: SnapshotIsolationGuard,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) {
    /** The indirect-method cash flow of a window. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun cashFlowStatement(query: ClassifiedStatementQuery): ClassifiedStatement<CashFlowFigures> {
        requireReportView(query.actorId, query.organisationId, query.branchId)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "A cash flow statement",
        )
        return statement(query, ClassificationScheme.CASH_FLOW) { ledger, lines, lineOf ->
            requireNoEquityAsCash(query.organisationId, ledger, lines, lineOf)
            val figures = CashFlowPolicy.figures(ledger, lines, lineOf)
            if (!figures.reconciled) {
                refuseUnreconciled(
                    query.organisationId,
                    IntegrityCheck.CASH_FLOW,
                    PostingErrorCodes.CASH_FLOW_UNRECONCILED,
                )
            }
            figures
        }
    }

    /** The changes in equity of a window. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun changesInEquity(
        query: ClassifiedStatementQuery,
    ): ClassifiedStatement<ChangesInEquityFigures> {
        requireReportView(query.actorId, query.organisationId, query.branchId)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "A statement of changes in equity",
        )
        return statement(query, ClassificationScheme.EQUITY_COMPONENT) { ledger, lines, lineOf ->
            val figures = ChangesInEquityPolicy.figures(ledger, lines, lineOf)
            if (!figures.reconciled) {
                refuseUnreconciled(
                    query.organisationId,
                    IntegrityCheck.CHANGES_IN_EQUITY,
                    PostingErrorCodes.CHANGES_IN_EQUITY_UNRECONCILED,
                )
            }
            figures
        }
    }

    /**
     * What both statements share: the window, the pack's lines of [scheme] in the language, the
     * accounts' lines, and the figures of the window and, when asked, of the year before it, each
     * computed by [compute] in the one snapshot.
     */
    private fun <F> statement(
        query: ClassifiedStatementQuery,
        scheme: ClassificationScheme,
        compute: (WindowLedger, List<StatementLine>, Map<UUID, UUID>) -> F,
    ): ClassifiedStatement<F> {
        val window =
            windows.resolve(
                query.organisationId,
                query.fiscalPeriodId,
                query.fromDate,
                query.toDate,
            )
        requireBranchInOrganisation(query.organisationId, query.branchId)
        val active = requirements.packOf(query.organisationId) ?: refuseNoPack()
        val language = languageOf(query, active.pack.languages, active.pack.defaultLanguage)
        val statementLines = linesOf(active, scheme, language)
        requireClassified(query.organisationId, active, scheme)
        val lineOf =
            classifications.linesByAccount(
                query.organisationId,
                active.pack.packId,
                active.asOf,
                scheme,
            )
        val currency = functionalCurrencyOf(query.organisationId)
        val reads = Reads(query, currency)

        fun period(period: ReportWindow) =
            StatementPeriod(
                reads.dates(period),
                compute(reads.ledgerOf(period), statementLines, lineOf),
            )

        val comparative =
            if (query.comparative) {
                val (from, to) = ComparativeDates.window(window.fromDate, window.toDate)
                period(ReportWindow(from, to, null))
            } else {
                null
            }
        return ClassifiedStatement(
            functionalCurrencyCode = currency,
            branchId = query.branchId,
            packVersionId = active.pack.packVersionId,
            languageCode = language,
            current = period(window),
            comparative = comparative,
        )
    }

    /** The reads of one request's figure sets: a date both use is read once. */
    private inner class Reads(
        private val query: ClassifiedStatementQuery,
        private val currency: String,
    ) {
        private val classes =
            chart
                .accountsById(query.organisationId)
                .mapValues { it.value.accountClass }
        private val balances = mutableMapOf<LocalDate, Map<UUID, BigDecimal>>()
        private val booksOpenedOn =
            openings
                .list(query.organisationId, OpeningBatchStatus.POSTED, 0, 1)
                .firstOrNull()
                ?.openingDate

        fun dates(window: ReportWindow): StatementDates {
            // Null when the books opened at or after the window's end: it covers no day.
            val coversFrom =
                listOfNotNull(window.fromDate, booksOpenedOn?.plusDays(1))
                    .max()
                    .takeIf { it <= window.toDate }
            return StatementDates(
                window.fiscalPeriodId,
                window.fromDate,
                window.toDate,
                coversFrom,
                booksOpenedOn,
            )
        }

        fun ledgerOf(window: ReportWindow) =
            WindowLedger(
                classes = classes,
                before = at(window.fromDate.minusDays(1)),
                after = at(window.toDate),
                classed =
                    movements
                        .movementsByClass(
                            query.organisationId,
                            query.branchId,
                            window.fromDate,
                            window.toDate,
                        ).groupBy { it.movementClass }
                        .mapValues { entry -> entry.value.associate { it.accountId to it.signed } },
            )

        private fun at(date: LocalDate) =
            balances.getOrPut(date) {
                balanceSnapshot
                    .balancesAsOf(query.organisationId, query.branchId, currency, date)
                    .mapValues { it.value.functional }
            }
    }

    private fun languageOf(
        query: ClassifiedStatementQuery,
        supported: List<String>,
        defaultLanguage: String,
    ): String =
        (query.languageCode ?: defaultLanguage).takeIf { it in supported }
            ?: refuseLanguage()

    private fun linesOf(
        active: ClassificationRequirements.ActivePack,
        scheme: ClassificationScheme,
        language: String,
    ): List<StatementLine> =
        lines
            .list(ReportingLineFilter(active.pack.packId, active.asOf, scheme), 0, MAXIMUM_LINES)
            .map {
                StatementLine(
                    it.id,
                    it.lineCode,
                    it.labels[language] ?: refuseLanguage(),
                    it.section,
                )
            }

    private fun requireClassified(
        organisationId: UUID,
        active: ClassificationRequirements.ActivePack,
        scheme: ClassificationScheme,
    ) {
        val query =
            IncompleteAccountsQuery(organisationId, active.pack.packId, active.asOf, setOf(scheme))
        val missing = classifications.countIncomplete(query)
        if (missing == 0L) return
        val codes = classifications.listIncomplete(query, 0, NAMED_ACCOUNTS).map { it.code }
        val more = if (missing > codes.size) " and ${missing - codes.size} more" else ""
        throw InvalidOperationException(
            code = PostingErrorCodes.STATEMENT_ACCOUNTS_UNCLASSIFIED,
            safeDetail =
                "These accounts are not classified under ${scheme.name}: " +
                    "${codes.joinToString()}$more. " +
                    "See GET /accounting/classifications/incomplete.",
        )
    }

    /**
     * An equity account stored on a cash line, from before classification refused it or through a
     * replaced line whose successor is a cash line, would give a wrong cash figure that may still
     * tie out. It is a configuration error, not a ledger one, so it raises no integrity alert.
     */
    private fun requireNoEquityAsCash(
        organisationId: UUID,
        ledger: WindowLedger,
        lines: List<StatementLine>,
        lineOf: Map<UUID, UUID>,
    ) {
        val cashLines = lines.filter { it.section == CashFlowSection.CASH }.map { it.id }.toSet()
        val wrong =
            ledger.classes.keys.filter {
                ledger.classes[it] == AccountClass.EQUITY &&
                    lineOf[it] in cashLines &&
                    ledger.carries(it)
            }
        if (wrong.isEmpty()) return
        val accounts = chart.accountsById(organisationId)
        val codes = wrong.map { accounts.getValue(it).accountCode }.sorted()
        val more =
            if (codes.size > NAMED_ACCOUNTS) " and ${codes.size - NAMED_ACCOUNTS} more" else ""
        throw InvalidOperationException(
            code = PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE,
            safeDetail =
                "These equity accounts are classified to a cash line: " +
                    "${codes.take(NAMED_ACCOUNTS).joinToString()}$more. " +
                    "Classify each to a line of another section.",
        )
    }

    private fun refuseNoPack(): Nothing =
        throw ConflictException(
            code = PostingErrorCodes.CLASSIFICATION_PACK_MISSING,
            safeDetail = "The organisation has no regulatory pack in force.",
        )

    private fun refuseLanguage(): Nothing =
        throw InvalidOperationException(
            code = PostingErrorCodes.STATEMENT_LANGUAGE_UNAVAILABLE,
            safeDetail = "The statement is not available in this language.",
        )

    private fun refuseUnreconciled(
        organisationId: UUID,
        check: IntegrityCheck,
        code: String,
    ): Nothing {
        telemetry.integrityViolation(check, organisationId)
        throw ConflictException(
            code = code,
            safeDetail =
                "The statement for this scope does not reconcile to the ledger; the ledger " +
                    "needs investigation before the statement can be trusted.",
        )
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

    /**
     * `accounting_report.view` for the report's scope, asked before any store call. Mirrored in
     * the other report services, which a private method cannot share (the read-gate rule follows
     * only a class's own methods to its guard); see [FinancialStatementService].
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

    private fun functionalCurrencyOf(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw InvalidOperationException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    private companion object {
        /** Far above any pack's lines of one scheme (20 in the seeded ones). */
        const val MAXIMUM_LINES = 500

        /** How many unclassified account codes a refusal names. */
        const val NAMED_ACCOUNTS = 50
    }
}
