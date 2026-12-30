package com.finaxis.platform.payments.application.allocation

import com.finaxis.platform.common.payments.MemberObligationPayment
import com.finaxis.platform.common.payments.MemberObligationPayments
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.receipt.ReceiptAllocating
import com.finaxis.platform.payments.application.receipt.ReceiptEntry
import com.finaxis.platform.payments.application.receipt.ReceiptFact
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.domain.AllocationPart
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.AllocationRules
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

/**
 * Pays what a member owes with money another product holds for them (#597, ADR 0068 N8). The money
 * is in the receipts clearing account already, as a receipt's is, and each product takes its part
 * out of it in its own branch. There is no receipt: nothing was received.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ObligationsFromHoldings(
    private val providers: ObligationProviders,
    private val posting: ReceiptPosting,
    private val bylaws: SocietyPolicy,
) : MemberObligationPayments {
    override fun owed(
        query: ObligationQuery,
        type: ObligationType?,
    ): BigDecimal = plan(query, type, MOST).parts.sumOf { it.amount }

    override fun pay(payment: MemberObligationPayment) {
        val plan = plan(payment.query, payment.type, payment.amount)
        if (plan.held.signum() != 0) {
            invalid(
                PaymentErrors.SPLIT_EXCEEDED,
                "The amount is more than the member owes.",
            )
        }
        plan.parts.forEachIndexed { index, part ->
            val amount = PaymentAmounts.atMinorUnit(part.amount, payment.currencyCode)
            apply(payment, part.copy(amount = amount), "savings:${payment.sourceId}:${index + 1}")
        }
    }

    /** What is expected this month is paid too, not only what is already due. */
    private fun plan(
        query: ObligationQuery,
        type: ObligationType?,
        amount: BigDecimal,
    ): AllocationPlan {
        val priority =
            if (type == null) {
                bylaws.forTenant(query.organisationId, query.on).paymentAllocationPriority
            } else {
                listOf(type)
            }
        val open =
            providers.openOf(query).map {
                val obligation = it.obligation
                it.copy(obligation = obligation.copy(due = obligation.due.max(obligation.expected)))
            }
        return AllocationRules.byPriority(
            amount = amount,
            open = open,
            priority = priority - ObligationType.DEPOSIT,
            excess = null,
        )
    }

    private fun apply(
        payment: MemberObligationPayment,
        part: AllocationPart,
        reference: String,
    ) {
        val organisation = payment.query.organisationId
        if (part.branchId != payment.fromBranchId) move(payment, part, reference)
        val provider = checkNotNull(providers.of(part.type, part.reference))
        val outcome =
            actingFor(organisation, payment.actorId, part.branchId) {
                provider.apply(
                    ObligationPayment(
                        organisationId = organisation,
                        actorId = payment.actorId,
                        memberId = payment.query.memberId,
                        reference = part.reference,
                        amount = part.amount,
                        paymentReference = reference,
                    ),
                )
            }
        if (outcome is ObligationOutcome.Declined) {
            conflict(
                PaymentErrors.RECEIPT_PART_DECLINED,
                "A product cannot take its part: ${outcome.code}.",
            )
        }
    }

    /** Moves the money of [part] to its own branch, as a receipt's is. */
    private fun move(
        payment: MemberObligationPayment,
        part: AllocationPart,
        reference: String,
    ) {
        val organisation = payment.query.organisationId
        val position = payment.sourceId.toString()
        actingFor(organisation, payment.actorId, payment.fromBranchId) {
            posting.post(
                ReceiptEntry(
                    organisationId = organisation,
                    actorId = payment.actorId,
                    branchId = payment.fromBranchId,
                    event = PaymentPostingEvent.CLEARING_MOVED,
                    mappingSetId = posting.tenantSet(organisation),
                    sourceId = payment.sourceId,
                    key = "$reference:moved",
                    amount = part.amount,
                    currencyCode = payment.currencyCode,
                    facts =
                        listOf(
                            ReceiptFact(
                                ReceiptAllocating.MOVED_OUT,
                                payment.fromBranchId,
                                position,
                            ),
                            ReceiptFact(ReceiptAllocating.MOVED_IN, part.branchId, position),
                        ),
                    narrative = "Savings paid to what a member owes, moved to another branch",
                ),
            )
        }
    }

    private companion object {
        /** More than any member owes, so that the plan stops at what is owed. */
        val MOST: BigDecimal = BigDecimal("99999999999999999")
    }
}
