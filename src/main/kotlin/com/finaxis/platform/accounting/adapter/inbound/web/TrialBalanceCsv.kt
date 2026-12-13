package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.reporting.TrialBalance
import com.finaxis.platform.accounting.application.reporting.TrialBalanceLine

/**
 * The CSV form of the trial-balance export (ADR 0051): RFC 4180, CRLF records, no byte-order mark,
 * a header row and one record per account, in the JSON report's order and with its columns. The
 * five own-currency columns (ADR 0053 decision 13) are **appended** after `closing_credit`, so a
 * consumer reading by position keeps its first ten. The report-level `functional_currency_code` is
 * not a column: the file has no report-level fields, and the JSON report states it.
 *
 * Amounts are the plain decimal strings the JSON report shows, never rescaled. Every text cell goes
 * through [cell], in this order: (a) a cell whose first character is `=`, `+`, `-`, `@`, TAB or CR
 * is prefixed with a single quote, so a spreadsheet never runs it as a formula (an account's name
 * and code are tenant-typed text; the prefix is a lossy change a programmatic consumer must know);
 * (b) a cell holding a comma, a double quote, CR or LF is wrapped in double quotes with each inner
 * quote doubled. Amounts are not guarded: a negative signed amount starts with `-` and is a number,
 * not text. The same rule as the audit export's, restated here because a module may not reach into
 * another's web layer.
 */
internal object TrialBalanceCsv {
    /** The exported columns, in order, with the JSON API's snake_case names. */
    val COLUMNS: List<String> =
        listOf(
            "account_id",
            "account_code",
            "account_name",
            "account_class",
            "opening_signed",
            "debit_movement",
            "credit_movement",
            "closing_signed",
            "closing_debit",
            "closing_credit",
            "account_currency_code",
            "account_currency_opening_signed",
            "account_currency_debit_movement",
            "account_currency_credit_movement",
            "account_currency_closing_signed",
        )

    private const val RECORD_END = "\r\n"
    private val FORMULA_STARTS = setOf('=', '+', '-', '@', '\t', '\r')
    private val NEEDS_QUOTES = setOf(',', '"', '\r', '\n')

    /** The whole file: the header and one record per line of [trialBalance]. */
    fun render(trialBalance: TrialBalance): String =
        buildString {
            append(COLUMNS.joinToString(",")).append(RECORD_END)
            trialBalance.lines.forEach { append(record(it)) }
        }

    private fun record(line: TrialBalanceLine): String =
        listOf(
            line.accountId.toString(),
            cell(line.accountCode),
            cell(line.accountName),
            line.accountClass.name,
            line.openingSigned.toPlainString(),
            line.debitMovement.toPlainString(),
            line.creditMovement.toPlainString(),
            line.closingSigned.toPlainString(),
            line.closingDebit.toPlainString(),
            line.closingCredit.toPlainString(),
            cell(line.accountCurrencyCode),
            line.accountCurrencyOpeningSigned.toPlainString(),
            line.accountCurrencyDebitMovement.toPlainString(),
            line.accountCurrencyCreditMovement.toPlainString(),
            line.accountCurrencyClosingSigned.toPlainString(),
        ).joinToString(",") + RECORD_END

    /** One text cell, formula-guarded and RFC 4180 quoted as the class comment says. */
    fun cell(value: String?): String {
        if (value.isNullOrEmpty()) return ""
        val guarded = if (value.first() in FORMULA_STARTS) "'$value" else value
        return if (guarded.any { it in NEEDS_QUOTES }) {
            "\"" + guarded.replace("\"", "\"\"") + "\""
        } else {
            guarded
        }
    }
}
