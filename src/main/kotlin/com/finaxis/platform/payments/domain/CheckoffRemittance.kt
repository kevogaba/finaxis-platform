package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/** The life of what an employer says it deducted (ADR 0067 M15). */
enum class CheckoffRemittanceStatus {
    /** Stored, and waiting to be read. */
    UPLOADED,

    /** Something in the file could not be read, so nothing was kept. */
    REFUSED,

    /** Read; the employer's payment has yet to be named. */
    READ,

    /** The payment is short, and who stays unpaid waits for a second person. */
    PENDING,

    /** Everyone who was paid for is being credited. */
    APPROVED,

    /** Everyone who was paid for was credited. */
    CREDITED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back. */
    WITHDRAWN,
}

/** How what an employer paid for a person differs from what it was asked to deduct. */
enum class CheckoffVariance {
    /** It does not. */
    NONE,

    /** Less than asked. */
    SHORT,

    /** More than asked. */
    EXCESS,

    /** Nothing, or the file leaves them out. */
    STOPPED,

    /** They work there no longer. */
    LEFT_EMPLOYMENT,

    /** No member has this payroll number. */
    UNKNOWN,
    ;

    /** This difference once [credited] is what the payment covers of the [expected] amount. */
    fun credited(
        expected: BigDecimal,
        credited: BigDecimal,
    ): CheckoffVariance =
        when {
            this == LEFT_EMPLOYMENT || this == UNKNOWN -> this
            credited.compareTo(expected) == 0 -> NONE
            credited > expected -> EXCESS
            credited.signum() == 0 -> STOPPED
            else -> SHORT
        }
}

/** What one line of an employer's file says. Its text form shows no person. */
data class RemittedLine(
    val line: Int,
    val payrollNumber: String,
    val amount: BigDecimal,
) {
    override fun toString(): String = "RemittedLine(line=$line)"
}

/** What an employer's file says, or what is wrong with it. */
data class CheckoffRemittanceReading(
    val lines: List<RemittedLine>,
    val findings: List<StatementFinding>,
)

/** How payroll numbers are compared. */
object PayrollNumbers {
    /** As the member register keeps one: in upper case, and spaces do not count. */
    fun asRegistered(number: String): String =
        Normalizer
            .normalize(number, Normalizer.Form.NFKC)
            .filterNot(Char::isWhitespace)
            .uppercase(Locale.ROOT)
}

/**
 * Reads what an employer deducted (ADR 0067 M9, M15). The file is whole or refused: one bad line,
 * and no line of it is used. An empty amount says that nothing was deducted.
 */
object CheckoffRemittanceReader {
    /** The longest payroll number a file or a person may state. */
    const val MAX_PAYROLL_NUMBER = 100

    /** What [content] says, laid out as [layout]. */
    fun read(
        content: ByteArray,
        layout: FileLayout,
        currencyCode: String,
    ): CheckoffRemittanceReading {
        val text = LaidOutText(layout)
        val collector = LineCollector<RemittedLine>()
        val findings =
            try {
                text.forEachRow(content) { row ->
                    collector.collect { lineOf(row(), text, currencyCode) }
                }
                if (collector.findings.isEmpty() && collector.entries.all { it.isEmpty() }) {
                    listOf(StatementFinding(0, StatementFindingCode.NOTHING_DEDUCTED))
                } else {
                    collector.findings
                }
            } catch (unreadable: UnreadableStatementException) {
                listOf(unreadable.finding)
            }
        return CheckoffRemittanceReading(
            lines = if (findings.isEmpty()) collector.entries else emptyList(),
            findings = findings.take(StatementReader.MAX_FINDINGS),
        )
    }

    private fun lineOf(
        row: LaidOutRow,
        text: LaidOutText,
        currencyCode: String,
    ): RemittedLine {
        val payrollNumber =
            row[ColumnMeaning.PAYROLL_NUMBER]
                ?.let(PayrollNumbers::asRegistered)
                ?.takeIf { it.length <= MAX_PAYROLL_NUMBER }
                ?: StatementLines.refuse(row.line, StatementFindingCode.PAYROLL_NUMBER_INVALID)
        val stated = row[ColumnMeaning.AMOUNT]
        val amount = if (stated == null) BigDecimal.ZERO else text.number(stated)
        if (amount == null || !PaymentAmounts.fits(amount, currencyCode)) {
            StatementLines.refuse(row.line, StatementFindingCode.AMOUNT_INVALID)
        }
        return RemittedLine(
            row.line,
            payrollNumber,
            PaymentAmounts.atMinorUnit(amount, currencyCode),
        )
    }

    private fun RemittedLine.isEmpty(): Boolean = amount.signum() == 0
}

/** The member behind a payroll number, who may have [left] the employer. */
data class CheckoffStaff(
    val memberId: UUID,
    val left: Boolean,
)

/** One person of an employer's file, or one it leaves out. Its text form shows no person. */
data class CheckoffMatch(
    /** The first line of the person; null when the file leaves them out. */
    val lineNumber: Int?,
    val memberId: UUID?,
    /** Set exactly when nobody has it. */
    val payrollNumber: String?,
    val amount: BigDecimal,
    val expected: BigDecimal,
    val variance: CheckoffVariance,
) {
    override fun toString(): String = "CheckoffMatch(lineNumber=$lineNumber, variance=$variance)"
}

/** Compares what an employer deducted with what it was asked to (ADR 0067 M15). */
object CheckoffMatching {
    /**
     * One entry for each payroll number of [lines], whose amounts are added up, and one for
     * everybody in [expected] whom the file leaves out.
     */
    fun match(
        lines: List<RemittedLine>,
        staff: Map<String, CheckoffStaff>,
        expected: Map<UUID, BigDecimal>,
    ): List<CheckoffMatch> {
        val stated =
            lines.groupBy { it.payrollNumber }.map { (number, theirs) ->
                val person = staff[number]
                val amount = theirs.map { it.amount }.reduce(BigDecimal::add)
                val asked = person?.let { expected[it.memberId] } ?: BigDecimal.ZERO
                CheckoffMatch(
                    lineNumber = theirs.first().line,
                    memberId = person?.memberId,
                    payrollNumber = number.takeIf { person == null },
                    amount = amount,
                    expected = asked,
                    variance = kindOf(person).credited(asked, amount),
                )
            }
        val left =
            staff.values
                .filter { it.left }
                .map { it.memberId }
                .toSet()
        val missing =
            (expected.filterValues { it.signum() > 0 } - stated.mapNotNull { it.memberId }.toSet())
                .map { (member, asked) ->
                    CheckoffMatch(
                        lineNumber = null,
                        memberId = member,
                        payrollNumber = null,
                        amount = BigDecimal.ZERO,
                        expected = asked,
                        variance = kindOf(CheckoffStaff(member, member in left)),
                    ).let { it.copy(variance = it.variance.credited(asked, it.amount)) }
                }
        return stated + missing
    }

    /** What is so whatever was paid. */
    private fun kindOf(person: CheckoffStaff?): CheckoffVariance =
        when {
            person == null -> CheckoffVariance.UNKNOWN
            person.left -> CheckoffVariance.LEFT_EMPLOYMENT
            else -> CheckoffVariance.NONE
        }
}
