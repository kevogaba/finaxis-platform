package com.finaxis.platform.payments.domain

import java.math.BigDecimal

/** One payment in a file. Its text form shows no person. */
data class PayoutFileLine(
    val payoutNumber: String,
    val beneficiary: PayoutBeneficiary,
    val amount: BigDecimal,
) {
    override fun toString(): String = "PayoutFileLine($payoutNumber)"
}

/**
 * Writes the payments of a batch as its bank or provider reads them (#572, ADR 0067 M4, M9): the
 * columns of the profile in their order, one payment a line.
 */
object PayoutFileWriter {
    /** The file, or null when its character set cannot hold a name in it. */
    fun write(
        layout: FileLayout,
        lines: List<PayoutFileLine>,
        currencyCode: String,
    ): ByteArray? =
        DelimitedFileWriter.write(
            layout,
            lines.mapIndexed { index, line ->
                layout.columns.map { cell(it, layout, line, index + 1, currencyCode) }
            },
        )

    private fun cell(
        column: FileColumn,
        layout: FileLayout,
        line: PayoutFileLine,
        sequence: Int,
        currencyCode: String,
    ): String =
        when (column.meaning) {
            ColumnMeaning.AMOUNT -> DelimitedFileWriter.amount(line.amount, layout, currencyCode)
            ColumnMeaning.REFERENCE -> line.payoutNumber
            ColumnMeaning.PURPOSE -> "Payout ${line.payoutNumber}"
            ColumnMeaning.SEQUENCE -> sequence.toString()
            ColumnMeaning.FIXED_TEXT -> column.text.orEmpty()
            else -> beneficiaryCell(column.meaning, line.beneficiary)
        }

    /** Providers take a phone number without its plus. */
    private fun beneficiaryCell(
        meaning: ColumnMeaning,
        beneficiary: PayoutBeneficiary,
    ): String =
        when (meaning) {
            ColumnMeaning.BENEFICIARY_NAME -> beneficiary.holderName
            ColumnMeaning.ACCOUNT -> beneficiary.account.removePrefix("+")
            ColumnMeaning.BANK_CODE -> beneficiary.bankCode.orEmpty()
            ColumnMeaning.BRANCH_CODE -> beneficiary.branchCode.orEmpty()
            else -> error("A payout file has no column ${meaning.name}.")
        }
}
