package com.finaxis.platform.accounting.application.revaluation

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A foreign monetary account a revaluation considers: `ACTIVE` or `INACTIVE`, `is_monetary`, and
 * in a currency other than the tenant's functional one (ADR 0055 decision 2).
 */
data class RevaluableAccount(
    val accountId: UUID,
    val accountCode: String,
    val currencyCode: String,
)

/**
 * One account's position at one branch scope at the period end: `F`, the signed balance in the
 * account's own currency, and `Φ`, the signed functional value the ledger carries it at (debit
 * positive, ADR 0053). A null [branchId] is the head-office and branchless series.
 */
data class RevaluationPosition(
    val accountId: UUID,
    val accountCode: String,
    val currencyCode: String,
    val branchId: UUID?,
    val foreignBalance: BigDecimal,
    val functionalBalance: BigDecimal,
)

/** The approved `CLOSING` rate a position is revalued at, and the `exchange_rate` row it is. */
data class ClosingRate(
    val exchangeRateId: UUID,
    val currencyCode: String,
    val rateDate: LocalDate,
    val functionalPerUnitRate: BigDecimal,
)

/**
 * A position with its roll-forward worked out (ADR 0055 decision 1). [rate], [target] and
 * [adjustment] are null together exactly when the currency has no approved closing rate.
 */
data class RevaluationLine(
    val position: RevaluationPosition,
    val rate: ClosingRate?,
    val target: BigDecimal?,
    val adjustment: BigDecimal?,
) {
    /** Whether the line needs a journal: it has a rate and its adjustment is not zero. */
    val needsAdjustment: Boolean get() = adjustment != null && adjustment.signum() != 0
}

/**
 * What a revaluation would do at [asOf]: every monetary foreign position with its working, and the
 * currencies that hold a position and have no approved closing rate. Computed identically for the
 * preview, the run and the close's readiness check, so the three cannot disagree.
 */
data class RevaluationPlan(
    val asOf: LocalDate,
    val lines: List<RevaluationLine>,
    val missingRateCurrencies: List<String>,
) {
    /** The lines that need a journal. */
    val adjustments: List<RevaluationLine> get() = lines.filter { it.needsAdjustment }

    /** How many distinct accounts the plan covers. */
    val accountCount: Int get() = lines.map { it.position.accountId }.distinct().size

    /** Whether the plan is empty: the tenant has no monetary foreign position at [asOf]. */
    val notApplicable: Boolean get() = lines.isEmpty()
}

/** The rounding of decision 1, as pure arithmetic. */
object FxRevaluationPolicy {
    /** `target = round(F x r, functional minor unit, HALF_EVEN)` (ADR 0055 decision 1). */
    fun target(
        foreignBalance: BigDecimal,
        rate: BigDecimal,
        functionalMinorUnitDigits: Int,
    ): BigDecimal =
        foreignBalance.multiply(rate).setScale(functionalMinorUnitDigits, RoundingMode.HALF_EVEN)

    /** `adjustment = target - Φ`: positive debits the account, negative credits it. */
    fun adjustment(
        target: BigDecimal,
        functionalBalance: BigDecimal,
    ): BigDecimal = target.subtract(functionalBalance)
}

/** One run as recorded (`fx_revaluation_run`). */
data class FxRevaluationRunRecord(
    val id: UUID,
    val organisationId: UUID,
    val fiscalPeriodId: UUID,
    val runNumber: Int,
    val revaluationDate: LocalDate,
    val functionalCurrencyCode: String,
    val linesConsidered: Int,
    val linesAdjusted: Int,
    val journalsPosted: Int,
    val createdAt: OffsetDateTime,
    val createdBy: UUID,
)

/** One considered position as recorded (`fx_revaluation_line`). */
data class FxRevaluationLineRecord(
    val id: UUID,
    val runId: UUID,
    val accountId: UUID,
    val branchId: UUID?,
    val currencyCode: String,
    val foreignBalance: BigDecimal,
    val functionalBalance: BigDecimal,
    val closingRate: BigDecimal,
    val exchangeRateId: UUID,
    val targetFunctional: BigDecimal,
    val adjustmentFunctional: BigDecimal,
    val journalEntryId: UUID?,
)

/** What a run inserts. The store stamps the identifiers it generates and the time. */
data class NewFxRevaluationRun(
    val organisationId: UUID,
    val fiscalPeriodId: UUID,
    val revaluationDate: LocalDate,
    val functionalCurrencyCode: String,
    val linesConsidered: Int,
    val linesAdjusted: Int,
    val journalsPosted: Int,
    val createdBy: UUID,
)

/** What a line inserts: the working of [line] and the journal that posted its adjustment. */
data class NewFxRevaluationLine(
    val runId: UUID,
    val organisationId: UUID,
    val line: RevaluationLine,
    val journalEntryId: UUID?,
    val createdBy: UUID,
)

/** What a run listing narrows to. */
data class FxRevaluationRunFilter(
    val fiscalPeriodId: UUID? = null,
)
