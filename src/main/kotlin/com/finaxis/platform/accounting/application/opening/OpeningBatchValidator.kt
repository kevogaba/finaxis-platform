package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.LegConversionPolicy
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** One thing that keeps a batch from being submitted or approved, at [lineNumber] if at a line. */
data class OpeningBatchProblem(
    val code: String,
    val detail: String,
    val lineNumber: Int?,
)

/**
 * Judges an opening batch's stored lines before it may be submitted or approved (#520, R6, R7).
 *
 * The same checks run at submission and again at approval, under the batch's lock, because the
 * chart, the branches, the owner's detail and the tenant's own journals can all change between the
 * two. The order is the one ADR 0061 states, and the first failing check is the refusal: the
 * functional currency, the date, no other journal, at least two lines, every line's rules, every
 * branch postable, the rounding bound, the balance, the `INTER_BRANCH` account, and the owner's
 * detail. Nothing here writes.
 */
@Component
class OpeningBatchValidator(
    private val tenants: AccountingTenantLookup,
    private val businessDates: AccountingBusinessDateLookup,
    private val journals: JournalReadStore,
    private val accounts: GlAccountStore,
    private val periods: FiscalPeriodStateStore,
    private val detail: OpeningDetailCheck,
) {
    /**
     * Refuses the first failing check of [batch]'s [lines], or passes. Submission and approval run
     * the same checks, so a batch the period, the total or a line rule would refuse at approval is
     * refused when it is submitted, where the maker can still correct it (I2).
     */
    fun requirePostable(
        batch: OpeningBatch,
        lines: List<OpeningLine>,
    ) {
        batchChecks(batch, lines).forEach { it() }
        val accountsById = accountsOf(batch, lines)
        val problems = lineProblems(batch, lines, accountsById)
        if (problems.isNotEmpty()) {
            throw InvalidOperationException(
                code = PostingErrorCodes.OPENING_LINES_INVALID,
                safeDetail =
                    OpeningProblemDetail.of(problems.map { it.lineNumber to it.code }),
            )
        }
        totalChecks(batch, lines, accountsById).forEach { it() }
    }

    /**
     * Everything [requirePostable] would refuse of [batch]'s [lines] now, in its order, so the
     * maker corrects it all at once. A batch without enough good lines is judged no further:
     * its totals mean nothing yet.
     */
    fun problems(
        batch: OpeningBatch,
        lines: List<OpeningLine>,
    ): List<OpeningBatchProblem> {
        val accountsById = accountsOf(batch, lines)
        val ofLines =
            lineProblems(batch, lines, accountsById).map {
                OpeningBatchProblem(it.code, "Line ${it.lineNumber} is not valid.", it.lineNumber)
            }
        val found = batchChecks(batch, lines).mapNotNull(::refusalOf) + ofLines
        val judgesTotals = lines.size >= MIN_LINES && ofLines.isEmpty()
        val ofTotals =
            if (judgesTotals) totalChecks(batch, lines, accountsById) else emptyList()
        return found + ofTotals.mapNotNull(::refusalOf)
    }

    private fun refusalOf(check: () -> Unit): OpeningBatchProblem? =
        try {
            check()
            null
        } catch (refusal: ApplicationException) {
            OpeningBatchProblem(refusal.code, refusal.safeDetail, lineNumber = null)
        }

    /** What does not depend on a line's own rules. */
    private fun batchChecks(
        batch: OpeningBatch,
        lines: List<OpeningLine>,
    ): List<() -> Unit> =
        listOf(
            { requireSameFunctionalCurrency(batch) },
            { requireBeforeBusinessDate(batch) },
            { requireOpenPeriod(batch) },
            { requireNoTradingYet(batch.organisationId) },
            { requireTwoLines(lines) },
        )

    /** What is judged on lines that each pass their own rules. */
    private fun totalChecks(
        batch: OpeningBatch,
        lines: List<OpeningLine>,
        accountsById: Map<UUID, GlAccount>,
    ): List<() -> Unit> =
        listOf(
            { requireBranchesPostable(batch.organisationId, lines) },
            { requireRoundingBound(lines, accountsById, batch.functionalCurrencyCode) },
            { requireBalanced(lines) },
            { requireJournalTotalsStorable(lines) },
            { requireInterBranchAccount(batch.organisationId, lines) },
            { detail.require(batch.organisationId, batch.id, lines, accountsById) },
            { detail.requireDated(batch) },
        )

    private fun accountsOf(
        batch: OpeningBatch,
        lines: List<OpeningLine>,
    ) = accounts.findByIds(batch.organisationId, lines.map { it.accountId }.toSet())

    private fun lineProblems(
        batch: OpeningBatch,
        lines: List<OpeningLine>,
        accountsById: Map<UUID, GlAccount>,
    ) = OpeningLinePolicy.validate(
        lines = lines.map { it.asInput() },
        accounts = accountsById,
        knownBranches = lines.mapNotNull { it.branchId }.toSet(),
        functionalCurrency = batch.functionalCurrencyCode,
    )

    private fun requireSameFunctionalCurrency(batch: OpeningBatch) {
        if (tenants.functionalCurrencyOf(batch.organisationId) != batch.functionalCurrencyCode) {
            throw ConflictException(
                code = PostingErrorCodes.OPENING_CURRENCY_CHANGED,
                safeDetail = "The functional currency changed since the batch was prepared.",
            )
        }
    }

    private fun requireNoTradingYet(organisationId: UUID) {
        if (journals.existsOutsideOpenings(organisationId)) {
            throw ConflictException(
                code = PostingErrorCodes.OPENING_AFTER_FIRST_JOURNAL,
                safeDetail = "The tenant has posted a journal that is not an opening.",
            )
        }
    }

    private fun requireTwoLines(lines: List<OpeningLine>) {
        if (lines.size < MIN_LINES) {
            throw InvalidOperationException(
                code = PostingErrorCodes.OPENING_BATCH_EMPTY,
                safeDetail = "An opening batch needs at least two lines.",
            )
        }
    }

    private fun requireBeforeBusinessDate(batch: OpeningBatch) {
        val business =
            businessDates.currentBusinessDate(batch.organisationId)
                ?: throw ConflictException(
                    code = PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE,
                    safeDetail = "The organisation has no business date yet.",
                )
        if (!batch.openingDate.isBefore(business.businessDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.OPENING_DATE_NOT_BEFORE_BUSINESS_DATE,
                safeDetail = "The opening date must be before the business date.",
            )
        }
    }

    /**
     * A fiscal period must be `OPEN` over the opening date, as the engine requires at approval: a
     * missing, future or closed period is refused here with the same code the engine would give
     * (I2). The engine still takes the locking read that decides the post.
     */
    private fun requireOpenPeriod(batch: OpeningBatch) {
        val period = periods.findCovering(batch.organisationId, batch.openingDate)
        val refusal =
            when (period?.status) {
                FiscalPeriodStatus.OPEN -> {
                    return
                }

                null -> {
                    PostingErrorCodes.PERIOD_NOT_FOUND to
                        "No fiscal period covers the opening date."
                }

                FiscalPeriodStatus.FUTURE -> {
                    PostingErrorCodes.PERIOD_NOT_YET_OPEN to
                        "The fiscal period covering the opening date is not yet open."
                }

                else -> {
                    PostingErrorCodes.PERIOD_CLOSED to
                        "The fiscal period covering the opening date is not open."
                }
            }
        throw ConflictException(code = refusal.first, safeDetail = refusal.second)
    }

    private fun requireBranchesPostable(
        organisationId: UUID,
        lines: List<OpeningLine>,
    ) {
        lines.mapNotNull { it.branchId }.toSet().forEach { branchId ->
            if (!tenants.isBranchPostable(organisationId, branchId)) {
                throw ConflictException(
                    code = PostingErrorCodes.BRANCH_NOT_POSTABLE,
                    safeDetail = "A branch of the opening batch is not open for posting.",
                )
            }
        }
    }

    /** The FX-rounding bound of the engine, applied to the batch's own legs (ADR 0050). */
    private fun requireRoundingBound(
        lines: List<OpeningLine>,
        accountsById: Map<UUID, GlAccount>,
        functionalCurrency: String,
    ) {
        LegConversionPolicy.requireFxRoundingLine(
            legs = lines.map(::legOf),
            functionalCurrency = functionalCurrency,
            accountOf = accountsById::get,
        )
    }

    /** The batch's functional debits and credits must be equal. */
    private fun requireBalanced(lines: List<OpeningLine>) {
        val net =
            lines.sumOf {
                if (it.side == PostingSide.DEBIT) it.functionalAmount else -it.functionalAmount
            }
        if (net.signum() != 0) {
            throw InvalidOperationException(
                code = PostingErrorCodes.OPENING_BATCH_UNBALANCED,
                safeDetail = "The opening batch's debits and credits are not equal.",
            )
        }
    }

    /**
     * Each branch's journal carries its own lines and, through the inter-branch account, the
     * balance of its net, so its debit total is the larger of that branch's debits and credits. The
     * engine refuses a journal whose total the ledger cannot hold at approval
     * (`accounting.journal_total_too_large`); the same bound is applied per journal here, so a
     * submission refuses it while the maker can still correct it (I2).
     */
    private fun requireJournalTotalsStorable(lines: List<OpeningLine>) {
        val debits = HashMap<UUID?, BigDecimal>()
        val credits = HashMap<UUID?, BigDecimal>()
        lines.forEach { line ->
            val totals = if (line.side == PostingSide.DEBIT) debits else credits
            totals.merge(line.branchId, line.functionalAmount, BigDecimal::add)
        }
        val largest =
            (debits.keys + credits.keys).fold(BigDecimal.ZERO) { largest, branch ->
                maxOf(
                    largest,
                    debits[branch] ?: BigDecimal.ZERO,
                    credits[branch] ?: BigDecimal.ZERO,
                )
            }
        if (largest.precision() - largest.scale() > MoneyPolicy.MAX_INTEGER_DIGITS) {
            throw InvalidOperationException(
                code = PostingErrorCodes.JOURNAL_TOTAL_TOO_LARGE,
                safeDetail =
                    "A journal's debit and credit totals may carry at most " +
                        "${MoneyPolicy.MAX_INTEGER_DIGITS} integer digits.",
            )
        }
    }

    /**
     * A batch whose lines span more than one branch, head office counting as one, needs the
     * tenant's `INTER_BRANCH` account. This is the engine's own rule (`InterBranchGate.accountId`,
     * ADR 0061 B2), and it holds whether or not each branch nets to zero: a check that asked only
     * for a non-zero net passed the submission and then refused the approval.
     */
    private fun requireInterBranchAccount(
        organisationId: UUID,
        lines: List<OpeningLine>,
    ) {
        if (lines.distinctBy { it.branchId }.size <= 1) {
            return
        }
        val account = accounts.findDesignated(organisationId, GlAccountDesignation.INTER_BRANCH)
        if (account?.status != GlAccountStatus.ACTIVE) {
            throw ConflictException(
                code = PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING,
                safeDetail = "The tenant has no active inter-branch account for this batch.",
            )
        }
    }

    private companion object {
        const val MIN_LINES = 2
    }
}

/** The line as the rules judge it: a stored line's own rate is its declared one. */
internal fun OpeningLine.asInput(): OpeningLineInput =
    OpeningLineInput(
        lineNumber = lineNumber,
        accountId = accountId,
        branchId = branchId,
        branchUnresolved = false,
        side = side,
        amount = amount,
        currencyCode = currencyCode,
        exchangeRate = functionalPerUnitRate,
        subledgerItemCount = subledgerItemCount,
    )

/** The engine's leg for a stored line, for the rounding bound. */
internal fun legOf(line: OpeningLine): PostingLeg =
    PostingLeg(
        accountId = line.accountId,
        side = line.side,
        amount = MonetaryAmount(line.amount, line.currencyCode),
        functionalPerUnitRate = line.functionalPerUnitRate,
        functionalAmount = line.functionalAmount,
        branchId = line.branchId,
    )
