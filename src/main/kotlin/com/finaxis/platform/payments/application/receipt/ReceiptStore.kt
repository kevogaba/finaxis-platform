package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.ReceiptPartType
import com.finaxis.platform.payments.domain.ReceiptReversalOutcome
import com.finaxis.platform.payments.domain.ReceiptReversalStatus
import com.finaxis.platform.payments.domain.ReceiptSource
import com.finaxis.platform.payments.domain.ReceiptSplit
import com.finaxis.platform.payments.domain.ReceiptStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * A receipt about to be stored, once its money is posted. [payerReference] is what the payer typed:
 * personal data, sealed by the store. [toString] shows neither it nor the amount.
 */
data class NewReceipt(
    /** Made before the row, because the posting that comes first names it. */
    val id: UUID,
    val number: String,
    val channel: ReceiptChannel,
    val branchId: UUID,
    /** Set exactly for money of an account. */
    val settlementAccountId: UUID?,
    /** Set exactly for `CASH`. */
    val tillSessionId: UUID?,
    /** Null when nobody knows whose money it is. */
    val memberId: UUID?,
    /** Set exactly for the payment of an employer, which is shared among its staff (M15). */
    val employerId: UUID?,
    /** Set exactly for `CHECK_OFF`: the employer's payment this is a part of. */
    val parentReceiptId: UUID?,
    val amount: BigDecimal,
    val currencyCode: String,
    val businessDate: LocalDate,
    val valueDate: LocalDate,
    val reference: String,
    val payerReference: String?,
    /** Set exactly for `ALLOCATED`. */
    val split: ReceiptSplit?,
    /** Null exactly for `CHECK_OFF`, whose money came with the employer's payment. */
    val settlementJournalId: UUID?,
    val status: ReceiptStatus,
    val source: ReceiptSource = ReceiptSource.CAPTURED,
) {
    override fun toString(): String = "NewReceipt(id=$id, number=$number)"
}

/** A stored receipt (`V117`); what the payer typed stays sealed. [toString] shows no amount. */
data class Receipt(
    val id: UUID,
    val organisationId: UUID,
    val number: String,
    val channel: ReceiptChannel,
    val branchId: UUID,
    val settlementAccountId: UUID?,
    val tillSessionId: UUID?,
    val memberId: UUID?,
    /** The employer that paid, for its staff to share. */
    val employerId: UUID?,
    /** The employer's payment this is a member's part of. */
    val parentReceiptId: UUID?,
    val amount: BigDecimal,
    val currencyCode: String,
    val businessDate: LocalDate,
    val valueDate: LocalDate,
    val reference: String,
    val source: ReceiptSource,
    val status: ReceiptStatus,
    val split: ReceiptSplit?,
    val settlementJournalId: UUID?,
    val recordedBy: UUID?,
    val recordedAt: Instant,
    val reversedAt: Instant?,
    val rowVersion: Long,
) {
    override fun toString(): String = "Receipt(id=$id, number=$number, status=$status)"
}

/** A part of a receipt about to be stored, with the journals that applied it. */
data class NewReceiptPart(
    val sequence: Int,
    val type: ReceiptPartType,
    val reference: String,
    val branchId: UUID,
    val amount: BigDecimal,
    val journalId: UUID,
    /** The journal that moved the money to [branchId], when it was received elsewhere. */
    val clearingJournalId: UUID?,
) {
    override fun toString(): String = "NewReceiptPart(sequence=$sequence, type=$type)"
}

/** A stored part of a receipt. */
data class ReceiptPart(
    val id: UUID,
    val receiptId: UUID,
    val sequence: Int,
    val type: ReceiptPartType,
    val reference: String,
    val branchId: UUID,
    val amount: BigDecimal,
    val journalId: UUID,
    val clearingJournalId: UUID?,
    val reversalJournalId: UUID?,
) {
    override fun toString(): String = "ReceiptPart(id=$id, type=$type)"
}

/** Which receipts a list shows; a null shows all. */
data class ReceiptFilter(
    val status: ReceiptStatus? = null,
    val channel: ReceiptChannel? = null,
    val memberId: UUID? = null,
    val employerId: UUID? = null,
    val settlementAccountId: UUID? = null,
    val branchId: UUID? = null,
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    /** A whole receipt number, so at most one receipt. */
    val number: String? = null,
)

/** What the society holds for a member in one branch. */
data class HeldMoney(
    val branchId: UUID,
    val amount: BigDecimal,
) {
    override fun toString(): String = "HeldMoney(branchId=$branchId)"
}

/** Stores the receipts of a tenant and their parts. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface ReceiptStore {
    /** The tenant's next receipt number, which a rollback gives back. */
    fun nextNumber(organisationId: UUID): String

    /**
     * Inserts a receipt.
     *
     * @throws org.springframework.dao.DuplicateKeyException when its reference was recorded already
     */
    fun insert(
        organisationId: UUID,
        receipt: NewReceipt,
        actorId: UUID,
    ): Receipt

    /** Inserts a part of [receipt]. */
    fun insertPart(
        receipt: Receipt,
        part: NewReceiptPart,
        actorId: UUID,
    )

    /** One receipt, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): Receipt?

    /** What was recorded under [reference] at [place], or null. */
    fun findByReference(
        organisationId: UUID,
        place: ReceiptPlace,
        reference: String,
    ): Receipt?

    /** The parts of [receipt] in the order they were applied. */
    fun partsOf(receipt: Receipt): List<ReceiptPart>

    /** What the payer typed, opened, or null when nothing was kept. */
    fun payerReferenceOf(receipt: Receipt): String?

    /** A page of receipts in [visibleBranchIds] (null: all), latest first. */
    fun list(
        organisationId: UUID,
        filter: ReceiptFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<Receipt>

    /**
     * What is held for the member, by branch: what receipts left, less what was applied since and
     * what is paid back or on its way. A branch where that is nothing is left out.
     */
    fun heldFor(
        organisationId: UUID,
        memberId: UUID,
    ): List<HeldMoney>

    /**
     * Whether it is certain that the money of [receipt] came: a statement line shows it, or its
     * cheque cleared.
     */
    fun isMatched(receipt: Receipt): Boolean

    /** Records that [part] was undone by [journalId]. */
    fun markPartReversed(
        organisationId: UUID,
        part: ReceiptPart,
        journalId: UUID,
        actorId: UUID,
    )

    /** Records that the locked [receipt] was undone. */
    fun markReversed(
        receipt: Receipt,
        actorId: UUID,
    ): Receipt

    /** Records that the locked [receipt], in suspense until now, is of [memberId]. */
    fun identify(
        receipt: Receipt,
        memberId: UUID,
        split: ReceiptSplit,
        actorId: UUID,
    ): Receipt

    /** Records that the locked [receipt], in suspense until now, is a payment of [employerId]. */
    fun identifyEmployer(
        receipt: Receipt,
        employerId: UUID,
        actorId: UUID,
    ): Receipt

    /** Records that nobody knows whose the money of the locked [receipt] is after all. */
    fun toSuspense(
        receipt: Receipt,
        actorId: UUID,
    ): Receipt

    /**
     * Records that the money of the locked [receipt], a cheque, is in the bank account
     * [settlementAccountId] since [on]. Its status stays for the caller to change.
     */
    fun moveToBank(
        receipt: Receipt,
        settlementAccountId: UUID,
        on: LocalDate,
        actorId: UUID,
    ): Receipt

    /** Records that the cheque of the locked [receipt] was not honoured. */
    fun markBounced(
        receipt: Receipt,
        actorId: UUID,
    ): Receipt
}

/** A request to undo a receipt, and its decision. */
data class ReceiptReversal(
    val id: UUID,
    val organisationId: UUID,
    val receiptId: UUID,
    val requestReason: String,
    val status: ReceiptReversalStatus,
    val outcome: ReceiptReversalOutcome?,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ReceiptReversal(id=$id, status=$status)"
}

/** Which requests to undo a receipt to list; null is any. */
data class ReversalFilter(
    val status: ReceiptReversalStatus?,
    val receiptId: UUID?,
)

/** Stores the requests to undo receipts. */
interface ReceiptReversalStore {
    /**
     * Inserts a `PENDING` request.
     *
     * @throws org.springframework.dao.DuplicateKeyException when one already waits
     */
    fun insert(
        receipt: Receipt,
        reason: String,
        actorId: UUID,
    ): ReceiptReversal

    /** One request, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): ReceiptReversal?

    /** A page of requests on receipts of [visibleBranchIds] (null: all), latest first. */
    fun list(
        organisationId: UUID,
        filter: ReversalFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<ReceiptReversal>

    /** Decides the locked, pending [reversal]; [outcome] and [reason] as its status asks. */
    fun decide(
        reversal: ReceiptReversal,
        to: ReceiptReversalStatus,
        outcome: ReceiptReversalOutcome?,
        reason: String?,
        actorId: UUID,
    ): ReceiptReversal

    /** Whether undoing [receipt] waits for a decision. */
    fun isWaitingFor(receipt: Receipt): Boolean

    /** Whether undoing any receipt of the member waits for a decision. */
    fun isWaitingFor(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean
}
