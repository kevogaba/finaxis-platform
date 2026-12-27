package com.finaxis.platform.payments.domain

import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.nio.charset.Charset

/**
 * Writes the lines of a file as its [FileLayout] says (ADR 0067 M9). A text is quoted where it
 * needs to be; an amount has two or no decimals, as its currency has, and no group separator.
 */
internal object DelimitedFileWriter {
    private const val LINE_END = "\r\n"
    private const val QUOTE = '"'

    /** The file of [records], or null when its character set cannot hold a text in it. */
    fun write(
        layout: FileLayout,
        records: List<List<String>>,
    ): ByteArray? {
        val charset = Charset.forName(layout.encoding.charsetName)
        val header =
            listOf(layout.columns.map { it.header.orEmpty() }).takeIf { layout.hasHeader }.orEmpty()
        val file = ByteArrayOutputStream()
        val encodable = charset.newEncoder()
        (header + records).forEach { cells ->
            val text =
                cells.joinToString(layout.delimiter.character.toString()) { quoted(it, layout) }
            if (!encodable.canEncode(text)) return null
            file.writeBytes((text + LINE_END).toByteArray(charset))
        }
        return file.toByteArray()
    }

    /** An amount with the marks of [layout]. */
    fun amount(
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
