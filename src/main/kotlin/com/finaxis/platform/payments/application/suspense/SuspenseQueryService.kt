package com.finaxis.platform.payments.application.suspense

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.SuspenseResolutionStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** One item and everything that was said of it, latest first. */
data class SuspenseDetails(
    val item: SuspenseItem,
    val resolutions: List<SuspenseResolution>,
)

/**
 * The reads of unidentified money and of what is said of it (#577), in the branches where the
 * caller holds `receipt.view`.
 */
@Service
@Transactional(readOnly = true)
class SuspenseQueryService(
    private val guard: PaymentPermissionGuard,
    private val items: SuspenseItemStore,
    private val resolutions: SuspenseResolutionStore,
) {
    /** A page of items, the oldest first. A branch the caller may not read is refused. */
    @GatedRead
    fun items(
        actor: PaymentActor,
        filter: SuspenseFilter,
        page: Int,
        size: Int,
    ): PaymentPage<SuspenseItem> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        filter.branchId?.let { if (!visibility.covers(it)) throw unseen(visibility) }
        return items.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One item with its resolutions. */
    @GatedRead
    fun item(
        actor: PaymentActor,
        itemId: UUID,
    ): SuspenseDetails {
        val visibility = visibility(actor)
        val item =
            items
                .find(actor.organisationId, itemId)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        return SuspenseDetails(item, resolutions.of(item))
    }

    /** A page of resolutions, latest first. */
    @GatedRead
    fun resolutions(
        actor: PaymentActor,
        status: SuspenseResolutionStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<SuspenseResolution> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        return resolutions.list(actor.organisationId, status, visibility.restriction, page, size)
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
