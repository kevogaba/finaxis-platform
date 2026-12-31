package com.finaxis.platform.common.payments

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What a member's money can pay (ADR 0067 M5), one kind for each product. The order of the entries
 * is the order in which money is applied when the by-laws state none.
 */
enum class ObligationType {
    /** Fees and charges, such as the entrance fee. */
    FEE,

    /** Loan repayments. */
    LOAN,

    /** Shares. */
    SHARES,

    /** Savings and other deposits. */
    DEPOSIT,
}

/** Which member's obligations are asked for, as they stand on [on], a business date. */
data class ObligationQuery(
    val organisationId: UUID,
    val memberId: UUID,
    val on: LocalDate,
)

/**
 * One thing a member can pay, in the tenant's functional currency at its minor unit.
 * [toString] shows no amount.
 */
data class Obligation(
    /** The provider's own name for it, 1 to 200 characters, one of a kind for its type. */
    val reference: String,
    /** Where the product posts it. */
    val branchId: UUID,
    /** What is payable now, zero when nothing is. */
    val due: BigDecimal,
    /** What the member should pay in the month of the date asked for, [due] included. */
    val expected: BigDecimal,
    /** Since when the oldest part of [due] is payable; null when nothing is. */
    val dueSince: LocalDate?,
    /** The most it can take now, such as under an ownership cap; null for no limit. */
    val accepts: BigDecimal?,
    /** What the society calls it, such as a share product's name; null when it has no name. */
    val name: String? = null,
    /**
     * The most it can take by the end of the month of the date asked for. It is more than [accepts]
     * where the member will owe more by then, such as interest that is not earned yet.
     */
    val acceptsInMonth: BigDecimal? = accepts,
) {
    override fun toString(): String = "Obligation(reference=$reference)"
}

/** Money to apply to one obligation. [paymentReference] names it for good: it is applied once. */
data class ObligationPayment(
    val organisationId: UUID,
    /** Who recorded the payment. */
    val actorId: UUID,
    val memberId: UUID,
    /** [Obligation.reference]. */
    val reference: String,
    val amount: BigDecimal,
    /** The payment's own durable name, up to 100 characters; never a person's. */
    val paymentReference: String,
) {
    override fun toString(): String = "ObligationPayment(paymentReference=$paymentReference)"
}

/** A payment that was applied and is undone. */
data class ObligationReversal(
    val organisationId: UUID,
    /** Who approved undoing it, who is not the person who recorded the payment. */
    val actorId: UUID,
    /** [ObligationPayment.paymentReference]. */
    val paymentReference: String,
    /** The journal [ObligationOutcome.Applied] named. */
    val journalEntryId: UUID,
    /** Why; it is stored on the product's own record only. */
    val reason: String,
) {
    override fun toString(): String = "ObligationReversal(paymentReference=$paymentReference)"
}

/** What became of an [ObligationPayment]. */
sealed interface ObligationOutcome {
    /** The product took it and posted [journalEntryId], now or when it was first asked. */
    data class Applied(
        val journalEntryId: UUID,
    ) : ObligationOutcome

    /**
     * The product wrote nothing: the member's own circumstances do not allow it, for the stable
     * refusal [code]. The caller decides whether the money goes elsewhere.
     */
    data class Declined(
        val code: String,
    ) : ObligationOutcome
}

/**
 * How a product takes money for what its members owe it (#569, ADR 0067 M1, M5). A product declares
 * one bean for its [type]; one that shares its type with another product answers [owns].
 *
 * Every method runs in the caller's transaction, with the member locked, and trusts its caller,
 * which has authorised the act: it checks no permission. The product posts its own entry, out of
 * the clearing account the money was received in, in the obligation's own branch.
 */
interface ObligationProvider {
    /** What this product is owed. */
    val type: ObligationType

    /**
     * Whether this product named [reference], for a type that several products serve, such as fees.
     * Two products of one type never name an obligation alike.
     */
    fun owns(reference: String): Boolean = true

    /**
     * What keeps this product from taking money out of the tenant's receipts clearing account on
     * [on], such as a posting rule that debits another one: the name of the event, or null when
     * nothing does. It is asked before the tenant lets all its payments come through receipts.
     */
    fun unready(
        organisationId: UUID,
        on: LocalDate,
    ): String? = null

    /**
     * What the member can pay, in any order, one entry for each reference. A deduction schedule
     * asks too (#575), with nothing locked, for a date that may be the first of next month.
     */
    fun obligationsOf(query: ObligationQuery): List<Obligation>

    /**
     * Where this product takes money that nothing else was due for, or null when it has no such
     * place. It may be one of [obligationsOf]. Only the product that keeps savings has one.
     */
    fun excessTargetOf(query: ObligationQuery): Obligation? = null

    /**
     * Applies [payment] once: a repeat of its reference answers as the first did. It throws only
     * where the whole receipt has to be refused.
     */
    fun apply(payment: ObligationPayment): ObligationOutcome

    /**
     * Undoes a payment and returns the journal that did. It throws a refusal when the product can
     * no longer give the money back, which refuses the whole reversal.
     */
    fun reverse(reversal: ObligationReversal): UUID
}
