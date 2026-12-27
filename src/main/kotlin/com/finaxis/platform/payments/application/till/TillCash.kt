package com.finaxis.platform.payments.application.till

import com.finaxis.platform.accounting.JournalReversalOwner
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.TillMovementType
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A till, locked, and the session its movements belong to, locked too. */
data class HeldTill(
    val till: Till,
    val session: TillSession,
)

/**
 * The one writer of cash in a till (ADR 0067 M10): it posts what happened and writes the movement
 * and the balance beside the journal, all in its caller's posting transaction. It judges no
 * permission and takes no lock; its callers do both.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class TillCash(
    private val posting: PostingService,
    private val tenants: PaymentTenantLookup,
    private val tills: TillStore,
) {
    /**
     * Posts [transfer] in the branch of [to], where the receiver works, and moves its amount from
     * the balance of [from] to that of [to]. Returns the journal of the receiving branch.
     */
    fun transfer(
        transfer: CashTransfer,
        from: HeldTill,
        to: HeldTill,
        actorId: UUID,
    ): UUID {
        if (from.till.cashBalance < transfer.amount) {
            conflict(PaymentErrors.CASH_INSUFFICIENT, "The till holds less than the transfer.")
        }
        val receipt = post(transfer, from.till, to.till, actorId)
        check(!receipt.replayed) { "A transfer that was not received was posted before." }
        val written =
            listOf(
                Triple(from, TillMovementType.TRANSFER_OUT, transfer.amount.negate()),
                Triple(to, TillMovementType.TRANSFER_IN, transfer.amount),
            ).map { (held, type, amount) ->
                val journalId = receipt.journalOf(held.till.branchId)
                tills.move(
                    held.till,
                    held.session,
                    NewTillMovement(
                        type = type,
                        amount = amount,
                        businessDate = receipt.businessDate,
                        sourceReference = "$TRANSFER_REFERENCE${transfer.id}",
                        journalEntryId = journalId,
                    ),
                    actorId,
                )
                journalId
            }
        return written.last()
    }

    private fun post(
        transfer: CashTransfer,
        from: Till,
        to: Till,
        actorId: UUID,
    ): PostingReceipt {
        val organisation = transfer.organisationId
        val mappingSetId =
            tenants.paymentsMappingSetId(organisation)
                ?: conflict(
                    PaymentErrors.MAPPING_SET_MISSING,
                    "The tenant setting payments_mapping_set_id is not set.",
                )
        val event = PaymentPostingEvent.CASH_TRANSFERRED.name
        return posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(organisation, to.branchId, actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = event,
                        sourceId = transfer.id,
                        idempotencyKey = "$TRANSFER_REFERENCE${transfer.id}",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = event,
                        facts =
                            listOf(CASH_OUT_FACT to from, CASH_IN_FACT to to).map { (code, till) ->
                                FinancialFact(
                                    code = code,
                                    amount = MonetaryAmount(transfer.amount, till.currencyCode),
                                    positionReference = till.code,
                                    branchId = till.branchId,
                                )
                            },
                        mappingSetId = mappingSetId,
                    ),
                narrative = "Cash transfer ${from.code} to ${to.code}",
            ),
        )
    }

    private fun PostingReceipt.journalOf(branchId: UUID): UUID =
        journals.single { it.branchId == branchId }.journalEntryId

    /** What the postings of the module share. */
    companion object {
        /** The name every payments posting carries in the ledger. */
        const val SOURCE_MODULE = "payments"
        private const val TRANSFER_REFERENCE = "cash-transfer:"
        private const val CASH_OUT_FACT = "CASH_OUT"
        private const val CASH_IN_FACT = "CASH_IN"
    }
}

/**
 * Payments reverses its own journals: one reversed in accounting alone would leave the cash of a
 * till out of it.
 */
@Component
class PaymentJournalReversals : JournalReversalOwner {
    override val sourceModule: String = TillCash.SOURCE_MODULE
}
