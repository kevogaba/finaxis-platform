package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.ReceiptAuditCommands
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.allocation.AllocationPlanner
import com.finaxis.platform.payments.application.allocation.AllocationRequest
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.suspense.SuspenseKeeping
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.ReceiptSource
import com.finaxis.platform.payments.domain.ReceiptSplit
import com.finaxis.platform.payments.domain.ReceiptStatus
import com.finaxis.platform.payments.domain.RequestedSplit
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Where the money of a receipt is: in a settlement account, in the till of a session, or in
 * neither, when the society held it already.
 */
data class ReceiptPlace(
    val settlementAccountId: UUID? = null,
    val tillSessionId: UUID? = null,
)

/** What is known of the money of a receipt before any of it is posted. */
data class IncomingMoney(
    val actor: PaymentActor,
    val memberId: UUID?,
    val branchId: UUID,
    val place: ReceiptPlace,
    val amount: BigDecimal,
    val currencyCode: String,
    val reference: String,
    val split: RequestedSplit?,
    /** The employer that paid it for its staff; the money is then nobody's own. */
    val employerId: UUID? = null,
) {
    override fun toString(): String = "IncomingMoney(memberId=$memberId, place=$place)"
}

/** How the money itself is posted, and what the receipt says of it. */
data class Booking(
    val channel: ReceiptChannel,
    val businessDate: LocalDate,
    val valueDate: LocalDate,
    val payerReference: String?,
    val event: PaymentPostingEvent,
    val mappingSetId: UUID,
    /** A fact without a position is about the receipt, whose number it then carries. */
    val facts: List<ReceiptFact>,
    /** What the narrative says after the receipt's number. */
    val note: String = "",
    val source: ReceiptSource = ReceiptSource.CAPTURED,
    /** Whether the money is a cheque that has yet to clear, so that none of it pays anything. */
    val uncleared: Boolean = false,
) {
    override fun toString(): String = "Booking(channel=$channel)"
}

/**
 * Writes a receipt, whatever brought the money (ADR 0067 M5): it posts the money itself, stores the
 * receipt and pays what the plan says, all in its caller's posting transaction and under a context
 * for the branch that received it. It judges no permission and takes no lock; its callers do both.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReceiptBooking(
    private val planner: AllocationPlanner,
    private val posting: ReceiptPosting,
    private val allocating: ReceiptAllocating,
    private val suspense: SuspenseKeeping,
    private val receipts: ReceiptStore,
    private val auditService: AuditService,
) {
    /** Posts the money itself, then the receipt it names and everything it pays. */
    fun book(
        money: IncomingMoney,
        plan: AllocationPlan?,
        booking: Booking,
    ): ReceiptWithParts {
        val actor = money.actor
        return actingFor(actor.organisationId, actor.actorId, money.branchId) {
            val id = uuidV7() // The posting that comes first names the receipt.
            val number = receipts.nextNumber(actor.organisationId)
            val journal = posting.post(entry(money, id, number, booking)).journalEntryId
            store(
                money,
                plan,
                NewReceipt(
                    id = id,
                    number = number,
                    channel = booking.channel,
                    branchId = money.branchId,
                    settlementAccountId = money.place.settlementAccountId,
                    tillSessionId = money.place.tillSessionId,
                    memberId = money.memberId,
                    employerId = money.employerId,
                    parentReceiptId = null,
                    amount = money.amount,
                    currencyCode = money.currencyCode,
                    businessDate = booking.businessDate,
                    valueDate = booking.valueDate,
                    reference = money.reference,
                    payerReference = booking.payerReference,
                    split = if (booking.uncleared) null else splitOf(money),
                    settlementJournalId = journal,
                    source = booking.source,
                    status = statusOf(money, booking),
                ),
            )
        }
    }

    private fun statusOf(
        money: IncomingMoney,
        booking: Booking,
    ): ReceiptStatus =
        when {
            booking.uncleared -> ReceiptStatus.UNCLEARED
            money.employerId != null -> ReceiptStatus.SPLIT
            money.memberId == null -> ReceiptStatus.IN_SUSPENSE
            else -> ReceiptStatus.ALLOCATED
        }

    /** Stores [new], whose money is in clearing, and pays what [plan] says. */
    fun store(
        money: IncomingMoney,
        plan: AllocationPlan?,
        new: NewReceipt,
    ): ReceiptWithParts {
        val actor = money.actor
        val receipt =
            try {
                receipts.insert(actor.organisationId, new, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                // Another request recorded it meanwhile; a repeat of this one finds it.
                throw ConflictException(
                    code = PaymentErrors.RECEIPT_CONFLICT,
                    safeDetail = "This reference was recorded at the same moment.",
                    cause = ex,
                )
            }
        if (receipt.status == ReceiptStatus.IN_SUSPENSE) {
            suspense.open(receipt, new.businessDate, actor.actorId)
        } else if (plan != null) {
            val tenantSet = posting.tenantSet(actor.organisationId)
            allocating.carryOut(receipt, plan, actor.actorId, tenantSet)
        }
        val parts = receipts.partsOf(receipt)
        auditService.record(ReceiptAuditCommands.recorded(actor.actorId, receipt, parts))
        return ReceiptWithParts(receipt, parts)
    }

    /** The receipt a repeat answers with, null when the reference is new. */
    fun replayOf(money: IncomingMoney): ReceiptWithParts? {
        val organisation = money.actor.organisationId
        val known =
            receipts.findByReference(organisation, money.place, money.reference)
                ?: return null
        val parts = receipts.partsOf(known)
        val same =
            known.memberId == money.memberId &&
                known.employerId == money.employerId &&
                known.branchId == money.branchId &&
                known.amount.compareTo(money.amount) == 0 &&
                known.isSplitAs(money.split, parts)
        if (!same) {
            conflict(
                PaymentErrors.RECEIPT_CONFLICT,
                "This reference was recorded before, with other facts.",
            )
        }
        return ReceiptWithParts(known, parts)
    }

    private fun Receipt.isSplitAs(
        asked: RequestedSplit?,
        parts: List<ReceiptPart>,
    ): Boolean =
        if (asked == null) {
            split != ReceiptSplit.EXPLICIT
        } else {
            split == ReceiptSplit.EXPLICIT &&
                asked.parts
                    .map { Triple(it.type, it.reference, it.amount.stripTrailingZeros()) }
                    .toSet() ==
                parts
                    .mapNotNull { part ->
                        part.type.obligation()?.let {
                            Triple(it, part.reference, part.amount.stripTrailingZeros())
                        }
                    }.toSet()
        }

    /** What [money] pays: as its split states, or in the order of the by-laws. */
    fun planFor(
        money: IncomingMoney,
        today: LocalDate,
        memberId: UUID,
    ): AllocationPlan =
        planner.plan(
            AllocationRequest(
                query = ObligationQuery(money.actor.organisationId, memberId, today),
                amount = money.amount,
                currencyCode = money.currencyCode,
                split = money.split,
            ),
        )

    private fun entry(
        money: IncomingMoney,
        receiptId: UUID,
        number: String,
        booking: Booking,
    ) = ReceiptEntry(
        organisationId = money.actor.organisationId,
        actorId = money.actor.actorId,
        branchId = money.branchId,
        event = booking.event,
        mappingSetId = booking.mappingSetId,
        sourceId = receiptId,
        key = "receipt:$receiptId",
        amount = money.amount,
        currencyCode = money.currencyCode,
        facts = booking.facts.map { it.copy(position = it.position ?: number) },
        narrative = "Receipt $number${booking.note}",
    )

    private fun splitOf(money: IncomingMoney): ReceiptSplit? =
        when {
            money.memberId == null -> null
            money.split == null -> ReceiptSplit.PRIORITY
            else -> ReceiptSplit.EXPLICIT
        }

    /** Bounds what the payer gave. */
    fun requirePayerReference(text: String?) {
        if (text != null && (text.isBlank() || text.length > MAX_PAYER_REFERENCE)) {
            invalid(
                PaymentErrors.RECEIPT_PAYER_INVALID,
                "What the payer gave is 1 to $MAX_PAYER_REFERENCE characters.",
            )
        }
    }

    /** What the postings of receipts share. */
    companion object {
        /** Money that came to a clearing account. */
        const val RECEIVED = "RECEIVED"
        private const val MAX_PAYER_REFERENCE = 200
    }
}
