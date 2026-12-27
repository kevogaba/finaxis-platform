package com.finaxis.platform.payments.application.cheque

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.domain.ChequeBounceReason
import com.finaxis.platform.payments.domain.ChequeDirection
import com.finaxis.platform.payments.domain.ChequeStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The receipt or the payout a cheque is about. [toString] shows no amount. */
data class ChequeSubject(
    val number: String,
    /** Null when nobody knows whose the money is after all. */
    val memberId: UUID?,
    val branchId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
) {
    override fun toString(): String = "ChequeSubject(number=$number)"
}

/** Why a cheque came back, and what the member was charged for it and paid since. */
data class ChequeBounce(
    val reason: ChequeBounceReason,
    /** Null when nothing was charged. */
    val fee: BigDecimal?,
    val feePaid: BigDecimal,
) {
    override fun toString(): String = "ChequeBounce(reason=$reason)"
}

/** A stored cheque (`V122`); who drew it stays sealed. */
data class Cheque(
    val id: UUID,
    val organisationId: UUID,
    val direction: ChequeDirection,
    val status: ChequeStatus,
    /** Set exactly for `IN`. */
    val receiptId: UUID?,
    /** Set exactly for `OUT`. */
    val payoutId: UUID?,
    /** The bank account it is paid into, or drawn on. */
    val settlementAccountId: UUID,
    val number: String,
    val bankCode: String?,
    val chequeDate: LocalDate,
    val settledOn: LocalDate?,
    val settledJournalId: UUID?,
    val bounce: ChequeBounce?,
    val subject: ChequeSubject,
    val recordedBy: UUID?,
    val recordedAt: Instant,
    val rowVersion: Long,
) {
    override fun toString(): String = "Cheque(id=$id, direction=$direction, status=$status)"
}

/** What a member's cheque says. Its drawer is personal data: [toString] shows none of it. */
data class ReceivedChequeFacts(
    val settlementAccountId: UUID,
    val number: String,
    val bankCode: String,
    val chequeDate: LocalDate,
    val drawer: String?,
) {
    override fun toString(): String = "ReceivedChequeFacts(account=$settlementAccountId)"
}

/** What the bank did with a cheque: when, and the journal that says so. */
data class ChequeSettlement(
    val on: LocalDate,
    val journalId: UUID,
)

/** Which cheques a list shows; a null shows all. */
data class ChequeFilter(
    val direction: ChequeDirection,
    val status: ChequeStatus? = null,
    val settlementAccountId: UUID? = null,
    val memberId: UUID? = null,
    val branchId: UUID? = null,
)

/** The payment of a bounce fee that a journal made. [toString] shows no amount. */
data class ChequeFeePayment(
    val chequeId: UUID,
    val amount: BigDecimal,
) {
    override fun toString(): String = "ChequeFeePayment(chequeId=$chequeId)"
}

/** Stores the cheques of a tenant (#580). */
@Suppress("TooManyFunctions") // One method per query of the port.
interface ChequeStore {
    /** Inserts the cheque that [receipt] records. */
    fun insertReceived(
        receipt: Receipt,
        facts: ReceivedChequeFacts,
        actorId: UUID,
    ): Cheque

    /**
     * Inserts the cheque [number] drawn on [settlementAccountId] for [payout].
     *
     * @throws org.springframework.dao.DuplicateKeyException when the number was used before
     */
    fun insertIssued(
        payout: Payout,
        settlementAccountId: UUID,
        number: String,
        chequeDate: LocalDate,
        actorId: UUID,
    ): Cheque

    /** One cheque, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): Cheque?

    /** The cheque under [reference], the reference of its receipt, that did not bounce. */
    fun findReceived(
        organisationId: UUID,
        reference: String,
    ): Cheque?

    /** The cheque drawn for the payout that was not cancelled, or null. */
    fun findIssued(
        organisationId: UUID,
        payoutId: UUID,
    ): Cheque?

    /**
     * The cheques paid into the account that did not bounce, have [amount] and the number
     * [reference], leading zeros aside, and are on no statement yet. Two stand for any more.
     */
    fun awaited(
        organisationId: UUID,
        settlementAccountId: UUID,
        reference: String,
        amount: BigDecimal,
    ): List<Cheque>

    /** Who drew the cheque, opened, or null when nothing was kept. */
    fun drawerOf(cheque: Cheque): String?

    /** A page of cheques whose subject is in [visibleBranchIds] (null: all), latest first. */
    fun list(
        organisationId: UUID,
        filter: ChequeFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<Cheque>

    /** Records that the locked cheque cleared. */
    fun clear(
        cheque: Cheque,
        settlement: ChequeSettlement,
        actorId: UUID,
    ): Cheque

    /** Records that the locked cheque bounced, and what the member owes for it. */
    fun bounce(
        cheque: Cheque,
        settlement: ChequeSettlement,
        bounce: ChequeBounce,
        actorId: UUID,
    ): Cheque

    /** Records that the bank paid the locked cheque. */
    fun present(
        cheque: Cheque,
        on: LocalDate,
        actorId: UUID,
    ): Cheque

    /** Records that the locked cheque was stopped. */
    fun cancel(
        cheque: Cheque,
        settlement: ChequeSettlement,
        actorId: UUID,
    ): Cheque

    /** The member's cheques whose fee is not paid in full. */
    fun unpaidFees(
        organisationId: UUID,
        memberId: UUID,
    ): List<Cheque>

    /** Adds [change], which may be negative, to what was paid of the fee of the locked cheque. */
    fun changeFeePaid(
        cheque: Cheque,
        change: BigDecimal,
        actorId: UUID,
    )

    /** What [journalId] paid of a fee, or null when it paid none. */
    fun feePaidBy(
        organisationId: UUID,
        journalId: UUID,
    ): ChequeFeePayment?

    /** Whether a cheque of the member has not cleared nor bounced. */
    fun isUnclearedFor(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean
}
