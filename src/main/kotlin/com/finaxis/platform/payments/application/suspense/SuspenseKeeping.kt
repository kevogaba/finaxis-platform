package com.finaxis.platform.payments.application.suspense

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.payments.PaymentDeadlines
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptEntry
import com.finaxis.platform.payments.application.receipt.ReceiptFact
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.SuspenseStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Puts the money of a receipt in suspense and takes it out again (#577, ADR 0067 M8), in the
 * caller's posting transaction and under the context the caller installed. It judges no
 * permission.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class SuspenseKeeping(
    private val posting: ReceiptPosting,
    private val mappingSets: AccountMappingSets,
    private val deadlines: PaymentDeadlines,
    private val items: SuspenseItemStore,
) {
    /**
     * Moves the money of [receipt], which is in clearing, to suspense. The item keeps the member
     * the receipt still names, so it is opened before the receipt stops naming them.
     */
    fun open(
        receipt: Receipt,
        today: LocalDate,
        actorId: UUID,
    ): SuspenseItem {
        val round = items.of(receipt).size + 1
        val journal =
            post(
                receipt,
                PaymentPostingEvent.SUSPENSE_OPENED,
                posting.tenantSet(receipt.organisationId),
                "receipt:${receipt.id}:suspense:$round",
                actorId,
            )
        return items.open(
            receipt = receipt,
            openedOn = today,
            deadline = deadlines.of(receipt.organisationId, receipt.branchId, today),
            journalId = journal,
            actorId = actorId,
        )
    }

    /** Moves the money of [item] back to clearing, from where its member's parts are paid. */
    fun release(
        item: SuspenseItem,
        receipt: Receipt,
        today: LocalDate,
        actorId: UUID,
    ): SuspenseItem =
        leave(
            item,
            receipt,
            PaymentPostingEvent.SUSPENSE_RELEASED,
            posting.tenantSet(receipt.organisationId),
            actorId,
        ).let { items.close(item, SuspenseStatus.IDENTIFIED, today, it, actorId) }

    /** Takes the money of [item] out of the account that [mappingSetId] books. */
    fun refund(
        item: SuspenseItem,
        receipt: Receipt,
        mappingSetId: UUID,
        today: LocalDate,
        actorId: UUID,
    ): SuspenseItem =
        leave(
            item,
            receipt,
            PaymentPostingEvent.SUSPENSE_REFUNDED,
            mappingSetId,
            actorId,
        ).let { items.close(item, SuspenseStatus.REFUNDED, today, it, actorId) }

    /** Undoes [item] because its receipt was a mistake. */
    fun undo(
        item: SuspenseItem,
        receipt: Receipt,
        today: LocalDate,
        actorId: UUID,
    ): SuspenseItem {
        val journal =
            posting.reverse(
                organisationId = item.organisationId,
                actorId = actorId,
                branchId = item.branchId,
                journalId = item.openingJournalId,
                reason = "Receipt ${receipt.number} undone",
            )
        return items.close(item, SuspenseStatus.REVERSED, today, journal, actorId)
    }

    /**
     * Posts [event] for [item] under [mappingSetId], which has to draw on the very account the
     * money was put in: a tenant may have chosen another set since.
     */
    private fun leave(
        item: SuspenseItem,
        receipt: Receipt,
        event: PaymentPostingEvent,
        mappingSetId: UUID,
        actorId: UUID,
    ): UUID {
        val organisation = item.organisationId
        val filled =
            mappingSets.accountPosted(organisation, item.openingJournalId, AccountRole.SUSPENSE)
        val drawn = mappingSets.accountOf(organisation, mappingSetId, AccountRole.SUSPENSE)
        if (filled == null || filled != drawn) {
            conflict(
                PaymentErrors.SUSPENSE_NOT_MAPPED,
                "The mapping set does not map SUSPENSE to the account the money is in.",
            )
        }
        return post(receipt, event, mappingSetId, "suspense:${item.id}:left", actorId)
    }

    private fun post(
        receipt: Receipt,
        event: PaymentPostingEvent,
        mappingSetId: UUID,
        key: String,
        actorId: UUID,
    ): UUID =
        posting
            .post(
                ReceiptEntry(
                    organisationId = receipt.organisationId,
                    actorId = actorId,
                    branchId = receipt.branchId,
                    event = event,
                    mappingSetId = mappingSetId,
                    sourceId = receipt.id,
                    key = key,
                    amount = receipt.amount,
                    currencyCode = receipt.currencyCode,
                    facts = listOf(ReceiptFact(UNIDENTIFIED, receipt.branchId, receipt.number)),
                    narrative = "Receipt ${receipt.number}, unidentified money",
                ),
            ).journalEntryId

    /** The fact the tenants' rules name. */
    companion object {
        /** Money whose owner nobody knows, or no longer has to look for. */
        const val UNIDENTIFIED = "UNIDENTIFIED"
    }
}
