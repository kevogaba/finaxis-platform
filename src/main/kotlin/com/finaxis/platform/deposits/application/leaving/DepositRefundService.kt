package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.RefundStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Pays a refund that never arrived again (#600, ADR 0068 N11). Locks: the member, the refund. */
@Service
class DepositRefundService(
    private val guard: DepositPermissionGuard,
    private val members: DepositMembers,
    private val accounts: DepositAccountStore,
    private val refunds: DepositRefundStore,
    private val sending: DepositRefunds,
) {
    /** Sends the owed refund [refundId] again, for the same amount and to the same person. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun payAgain(
        actor: DepositActor,
        policy: FamilyPolicy,
        refundId: UUID,
    ): DepositRefund {
        val organisationId = actor.organisationId
        val visibility =
            guard.mutationBranchVisibility(actor.actorId, organisationId, policy.accountApprove)
        val seen =
            refunds
                .find(organisationId, refundId)
                ?.takeIf { it.family == policy.family && visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        val member =
            checkNotNull(members.lockAdmitted(organisationId, seen.memberId)) {
                "Only an admitted member had an account."
            }
        val refund = checkNotNull(refunds.lock(organisationId, refundId))
        if (refund.status != RefundStatus.OWED) {
            conflict(LeavingErrors.REFUND_NOT_OWED, "The refund is on its way or was paid.")
        }
        val account =
            checkNotNull(
                accounts.lock(FamilyScope(organisationId, policy.family), refund.depositAccountId),
            )
        return sending.sendAgain(account, refund, member.businessDate, actor.actorId)
    }
}
