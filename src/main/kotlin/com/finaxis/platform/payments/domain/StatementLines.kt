package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.time.LocalDate

/** What every statement reader shares: decoding, limits, and how a line's parts are kept. */
internal object StatementLines {
    /** The most transactions, or people of one employer, that one file may hold. */
    const val MAX_LINES = 150_000

    private const val MAX_TEXT = 1_000
    private const val MAX_MEMBER_NUMBER = 50
    private const val BYTE_ORDER_MARK = "\uFEFF"
    private val SPACES = Regex("[\\s\\u00A0]+")

    /** [content] as text of [charset], or a refusal of the file. */
    fun decode(
        content: ByteArray,
        charset: Charset,
    ): String =
        try {
            charset
                .newDecoder()
                .decode(ByteBuffer.wrap(content))
                .toString()
                .removePrefix(BYTE_ORDER_MARK)
        } catch (_: CharacterCodingException) {
            unreadable()
        }

    /** Refuses the file as a whole, or for what is at [line]. */
    fun unreadable(line: Int = 0): Nothing = refuse(line, StatementFindingCode.FILE_UNREADABLE)

    /** Stops reading with [code] at [line]. */
    fun refuse(
        line: Int,
        code: StatementFindingCode,
    ): Nothing = throw UnreadableStatementException(StatementFinding(line, code))

    /**
     * The provider's reference as it is compared: upper case, single spaces, null when there is
     * none. It is refused when the column cannot hold it, for a shortened one could be another's.
     */
    fun reference(
        text: String?,
        line: Int,
    ): String? {
        if (text == null || tidy(text) == null) return null
        return PaymentReferences.normalised(text)
            ?: refuse(line, StatementFindingCode.REFERENCE_TOO_LONG)
    }

    /** Free text with single spaces, its first 1,000 characters; null when there is none. */
    fun text(text: String?): String? = tidy(text)?.take(MAX_TEXT)

    /**
     * What a payer typed as a member number, upper case and without spaces. Payers type anything
     * there, so what no member number could be is kept as nothing.
     */
    fun memberNumber(text: String?): String? =
        text
            ?.replace(SPACES, "")
            ?.uppercase()
            ?.takeIf { it.isNotEmpty() && it.length <= MAX_MEMBER_NUMBER }

    /** An entry, or a refusal of an [amount] that is not above zero in the currency. */
    @Suppress("LongParameterList") // One for each part of a line; the readers name them all.
    fun entry(
        line: Int,
        bookedOn: LocalDate,
        valueDate: LocalDate?,
        direction: StatementDirection,
        amount: BigDecimal,
        currencyCode: String,
        reference: String?,
        text: StatementText,
    ): StatementEntry {
        if (amount.signum() <= 0 || !PaymentAmounts.fits(amount, currencyCode)) {
            refuse(line, StatementFindingCode.AMOUNT_INVALID)
        }
        return StatementEntry(
            line = line,
            key =
                StatementLineKey(
                    bookedOn = bookedOn,
                    direction = direction,
                    amount = PaymentAmounts.atMinorUnit(amount, currencyCode),
                    reference = reference(reference, line),
                ),
            valueDate = valueDate ?: bookedOn,
            text = text,
        )
    }

    private fun tidy(text: String?): String? =
        text?.replace(SPACES, " ")?.trim()?.takeIf { it.isNotEmpty() }
}

/** Collects the lines of one file, with everything wrong with them. */
internal class LineCollector<T : Any> {
    /** What was read. */
    val entries = ArrayList<T>()

    /** What is wrong. */
    val findings = ArrayList<StatementFinding>()

    /** How many lines were met, readable or not. */
    private var met = 0
    private var account: String? = null

    /** Keeps what [read] gives; null is a line that says nothing, a refusal a finding. */
    fun collect(read: () -> T?) {
        try {
            read()?.let { entries += it }
        } catch (unreadable: UnreadableStatementException) {
            findings += unreadable.finding
        }
        if (++met > StatementLines.MAX_LINES) {
            StatementLines.refuse(0, StatementFindingCode.TOO_MANY_LINES)
        }
    }

    /** Refuses a file that says it is about another account than an earlier part of it did. */
    fun account(stated: String?) {
        val number = stated?.filterNot { it.isWhitespace() }?.uppercase()
        if (number.isNullOrEmpty()) return
        val first = account ?: number.also { account = it }
        if (first != number) StatementLines.refuse(0, StatementFindingCode.ACCOUNTS_MIXED)
    }
}

/** What a statement says, with the balance it ends on. */
internal fun LineCollector<StatementEntry>.reading(closingBalance: BigDecimal?): StatementReading =
    StatementReading(entries, closingBalance, findings)
