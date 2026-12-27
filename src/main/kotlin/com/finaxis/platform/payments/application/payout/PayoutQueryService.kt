package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The reads of payouts and their batches (#572). A payout is read in the branches where the caller
 * holds `payout.view`; a batch may hold payouts of every branch, so it is read tenant-wide.
 */
@Service
@Transactional(readOnly = true)
class PayoutQueryService(
    private val guard: PaymentPermissionGuard,
    private val payouts: PayoutStore,
    private val batches: PayoutBatchStore,
) {
    /** A page of payouts, latest first. A branch the caller may not read is refused. */
    @GatedRead
    fun payouts(
        actor: PaymentActor,
        filter: PayoutFilter,
        page: Int,
        size: Int,
    ): PaymentPage<Payout> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        filter.branchId?.let { if (!visibility.covers(it)) throw unseen(visibility) }
        return payouts.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One payout. */
    @GatedRead
    fun payout(
        actor: PaymentActor,
        payoutId: UUID,
    ): Payout {
        val visibility = visibility(actor)
        return payouts
            .find(actor.organisationId, payoutId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A page of batches, latest first. */
    @GatedRead
    fun batches(
        actor: PaymentActor,
        status: PayoutBatchStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<PayoutBatch> {
        requireTenant(actor)
        requireValidPage(page, size)
        return batches.list(actor.organisationId, status, page, size)
    }

    /** One batch. */
    @GatedRead
    fun batch(
        actor: PaymentActor,
        batchId: UUID,
    ): PayoutBatch {
        requireTenant(actor)
        return batches.find(actor.organisationId, batchId) ?: throw ResourceNotFoundException()
    }

    private fun requireTenant(actor: PaymentActor) =
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.PAYOUT_VIEW,
        )

    private fun visibility(actor: PaymentActor): PaymentBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.PAYOUT_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(PaymentPermissions.PAYOUT_VIEW)
        }
        return visibility
    }
}
