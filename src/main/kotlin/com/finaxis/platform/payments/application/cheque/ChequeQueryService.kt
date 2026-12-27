package com.finaxis.platform.payments.application.cheque

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.ChequeDirection
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A cheque with what was typed about who drew it. [toString] leaves that out. */
data class ChequeDetails(
    val cheque: Cheque,
    val drawer: String?,
) {
    override fun toString(): String = "ChequeDetails(cheque=$cheque)"
}

/**
 * The reads of cheques (#580): those members paid with in the branches where the caller holds
 * `receipt.view`, and those the society drew where they hold `payout.view`.
 */
@Service
@Transactional(readOnly = true)
class ChequeQueryService(
    private val guard: PaymentPermissionGuard,
    private val cheques: ChequeStore,
) {
    /** A page of cheques of one direction, latest first. A branch out of reach is refused. */
    @GatedRead
    fun cheques(
        actor: PaymentActor,
        filter: ChequeFilter,
        page: Int,
        size: Int,
    ): PaymentPage<Cheque> {
        val permission = permissionOf(filter.direction)
        val visibility = visibility(actor, permission)
        requireSome(visibility, permission)
        requireValidPage(page, size)
        filter.branchId?.let { if (!visibility.covers(it)) throw unseen(visibility) }
        return cheques.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One cheque and who drew it. */
    @GatedRead
    fun cheque(
        actor: PaymentActor,
        chequeId: UUID,
    ): ChequeDetails {
        val received = visibility(actor, permissionOf(ChequeDirection.IN))
        val issued = visibility(actor, permissionOf(ChequeDirection.OUT))
        if (issued.restriction?.isEmpty() == true) {
            requireSome(received, permissionOf(ChequeDirection.IN))
        }
        val cheque =
            cheques.find(actor.organisationId, chequeId)?.takeIf {
                val visibility = if (it.direction == ChequeDirection.IN) received else issued
                visibility.covers(it.subject.branchId)
            }
        // A caller who may read all of one direction only is not told that the other has it.
        val narrower = if (received.restriction == null) issued else received
        return cheque?.let { ChequeDetails(it, cheques.drawerOf(it)) } ?: throw unseen(narrower)
    }

    private fun permissionOf(direction: ChequeDirection): String =
        when (direction) {
            ChequeDirection.IN -> PaymentPermissions.RECEIPT_VIEW
            ChequeDirection.OUT -> PaymentPermissions.PAYOUT_VIEW
        }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ): PaymentBranchVisibility =
        guard.branchVisibility(actor.actorId, actor.organisationId, permission)

    private fun requireSome(
        visibility: PaymentBranchVisibility,
        permission: String,
    ) {
        if (visibility.restriction?.isEmpty() == true) throw MissingPermissionException(permission)
    }
}
