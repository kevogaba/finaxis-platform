package com.finaxis.platform.payments.application.suspense

import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.allocation.AllocationPlanner
import com.finaxis.platform.payments.application.allocation.AllocationRequest
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptAllocating
import com.finaxis.platform.payments.application.receipt.ReceiptChecks
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.application.receipt.ReceiptReversalStore
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.ReceiptSplit
import com.finaxis.platform.payments.domain.RequestedPart
import com.finaxis.platform.payments.domain.RequestedSplit
import com.finaxis.platform.payments.domain.SuspenseResolutionKind
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Judges what somebody says unidentified money is, and carries it out (#577, ADR 0067 M8). */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // Each is used directly.
class SuspenseSettling(
    private val checks: ReceiptChecks,
    private val planner: AllocationPlanner,
    private val allocating: ReceiptAllocating,
    private val posting: ReceiptPosting,
    private val keeping: SuspenseKeeping,
    private val receipts: ReceiptStore,
    private val reversals: ReceiptReversalStore,
    private val accounts: SettlementAccountStore,
) {
    /**
     * [claim] in the form it is stored, once it can be carried out today. What it depends on may
     * change until it is approved, so the approval judges it again.
     */
    fun checked(
        receipt: Receipt,
        claim: SuspenseClaim,
        actor: PaymentActor,
    ): SuspenseClaim {
        val stated =
            listOfNotNull(
                claim.memberId?.let { SuspenseResolutionKind.IDENTIFY },
                claim.employerId?.let { SuspenseResolutionKind.EMPLOYER },
                claim.refundReference?.let { SuspenseResolutionKind.REFUND },
            )
        if (stated != listOf(claim.kind)) {
            unfit(
                "IDENTIFY names a member, EMPLOYER an employer, REFUND how the money was sent " +
                    "back, and no kind anything else.",
            )
        }
        if (claim.split != null && claim.kind != SuspenseResolutionKind.IDENTIFY) {
            unfit("Only a member's money is split.")
        }
        requireFree(receipt)
        val today = checks.openDay(receipt.organisationId)
        return when (claim.kind) {
            SuspenseResolutionKind.IDENTIFY -> {
                planFor(receipt, claim, actor, today)
                claim.copy(split = claim.split?.map { it.atMinorUnit(receipt.currencyCode) })
            }

            SuspenseResolutionKind.EMPLOYER -> {
                requireEmployerPayment(receipt, claim)
                claim
            }

            SuspenseResolutionKind.REFUND -> {
                accountOf(receipt)
                claim.copy(refundReference = checks.reference(claim.refundReference.orEmpty()))
            }
        }
    }

    /** Carries out [claim] on the locked, open [item] of the locked [receipt]. */
    fun settle(
        receipt: Receipt,
        item: SuspenseItem,
        claim: SuspenseClaim,
        actor: PaymentActor,
    ): SuspenseItem {
        requireFree(receipt)
        val today = checks.openDay(receipt.organisationId)
        return actingFor(receipt.organisationId, actor.actorId, receipt.branchId) {
            when (claim.kind) {
                SuspenseResolutionKind.IDENTIFY -> identify(receipt, item, claim, actor, today)
                SuspenseResolutionKind.EMPLOYER -> employer(receipt, item, claim, actor, today)
                SuspenseResolutionKind.REFUND -> refund(receipt, item, actor.actorId, today)
            }
        }
    }

    private fun identify(
        receipt: Receipt,
        item: SuspenseItem,
        claim: SuspenseClaim,
        actor: PaymentActor,
        today: LocalDate,
    ): SuspenseItem {
        val plan = planFor(receipt, claim, actor, today)
        val closed = keeping.release(item, receipt, today, actor.actorId)
        val theirs =
            receipts.identify(
                receipt,
                memberOf(claim),
                if (claim.split == null) ReceiptSplit.PRIORITY else ReceiptSplit.EXPLICIT,
                actor.actorId,
            )
        val tenantSet = posting.tenantSet(receipt.organisationId)
        allocating.carryOut(theirs, plan, actor.actorId, tenantSet)
        return closed
    }

    /** The money waits in clearing for the file that says whom it is for. */
    private fun employer(
        receipt: Receipt,
        item: SuspenseItem,
        claim: SuspenseClaim,
        actor: PaymentActor,
        today: LocalDate,
    ): SuspenseItem {
        requireEmployerPayment(receipt, claim)
        val closed = keeping.release(item, receipt, today, actor.actorId)
        receipts.identifyEmployer(receipt, checkNotNull(claim.employerId), actor.actorId)
        return closed
    }

    /** One person's part of an employer's payment is not itself such a payment. */
    private fun requireEmployerPayment(
        receipt: Receipt,
        claim: SuspenseClaim,
    ) {
        checks.requireEmployer(receipt.organisationId, checkNotNull(claim.employerId))
        if (receipt.parentReceiptId != null) unfit("This money is a part of such a payment.")
    }

    /** The bank or provider sends it back itself, so no payout is made. */
    private fun refund(
        receipt: Receipt,
        item: SuspenseItem,
        actorId: UUID,
        today: LocalDate,
    ): SuspenseItem {
        val account = accountOf(receipt)
        val closed = keeping.refund(item, receipt, account.mappingSetId, today, actorId)
        receipts.markReversed(receipt, actorId)
        return closed
    }

    private fun RequestedPart.atMinorUnit(currencyCode: String) =
        copy(amount = PaymentAmounts.atMinorUnit(amount, currencyCode))

    private fun planFor(
        receipt: Receipt,
        claim: SuspenseClaim,
        actor: PaymentActor,
        today: LocalDate,
    ): AllocationPlan {
        val member = memberOf(claim)
        if (checks.holdMember(actor, member) == MemberStandingStatus.EXITED) {
            conflict(PaymentErrors.RECEIPT_MEMBER_LEFT, "The member has left the society.")
        }
        return planner.plan(
            AllocationRequest(
                query = ObligationQuery(receipt.organisationId, member, today),
                amount = receipt.amount,
                currencyCode = receipt.currencyCode,
                split =
                    claim.split?.let { parts ->
                        RequestedSplit(
                            parts,
                            parts.fold(receipt.amount) { rest: BigDecimal, part ->
                                rest - part.amount
                            },
                        )
                    },
            ),
        )
    }

    /**
     * The account the money came to. It may have closed since: a refund records what the bank has
     * already sent back.
     */
    private fun accountOf(receipt: Receipt): SettlementAccount =
        // A member's part of an employer's payment has none: it came to where that did.
        (receipt.settlementAccountId ?: parentOf(receipt)?.settlementAccountId)
            ?.let { accounts.find(receipt.organisationId, it) }
            ?: conflict(
                PaymentErrors.SETTLEMENT_NOT_APPROVED,
                "The money did not come to an account.",
            )

    private fun parentOf(receipt: Receipt): Receipt? =
        receipt.parentReceiptId?.let { receipts.find(receipt.organisationId, it) }

    /** A receipt that somebody asks to undo is not settled meanwhile. */
    private fun requireFree(receipt: Receipt) {
        if (reversals.isWaitingFor(receipt)) {
            conflict(PaymentErrors.REVERSAL_WAITING, "Undoing this receipt waits for a decision.")
        }
    }

    private fun memberOf(claim: SuspenseClaim): UUID =
        checkNotNull(claim.memberId) { "Only a member's money is identified." }

    private fun unfit(detail: String): Nothing =
        invalid(PaymentErrors.SUSPENSE_CLAIM_INVALID, detail)
}
