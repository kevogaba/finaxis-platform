package com.finaxis.platform.payments.application.teller

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.till.TillSessionStore
import com.finaxis.platform.payments.application.till.TillStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TellerApprovalStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The reads of what tellers asked above their limits (#578), at the tills of the branches where the
 * caller holds `till.view`.
 */
@Service
@Transactional(readOnly = true)
class TellerApprovalQueryService(
    private val guard: PaymentPermissionGuard,
    private val approvals: TellerApprovalStore,
    private val sessions: TillSessionStore,
    private val tills: TillStore,
) {
    /** A page of approvals, latest first. */
    @GatedRead
    fun approvals(
        actor: PaymentActor,
        status: TellerApprovalStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<TellerApproval> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        return approvals.list(actor.organisationId, status, visibility.restriction, page, size)
    }

    /** One approval. */
    @GatedRead
    fun approval(
        actor: PaymentActor,
        approvalId: UUID,
    ): TellerApproval {
        val visibility = visibility(actor)
        return approvals
            .find(actor.organisationId, approvalId)
            ?.takeIf { visibility.covers(branchOf(it)) }
            ?: throw unseen(visibility)
    }

    private fun branchOf(approval: TellerApproval): UUID {
        val session = sessions.find(approval.organisationId, approval.tillSessionId)
        val till = tills.find(approval.organisationId, checkNotNull(session).tillId)
        return checkNotNull(till).branchId
    }

    private fun visibility(actor: PaymentActor): PaymentBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.TILL_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(PaymentPermissions.TILL_VIEW)
        }
        return visibility
    }
}
