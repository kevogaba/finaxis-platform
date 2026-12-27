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
import java.math.BigDecimal
import java.util.UUID

/** A till, locked, and the session its movements belong to, locked too. */
data class HeldTill(
    val till: Till,
    val session: TillSession,
)

/** A posting of [amount] of cash. Each fact names the till it is about; [key] names it for good. */
private data class CashEntry(
    val event: PaymentPostingEvent,
    val sourceId: UUID,
    val key: String,
    val amount: BigDecimal,
    val facts: List<Pair<String, Till>>,
    val narrative: String,
)

/**
 * The one writer of cash in a till (ADR 0067 M10), beside [TillOpeningDetail]: it posts what
 * happened and writes the movement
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
        val receipt =
            post(
                CashEntry(
                    event = PaymentPostingEvent.CASH_TRANSFERRED,
                    sourceId = transfer.id,
                    key = "$TRANSFER_REFERENCE${transfer.id}",
                    amount = transfer.amount,
                    facts = listOf(CASH_OUT_FACT to from.till, CASH_IN_FACT to to.till),
                    narrative = "Cash transfer ${from.till.code} to ${to.till.code}",
                ),
                to.till,
                actorId,
            )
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

    /**
     * Posts the excess or shortage of the counted [held] and makes the till hold what was counted.
     * Returns the journal.
     */
    fun settle(
        held: HeldTill,
        variance: TillVariance,
        actorId: UUID,
    ): UUID {
        val (till, session) = held
        val over = variance.amount.signum() > 0
        val event = if (over) PaymentPostingEvent.CASH_OVER else PaymentPostingEvent.CASH_SHORT
        // A session that is opened again may be counted wrong again, in a later version of its row.
        val key = "$VARIANCE_REFERENCE${session.id}:${session.rowVersion}"
        val receipt =
            post(
                CashEntry(
                    event = event,
                    sourceId = session.id,
                    key = key,
                    amount = variance.amount.abs(),
                    facts = listOf(event.name to till),
                    narrative = "Cash difference at ${till.code}",
                ),
                till,
                actorId,
            )
        check(!receipt.replayed) { "A difference that waited was posted before." }
        val journalId = receipt.journalOf(till.branchId)
        tills.move(
            till,
            session,
            NewTillMovement(
                type = if (over) TillMovementType.OVER else TillMovementType.SHORT,
                amount = variance.amount,
                businessDate = receipt.businessDate,
                sourceReference = key,
                journalEntryId = journalId,
            ),
            actorId,
        )
        return journalId
    }

    /** Writes [movement] of the locked [held], which its caller posted, and its balance. */
    fun record(
        held: HeldTill,
        movement: NewTillMovement,
        actorId: UUID,
    ) {
        if (held.till.cashBalance + movement.amount < BigDecimal.ZERO) {
            conflict(PaymentErrors.CASH_INSUFFICIENT, "The till holds less than this.")
        }
        tills.move(held.till, held.session, movement, actorId)
    }

    /** Posts [entry] in the branch of [at], where the person works. */
    private fun post(
        entry: CashEntry,
        at: Till,
        actorId: UUID,
    ): PostingReceipt {
        val organisation = at.organisationId
        val mappingSetId =
            tenants.paymentsMappingSetId(organisation)
                ?: conflict(
                    PaymentErrors.MAPPING_SET_MISSING,
                    "The tenant setting payments_mapping_set_id is not set.",
                )
        return posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(organisation, at.branchId, actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = entry.event.name,
                        sourceId = entry.sourceId,
                        idempotencyKey = entry.key,
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = entry.event.name,
                        facts =
                            entry.facts.map { (code, till) ->
                                FinancialFact(
                                    code = code,
                                    amount = MonetaryAmount(entry.amount, till.currencyCode),
                                    positionReference = till.code,
                                    branchId = till.branchId,
                                )
                            },
                        mappingSetId = mappingSetId,
                    ),
                narrative = entry.narrative,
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
        private const val VARIANCE_REFERENCE = "till-variance:"

        /** Cash that leaves a till. */
        const val CASH_OUT_FACT = "CASH_OUT"

        /** Cash that comes into a till. */
        const val CASH_IN_FACT = "CASH_IN"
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
