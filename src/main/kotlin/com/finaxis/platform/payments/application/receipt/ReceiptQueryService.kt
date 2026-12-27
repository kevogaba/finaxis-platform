package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberRegisterLookup
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.ReceiptReversalStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** One receipt in full. What the payer typed is personal data: [toString] leaves it out. */
data class ReceiptDetails(
    val receipt: Receipt,
    val parts: List<ReceiptPart>,
    val payerReference: String?,
) {
    override fun toString(): String = "ReceiptDetails(receipt=$receipt)"
}

/** What is held for a member, in the tenant's functional currency. */
data class HeldForMember(
    val memberId: UUID,
    val currencyCode: String,
    val branches: List<HeldMoney>,
)

/**
 * The reads of receipts, of what is held for a member and of the requests to undo a receipt
 * (#573), in the branches where the caller holds `receipt.view`.
 */
@Service
@Transactional(readOnly = true)
class ReceiptQueryService(
    private val guard: PaymentPermissionGuard,
    private val receipts: ReceiptStore,
    private val reversals: ReceiptReversalStore,
    private val tenants: PaymentTenantLookup,
    private val register: MemberRegisterLookup,
) {
    /** A page of receipts, latest first. A branch the caller may not read is refused. */
    @GatedRead
    fun receipts(
        actor: PaymentActor,
        filter: ReceiptFilter,
        page: Int,
        size: Int,
    ): PaymentPage<Receipt> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        filter.branchId?.let { if (!visibility.covers(it)) throw unseen(visibility) }
        return receipts.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One receipt with its parts and what the payer typed. */
    @GatedRead
    fun receipt(
        actor: PaymentActor,
        receiptId: UUID,
    ): ReceiptDetails {
        val visibility = visibility(actor)
        val receipt =
            receipts
                .find(actor.organisationId, receiptId)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        return ReceiptDetails(
            receipt,
            receipts.partsOf(receipt),
            receipts.payerReferenceOf(receipt),
        )
    }

    /**
     * What is held for the member in the branches the caller may read. A member of whom the caller
     * may read nothing is answered as an unknown one is.
     */
    @GatedRead
    fun heldFor(
        actor: PaymentActor,
        memberId: UUID,
    ): HeldForMember {
        val visibility = visibility(actor)
        val held =
            receipts
                .heldFor(actor.organisationId, memberId)
                .filter { visibility.covers(it.branchId) }
        val member = register.find(actor.organisationId, memberId)
        if (member == null || (held.isEmpty() && !visibility.covers(member.homeBranchId))) {
            throw unseen(visibility)
        }
        return HeldForMember(
            memberId = memberId,
            currencyCode =
                checkNotNull(tenants.functionalCurrency(actor.organisationId)) {
                    "Unknown organisation."
                },
            branches = held,
        )
    }

    /** A page of requests to undo a receipt, latest first. */
    @GatedRead
    fun reversals(
        actor: PaymentActor,
        status: ReceiptReversalStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<ReceiptReversal> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        return reversals.list(actor.organisationId, status, visibility.restriction, page, size)
    }

    private fun visibility(actor: PaymentActor): PaymentBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.RECEIPT_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(PaymentPermissions.RECEIPT_VIEW)
        }
        return visibility
    }
}
