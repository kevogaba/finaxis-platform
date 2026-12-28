package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.account.SavingsWithdrawal
import com.finaxis.platform.deposits.application.account.WithdrawalFilter
import com.finaxis.platform.deposits.application.account.WithdrawalStore
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Reads withdrawals of savings and the notices of them, in the caller's branches (#595). */
@Service
@Transactional(readOnly = true)
class WithdrawalQueryService(
    private val guard: DepositPermissionGuard,
    private val withdrawals: WithdrawalStore,
) {
    /** One withdrawal. */
    @GatedRead
    fun get(
        actor: DepositActor,
        policy: FamilyPolicy,
        withdrawalId: UUID,
    ): SavingsWithdrawal {
        val visibility = requireView(actor, policy)
        return withdrawals
            .find(FamilyScope(actor.organisationId, policy.family), withdrawalId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A page of withdrawals, newest first. */
    @GatedRead
    fun list(
        actor: DepositActor,
        policy: FamilyPolicy,
        filter: WithdrawalFilter,
        page: Int,
        size: Int,
    ): DepositPage<SavingsWithdrawal> {
        val visibility = requireView(actor, policy)
        requireValidPage(page, size)
        return withdrawals.page(
            FamilyScope(actor.organisationId, policy.family),
            filter,
            visibility.restriction,
            page,
            size,
        )
    }

    private fun requireView(
        actor: DepositActor,
        policy: FamilyPolicy,
    ): DepositBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, policy.accountView)
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(policy.accountView)
        }
        return visibility
    }
}
