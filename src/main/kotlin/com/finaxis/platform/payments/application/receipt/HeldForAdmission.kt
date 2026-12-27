package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.member.AdmissionMoney
import com.finaxis.platform.member.AdmissionPaid
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.ActorOnRecord
import com.finaxis.platform.payments.domain.AllocationPart
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.ReceiptChannel
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * Pays an entrance fee, and what a new member owes, out of the money held since they applied
 * (#583, ADR 0067 M6). It is one receipt of its own kind, whose parts say what became of the money.
 * The admission authorised it, so it checks no permission.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class HeldForAdmission(
    private val receipts: ReceiptStore,
    private val booking: ReceiptBooking,
    private val posting: ReceiptPosting,
) : AdmissionMoney {
    override fun covers(
        organisationId: UUID,
        memberId: UUID,
        fee: BigDecimal,
    ): Boolean = receipts.heldFor(organisationId, memberId).any { it.amount >= fee }

    override fun settle(admission: AdmissionPaid) {
        val held = heldFor(admission)
        val rest = held.amount - admission.fee
        val more = if (rest.signum() > 0) planOf(admission, held.branchId, rest) else emptyList()
        val fee =
            AllocationPart(
                type = ObligationType.FEE,
                reference = admission.feeReference,
                branchId = admission.homeBranchId,
                amount = admission.fee,
            )
        val parts = listOf(fee) + more
        booking.book(
            money(admission, held.branchId, parts.sumOf { it.amount }),
            AllocationPlan(parts, held = BigDecimal.ZERO),
            Booking(
                channel = ReceiptChannel.INTERNAL,
                businessDate = admission.admittedOn,
                valueDate = admission.admittedOn,
                payerReference = null,
                event = PaymentPostingEvent.HELD_MONEY_APPLIED,
                mappingSetId = posting.tenantSet(admission.organisationId),
                facts =
                    listOf(
                        ReceiptFact(
                            ReceiptAllocating.HELD,
                            held.branchId,
                            admission.memberId.toString(),
                        ),
                    ),
                note = ", from money held",
            ),
        )
    }

    /** A branch that holds enough for the fee, the member's own if it does. */
    private fun heldFor(admission: AdmissionPaid): HeldMoney =
        receipts
            .heldFor(admission.organisationId, admission.memberId)
            .filter { it.amount >= admission.fee }
            .minWithOrNull(
                compareBy({ it.branchId != admission.homeBranchId }, { it.branchId.toString() }),
            ) ?: conflict(
            PaymentErrors.HELD_MONEY_INSUFFICIENT,
            "The society holds less than the entrance fee for this member.",
        )

    /** What [rest] pays by the by-laws; what nothing is due for simply stays held. */
    private fun planOf(
        admission: AdmissionPaid,
        branchId: UUID,
        rest: BigDecimal,
    ): List<AllocationPart> =
        booking
            .planFor(money(admission, branchId, rest), admission.admittedOn, admission.memberId)
            .parts

    private fun money(
        admission: AdmissionPaid,
        branchId: UUID,
        amount: BigDecimal,
    ) = IncomingMoney(
        actor = ActorOnRecord.of(admission.actorId, admission.organisationId),
        memberId = admission.memberId,
        branchId = branchId,
        place = ReceiptPlace(),
        amount = amount,
        currencyCode = admission.currencyCode,
        reference = "ADMISSION:${admission.memberId.toString().uppercase()}",
        split = null,
    )
}
