package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.allocation.ObligationProviders
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.domain.AllocationPart
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.ReceiptPartType
import com.finaxis.platform.payments.domain.ReceiptSplit
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** The name under which a product applies part [sequence] of [receipt], once. */
private fun paymentReference(
    receipt: Receipt,
    sequence: Int,
): String = "receipt:${receipt.id}:$sequence"

/**
 * Carries out the plan of a receipt whose money is in clearing (ADR 0067 M3, M5): each product
 * takes its part, in the branch of what it pays, and the rest is held for the member. All of it is
 * the caller's one posting transaction.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReceiptAllocating(
    private val providers: ObligationProviders,
    private val posting: ReceiptPosting,
    private val receipts: ReceiptStore,
) {
    /**
     * Applies [plan] to the stored [receipt]. A part a product declines is held when the by-laws
     * made the split, and refuses the whole receipt when a person stated it.
     */
    fun carryOut(
        receipt: Receipt,
        plan: AllocationPlan,
        actorId: UUID,
        tenantSetId: UUID,
    ) {
        val member = checkNotNull(receipt.memberId) { "Only a member's receipt is allocated." }
        var held = plan.held
        // Money identified for the second time keeps the parts of the first, all undone.
        var sequence = receipts.partsOf(receipt).size
        plan.parts.forEach { part ->
            val next = sequence + 1
            val journal = apply(receipt, member, part, next, actorId)
            if (journal == null) {
                held += part.amount
            } else {
                sequence = next
                receipts.insertPart(
                    receipt,
                    NewReceiptPart(
                        sequence = next,
                        type = ReceiptPartType.of(part.type),
                        reference = part.reference,
                        branchId = part.branchId,
                        amount = part.amount,
                        journalId = journal,
                        clearingJournalId = move(receipt, part, next, actorId, tenantSetId),
                    ),
                    actorId,
                )
            }
        }
        if (held.signum() > 0) hold(receipt, member, held, sequence + 1, actorId, tenantSetId)
    }

    /** The product's journal, or null when it declined and the money may go elsewhere. */
    private fun apply(
        receipt: Receipt,
        member: UUID,
        part: AllocationPart,
        sequence: Int,
        actorId: UUID,
    ): UUID? {
        val provider =
            checkNotNull(providers.of(part.type, part.reference)) {
                "Nothing serves ${part.type}."
            }
        val outcome =
            actingFor(receipt.organisationId, actorId, part.branchId) {
                provider.apply(
                    ObligationPayment(
                        organisationId = receipt.organisationId,
                        actorId = actorId,
                        memberId = member,
                        reference = part.reference,
                        amount = part.amount,
                        paymentReference = paymentReference(receipt, sequence),
                    ),
                )
            }
        return when (outcome) {
            is ObligationOutcome.Applied -> outcome.journalEntryId
            is ObligationOutcome.Declined -> declined(receipt, outcome)
        }
    }

    private fun declined(
        receipt: Receipt,
        outcome: ObligationOutcome.Declined,
    ): Nothing? =
        if (receipt.split == ReceiptSplit.PRIORITY) {
            null
        } else {
            conflict(
                PaymentErrors.RECEIPT_PART_DECLINED,
                "A product cannot take a stated part: ${outcome.code}.",
            )
        }

    /** Moves the money of [part] to its own branch, when it was received in another. */
    private fun move(
        receipt: Receipt,
        part: AllocationPart,
        sequence: Int,
        actorId: UUID,
        tenantSetId: UUID,
    ): UUID? {
        if (part.branchId == receipt.branchId) return null
        return posting
            .post(
                ReceiptEntry(
                    organisationId = receipt.organisationId,
                    actorId = actorId,
                    branchId = receipt.branchId,
                    event = PaymentPostingEvent.CLEARING_MOVED,
                    mappingSetId = tenantSetId,
                    sourceId = receipt.id,
                    key = "receipt:${receipt.id}:$sequence:moved",
                    amount = part.amount,
                    currencyCode = receipt.currencyCode,
                    facts =
                        listOf(
                            ReceiptFact(MOVED_OUT, receipt.branchId, receipt.number),
                            ReceiptFact(MOVED_IN, part.branchId, receipt.number),
                        ),
                    narrative = "Receipt ${receipt.number}, moved to another branch",
                ),
            ).journalEntryId
    }

    @Suppress("LongParameterList") // What one entry of the ledger and one row need.
    private fun hold(
        receipt: Receipt,
        member: UUID,
        amount: BigDecimal,
        sequence: Int,
        actorId: UUID,
        tenantSetId: UUID,
    ) {
        val posted =
            posting.post(
                ReceiptEntry(
                    organisationId = receipt.organisationId,
                    actorId = actorId,
                    branchId = receipt.branchId,
                    event = PaymentPostingEvent.EXCESS_HELD,
                    mappingSetId = tenantSetId,
                    sourceId = receipt.id,
                    key = "receipt:${receipt.id}:$sequence:held",
                    amount = amount,
                    currencyCode = receipt.currencyCode,
                    facts = listOf(ReceiptFact(HELD, receipt.branchId, member.toString())),
                    narrative = "Receipt ${receipt.number}, held for the member",
                ),
            )
        receipts.insertPart(
            receipt,
            NewReceiptPart(
                sequence = sequence,
                type = ReceiptPartType.HELD,
                reference = member.toString(),
                branchId = receipt.branchId,
                amount = amount,
                journalId = posted.journalEntryId,
                clearingJournalId = null,
            ),
            actorId,
        )
    }

    /** The facts the tenants' rules name. */
    companion object {
        /** Money that leaves clearing in the branch that received it. */
        const val MOVED_OUT = "CLEARING_OUT"

        /** The same money in clearing of the branch it is for. */
        const val MOVED_IN = "CLEARING_IN"

        /** Money held for a member. */
        const val HELD = "HELD"
    }
}

/** Undoes what [ReceiptAllocating] did, the last part first (ADR 0067 M7). */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReceiptUndoing(
    private val providers: ObligationProviders,
    private val posting: ReceiptPosting,
    private val receipts: ReceiptStore,
    private val cash: ReceiptCash,
) {
    /** Undoes the money itself, once none of it pays anything, and marks the receipt reversed. */
    fun undoMoney(
        receipt: Receipt,
        actorId: UUID,
    ): Receipt {
        val journal = reverse(receipt, checkNotNull(receipt.settlementJournalId), actorId)
        cash.putBack(receipt, journal, actorId)
        return receipts.markReversed(receipt, actorId)
    }

    /**
     * Gives back every part of the locked [receipt] that is in force, so that its money is in
     * clearing again. One part that cannot be given back refuses all of it.
     */
    fun giveBackParts(
        receipt: Receipt,
        reason: String,
        actorId: UUID,
    ) {
        val inForce = receipts.partsOf(receipt).filter { it.reversalJournalId == null }
        inForce.asReversed().forEach { part ->
            val journal =
                if (part.type == ReceiptPartType.HELD) {
                    release(receipt, part, actorId)
                } else {
                    giveBack(receipt, part, reason, actorId)
                }
            receipts.markPartReversed(receipt.organisationId, part, journal, actorId)
        }
    }

    /** Held money is given back only while it is still held. */
    private fun release(
        receipt: Receipt,
        part: ReceiptPart,
        actorId: UUID,
    ): UUID {
        val held =
            receipts
                .heldFor(receipt.organisationId, checkNotNull(receipt.memberId))
                .firstOrNull { it.branchId == part.branchId }
                ?.amount ?: BigDecimal.ZERO
        if (held < part.amount) {
            conflict(
                PaymentErrors.HELD_MONEY_INSUFFICIENT,
                "Money of this receipt that was held has been used since.",
            )
        }
        return reverse(receipt, part.journalId, actorId)
    }

    private fun giveBack(
        receipt: Receipt,
        part: ReceiptPart,
        reason: String,
        actorId: UUID,
    ): UUID {
        val type = checkNotNull(part.type.obligation())
        val provider = checkNotNull(providers.of(type, part.reference)) { "Nothing serves $type." }
        val journal =
            actingFor(receipt.organisationId, actorId, part.branchId) {
                provider.reverse(
                    ObligationReversal(
                        organisationId = receipt.organisationId,
                        actorId = actorId,
                        paymentReference = paymentReference(receipt, part.sequence),
                        journalEntryId = part.journalId,
                        reason = reason,
                    ),
                )
            }
        part.clearingJournalId?.let { reverse(receipt, it, actorId) }
        return journal
    }

    /** The ledger is told the receipt's number, never what a person typed. */
    private fun reverse(
        receipt: Receipt,
        journalId: UUID,
        actorId: UUID,
    ): UUID =
        posting.reverse(
            organisationId = receipt.organisationId,
            actorId = actorId,
            branchId = receipt.branchId,
            journalId = journalId,
            reason = "Receipt ${receipt.number} undone",
        )
}
