package com.finaxis.platform.payments.application.cheque

import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.payments.application.receipt.ReceiptEntry
import com.finaxis.platform.payments.application.receipt.ReceiptFact
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** What members owe for cheques that bounced (#580), paid like any other fee. */
@Component
class ChequeBounceFees(
    private val cheques: ChequeStore,
    private val posting: ReceiptPosting,
) : ObligationProvider {
    override val type: ObligationType = ObligationType.FEE

    override fun owns(reference: String): Boolean = reference.startsWith(PREFIX)

    override fun obligationsOf(query: ObligationQuery): List<Obligation> =
        cheques.unpaidFees(query.organisationId, query.memberId).map { cheque ->
            val due = dueOf(cheque)
            Obligation(
                reference = "$PREFIX${cheque.id}",
                branchId = cheque.subject.branchId,
                due = due,
                expected = due,
                dueSince = cheque.settledOn,
                accepts = due,
            )
        }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun apply(payment: ObligationPayment): ObligationOutcome {
        val cheque =
            lock(payment.organisationId, UUID.fromString(payment.reference.removePrefix(PREFIX)))
        val branch = cheque.subject.branchId
        val posted =
            posting.post(
                ReceiptEntry(
                    organisationId = payment.organisationId,
                    actorId = payment.actorId,
                    branchId = branch,
                    event = PaymentPostingEvent.CHEQUE_BOUNCE_FEE,
                    mappingSetId = posting.tenantSet(payment.organisationId),
                    sourceId = cheque.id,
                    key = "cheque-fee:${payment.paymentReference}",
                    amount = payment.amount,
                    currencyCode = cheque.subject.currencyCode,
                    facts = listOf(ReceiptFact(FEE, branch)),
                    narrative = "Fee of a cheque that bounced, receipt ${cheque.subject.number}",
                ),
            )
        if (!posted.replayed) {
            check(payment.amount <= dueOf(cheque)) { "More than the fee was planned." }
            cheques.changeFeePaid(cheque, payment.amount, payment.actorId)
        }
        return ObligationOutcome.Applied(posted.journalEntryId)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun reverse(reversal: ObligationReversal): UUID {
        val paid =
            checkNotNull(cheques.feePaidBy(reversal.organisationId, reversal.journalEntryId)) {
                "This journal paid no fee of a cheque."
            }
        val cheque = lock(reversal.organisationId, paid.chequeId)
        val journalId =
            posting.reverse(
                organisationId = reversal.organisationId,
                actorId = reversal.actorId,
                branchId = cheque.subject.branchId,
                journalId = reversal.journalEntryId,
                reason = "Fee of a cheque given back, receipt ${cheque.subject.number}",
            )
        cheques.changeFeePaid(cheque, paid.amount.negate(), reversal.actorId)
        return journalId
    }

    private fun lock(
        organisationId: UUID,
        chequeId: UUID,
    ): Cheque =
        checkNotNull(cheques.find(organisationId, chequeId, forUpdate = true)) {
            "A cheque is never deleted."
        }

    private fun dueOf(cheque: Cheque): BigDecimal =
        cheque.bounce?.let { it.fee?.minus(it.feePaid) } ?: BigDecimal.ZERO

    /** How the fees name themselves. */
    companion object {
        /** What the reference of a bounce fee starts with, before the id of the cheque. */
        const val PREFIX = "cheque:"
        private const val FEE = "FEE"
    }
}
