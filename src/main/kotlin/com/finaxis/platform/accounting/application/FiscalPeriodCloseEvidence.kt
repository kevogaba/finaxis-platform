package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What a close established about a period while it held the period's exclusive lock, so a reopen
 * can show what had been reported (#363, COA-15).
 *
 * Recorded as metadata on the `CLOSE` row of `fiscal_period_transition_log`, which is the period's
 * own history and which accounting permissions gate - and **not** in `audit_event`, whose rows hold
 * identifiers, enumerations, dates, counts and lengths only (#366): the totals are amounts, and
 * `audit.view` holders read every audit row without any accounting permission. The audit row for
 * the same close names the period and carries the one flag that fits that rule,
 * `periodEndOverridden`.
 *
 * The totals are the period's **movement**, summed from `journal_line.functional_amount` over
 * `[periodStart, periodEnd]`. Debits equal credits or the close is refused, so a recorded proof is
 * always a balanced one; what an auditor reads here is how much moved and over how many accounts.
 *
 * @property accountsMoved how many accounts had any movement in the period.
 * @property periodEndOverridden whether the close ran before the period's last day, which only an
 * explicit override with a reason permits.
 * @property accountsRevalued how many monetary foreign accounts the close confirmed were carried at
 * the closing rate (ADR 0055 decision 7); zero when the tenant has none, and for a close recorded
 * before revaluation existed.
 * @property yearEnd the period's year when it is the year's final period, so its close is the
 * year-end close (ADR 0059): carried to the lifecycle service to post the closing journals, and
 * never stored in the proof.
 */
data class FiscalPeriodCloseEvidence(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val businessDate: LocalDate,
    val debitTotal: BigDecimal,
    val creditTotal: BigDecimal,
    val accountsMoved: Int,
    val periodEndOverridden: Boolean,
    val accountsRevalued: Int = 0,
    val yearEnd: FiscalYearPosition? = null,
) {
    /** The transition-log metadata this evidence is stored as: one nested object under [KEY]. */
    fun toMetadata(): Map<String, Any?> =
        mapOf(
            KEY to
                mapOf(
                    PERIOD_START to periodStart.toString(),
                    PERIOD_END to periodEnd.toString(),
                    BUSINESS_DATE to businessDate.toString(),
                    DEBIT_TOTAL to debitTotal.toPlainString(),
                    CREDIT_TOTAL to creditTotal.toPlainString(),
                    ACCOUNTS_MOVED to accountsMoved,
                    PERIOD_END_OVERRIDDEN to periodEndOverridden,
                    ACCOUNTS_REVALUED to accountsRevalued,
                ),
        )

    /** The evidence's metadata key and the shape [fromMetadata] reads back. */
    companion object {
        /** The key under which the evidence is stored in the `CLOSE` row's metadata. */
        const val KEY = "closeProof"

        private const val PERIOD_START = "periodStart"
        private const val PERIOD_END = "periodEnd"
        private const val BUSINESS_DATE = "businessDate"
        private const val DEBIT_TOTAL = "debitTotal"
        private const val CREDIT_TOTAL = "creditTotal"
        private const val ACCOUNTS_MOVED = "accountsMoved"
        private const val PERIOD_END_OVERRIDDEN = "periodEndOverridden"
        private const val ACCOUNTS_REVALUED = "accountsRevalued"

        /** Reads the evidence back from the nested object [toMetadata] wrote; null when absent. */
        fun fromMetadata(proof: Map<*, *>?): FiscalPeriodCloseEvidence? =
            proof?.entries?.associate { it.key.toString() to it.value }?.let {
                FiscalPeriodCloseEvidence(
                    periodStart = LocalDate.parse(it.getValue(PERIOD_START).toString()),
                    periodEnd = LocalDate.parse(it.getValue(PERIOD_END).toString()),
                    businessDate = LocalDate.parse(it.getValue(BUSINESS_DATE).toString()),
                    debitTotal = BigDecimal(it.getValue(DEBIT_TOTAL).toString()),
                    creditTotal = BigDecimal(it.getValue(CREDIT_TOTAL).toString()),
                    accountsMoved = (it.getValue(ACCOUNTS_MOVED) as Number).toInt(),
                    periodEndOverridden = it.getValue(PERIOD_END_OVERRIDDEN) as Boolean,
                    accountsRevalued = (it[ACCOUNTS_REVALUED] as Number?)?.toInt() ?: 0,
                )
            }
    }
}

/**
 * Reads back what a period's latest close recorded. Declared here and implemented by an adapter
 * over `fiscal_period_transition_log`, so the application layer never reads the log's JSON.
 */
interface FiscalPeriodCloseEvidenceReader {
    /**
     * The evidence the period's most recent `CLOSE` transition recorded, or null when it was never
     * closed, or was closed before evidence was recorded. A reopen does not remove it: the log is
     * append-only, so after a close, a reopen and a second close this is the second close's, and
     * the first one's stays on its own row.
     */
    fun latestCloseEvidence(key: FiscalPeriodKey): FiscalPeriodCloseEvidence?
}
