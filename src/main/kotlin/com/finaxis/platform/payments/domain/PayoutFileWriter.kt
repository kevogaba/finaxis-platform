package com.finaxis.platform.payments.domain

import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.nio.charset.Charset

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
 * columns of the profile in their order, one payment a line. A text is quoted where it needs to
 * be; an amount has two or no decimals, as its currency has, and no group separator.
 */
object PayoutFileWriter {
    private const val LINE_END = "\r\n"
    private const val QUOTE = '"'

    /** The file, or null when its character set cannot hold a name in it. */
    fun write(
        layout: FileLayout,
        lines: List<PayoutFileLine>,
        currencyCode: String,
    ): ByteArray? {
        val charset = Charset.forName(layout.encoding.charsetName)
        val header =
            listOf(layout.columns.map { it.header.orEmpty() }).takeIf { layout.hasHeader }.orEmpty()
        val records =
            header +
                lines.mapIndexed { index, line ->
                    layout.columns.map { cell(it, layout, line, index + 1, currencyCode) }
                }
        val file = ByteArrayOutputStream()
        val encodable = charset.newEncoder()
        records.forEach { cells ->
            val text =
                cells.joinToString(layout.delimiter.character.toString()) { quoted(it, layout) }
            if (!encodable.canEncode(text)) return null
            file.writeBytes((text + LINE_END).toByteArray(charset))
        }
        return file.toByteArray()
    }

    private fun cell(
        column: FileColumn,
        layout: FileLayout,
        line: PayoutFileLine,
        sequence: Int,
        currencyCode: String,
    ): String =
        when (column.meaning) {
            ColumnMeaning.AMOUNT -> amount(line.amount, layout, currencyCode)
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

    private fun amount(
        amount: BigDecimal,
        layout: FileLayout,
        currencyCode: String,
    ): String =
        PaymentAmounts
            .atMinorUnit(amount, currencyCode)
            .toPlainString()
            .replace(".", layout.decimalSeparator)

    private fun quoted(
        text: String,
        layout: FileLayout,
    ): String {
        val special = charArrayOf(QUOTE, layout.delimiter.character, '\r', '\n')
        val plain = text.indexOfAny(special) < 0 && text == text.trim()
        return if (plain) text else "$QUOTE${text.replace("$QUOTE", "$QUOTE$QUOTE")}$QUOTE"
    }
}
