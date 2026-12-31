package com.finaxis.platform.lending.domain

import com.finaxis.platform.jooq.tables.references.RECEIPT
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** How a loan stands. */
enum class LoanStatus {
    /** It was paid out and something of it may still be owed. */
    ACTIVE,

    /** It was cleared. */
    CLOSED,

    /** Its payout was undone. */
    CANCELLED,
}

/** What happened to a loan. */
enum class LoanMovementType {
    /** Money was paid out, or set aside to clear an earlier loan. */
    DISBURSEMENT,

    /** A charge was held back from the loan or added to it. */
    CHARGE,

    /** The member paid. */
    REPAYMENT,

    /** A charge fell due. */
    FEE,

    /** A penalty was charged. */
    PENALTY,

    /** Interest, a charge or a penalty was waived. */
    WAIVER,

    /** What was overdue became principal. */
    ARREARS_CAPITALISED,

    /** The society brought the loan in with its opening balances. */
    OPENING,

    /** An earlier movement was undone. */
    REVERSAL,
}

/** Where a repayment came from. */
enum class RepaymentSource {
    /** A receipt that payments recorded. */
    RECEIPT,

    /** The member's deposits. */
    DEPOSITS,

    /** The member's shares. */
    SHARES,

    /** A new loan that cleared this one. */
    NEW_LOAN,
}

/** The part of a debt that a fact of a posting is about (ADR 0069 N9). Penalties are fees. */
enum class LoanFact {
    /** The loan itself. */
    PRINCIPAL,

    /** The interest it earned. */
    INTEREST,

    /** Its charges and penalties. */
    FEES,
}

/**
 * What is owed on a loan, or what a movement does to it: added when positive, taken off when
 * negative.
 */
data class LoanParts(
    val principal: BigDecimal = BigDecimal.ZERO,
    val interest: BigDecimal = BigDecimal.ZERO,
    val fees: BigDecimal = BigDecimal.ZERO,
    val penalty: BigDecimal = BigDecimal.ZERO,
) {
    /** All of it together. */
    val total: BigDecimal get() = principal + interest + fees + penalty

    /** Whether nothing is below zero. */
    val isOwed: Boolean get() = all.all { it.signum() >= 0 }

    private val all get() = listOf(principal, interest, fees, penalty)

    /** What is owed after [movement]. */
    operator fun plus(movement: LoanParts): LoanParts =
        LoanParts(
            principal + movement.principal,
            interest + movement.interest,
            fees + movement.fees,
            penalty + movement.penalty,
        )

    /** The opposite of this. */
    operator fun unaryMinus(): LoanParts =
        LoanParts(principal.negate(), interest.negate(), fees.negate(), penalty.negate())

    /** Whether [other] is the same amounts, whatever their decimals. */
    fun isSameAs(other: LoanParts): Boolean =
        all.zip(other.all).all { (mine, theirs) -> mine.compareTo(theirs) == 0 }

    /** How much of it [fact] names, without its sign. */
    fun amountOf(fact: LoanFact): BigDecimal =
        when (fact) {
            LoanFact.PRINCIPAL -> principal
            LoanFact.INTEREST -> interest
            LoanFact.FEES -> fees + penalty
        }.abs()

    /** The facts that are about a part which is not zero. */
    val changed: Set<LoanFact>
        get() =
            buildSet {
                if (principal.signum() != 0) add(LoanFact.PRINCIPAL)
                if (interest.signum() != 0) add(LoanFact.INTEREST)
                if (fees.signum() != 0 || penalty.signum() != 0) add(LoanFact.FEES)
            }

    /** The part that [fact] names, and nothing of the others. */
    fun only(fact: LoanFact): LoanParts =
        when (fact) {
            LoanFact.PRINCIPAL -> LoanParts(principal = principal)
            LoanFact.INTEREST -> LoanParts(interest = interest)
            LoanFact.FEES -> LoanParts(fees = fees, penalty = penalty)
        }

    override fun toString(): String = "LoanParts([redacted])"
}

/** The source references that lending gives its own movements; no payment may use one. */
@Suppress("TooManyFunctions") // One for each thing that a movement can come from.
object LoanReferences {
    private const val REVERSAL = "reversal:"
    private const val PAYOUT = "payout:"
    private const val PAYMENT = "payment:"
    private const val OFFSET = "offset:"
    private const val PENALTY = "penalty:"
    private const val REFINANCE = "refinance:"
    private const val RESTRUCTURE = "restructure:"
    private const val OPENING = "opening:"

    /** What the name of every charge of an instalment starts with, before a colon. */
    const val DUE = "due"

    /** What the name of every waiver starts with, before a colon. */
    const val WAIVER = "waiver"

    /** What the name of every charge for clearing a loan early starts with, before a colon. */
    const val PAYOFF = "payoff"

    /** Whether [reference] looks like one of these. */
    fun isReserved(reference: String): Boolean = reference.startsWith(REVERSAL)

    /** The undoing of the movement [movementId]. */
    fun reversalOf(movementId: UUID): String = "$REVERSAL$movementId"

    /** The payout [disbursementId] of a loan. */
    fun payout(disbursementId: UUID): String = "$PAYOUT$disbursementId"

    /** The charge [chargeCode] that the payout [disbursementId] took. */
    fun payoutCharge(
        disbursementId: UUID,
        chargeCode: String,
    ): String = "${payout(disbursementId)}:$chargeCode"

    /** What of the payout [disbursementId] paid an earlier loan off, on the new loan. */
    fun refinanced(disbursementId: UUID): String = "${payout(disbursementId)}:refinanced"

    /** The clearing of an earlier loan by the payout [disbursementId] of a new one. */
    fun clearedBy(disbursementId: UUID): String = "$REFINANCE$disbursementId"

    /** The arrears that the application [applicationId] had added to the principal. */
    fun restructure(applicationId: UUID): String = "$RESTRUCTURE$applicationId"

    /** The bringing in of a loan with the opening balances of the batch [batchId]. */
    fun opening(batchId: UUID): String = "$OPENING$batchId"

    /** A repayment out of a receipt that payments calls [paymentReference]. */
    fun payment(paymentReference: String): String = "$PAYMENT$paymentReference"

    /** What the offset [offsetId] did as a whole, or the part [fact] of the loan that it paid. */
    fun offset(
        offsetId: UUID,
        fact: LoanFact? = null,
    ): String = "$OFFSET$offsetId" + fact?.let { ":${it.name}" }.orEmpty()

    /** The charge [chargeCode] for clearing a loan early that the repayment [repayment] brought. */
    fun payoffCharge(
        chargeCode: String,
        repayment: String,
    ): String = "$PAYOFF:$chargeCode:$repayment"

    /** The charge [chargeCode] of the instalment that was due on [dueOn]. */
    fun due(
        dueOn: LocalDate,
        chargeCode: String,
    ): String = "$DUE:$dueOn:$chargeCode"

    /** What the instalment that was due on [dueOn] cost for being late on [on]. */
    fun penalty(
        dueOn: LocalDate,
        on: LocalDate,
    ): String = "$PENALTY$dueOn:$on"

    /** The due date of the instalment that the [penalty] of this name is for. */
    fun penalisedInstalment(penalty: String): LocalDate = LocalDate.parse(penalty.split(':')[1])

    /** What the waiver [waiverId] took off a loan. */
    fun waiver(waiverId: UUID): String = "$WAIVER:$waiverId"

    /** Whether [reference] is a charge that fell due with an instalment, or a penalty for one. */
    fun isOfInstalment(reference: String): Boolean =
        reference.startsWith("$DUE:") || reference.startsWith(PENALTY)

    /** The payout that [reference], made by [payout], names. */
    fun payoutOf(reference: String): UUID {
        require(reference.startsWith(PAYOUT)) { "The payout is of nothing that lending pays." }
        return UUID.fromString(reference.removePrefix(PAYOUT))
    }
}
