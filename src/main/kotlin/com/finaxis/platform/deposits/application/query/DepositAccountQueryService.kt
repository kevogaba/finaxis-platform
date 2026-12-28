package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.account.ContributionPlan
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountFilter
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.account.DepositAccountRequest
import com.finaxis.platform.deposits.application.account.DepositAccountRequestStore
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.DepositHold
import com.finaxis.platform.deposits.application.account.DepositHoldStore
import com.finaxis.platform.deposits.application.account.DepositMovement
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositBeneficiary
import com.finaxis.platform.deposits.domain.DepositRequestStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** One account, with the child it is for if any. The string form holds neither. */
data class DepositAccountView(
    val account: DepositAccount,
    val beneficiary: DepositBeneficiary?,
) {
    override fun toString(): String = "DepositAccountView(id=${account.id})"
}

/** A page of what belongs to an account, with the account. */
data class DepositAccountPage<T>(
    val account: DepositAccount,
    val page: DepositPage<T>,
)

/**
 * The gated reads of deposit accounts (ADR 0030 point 5, target-aware): the family's `view` code
 * tenant-wide or at the account's branch. These checks are the only gate of the GET routes. A
 * branch-scoped caller gets the same 403 for an unknown id, an account of another branch and one
 * of the other family.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class DepositAccountQueryService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val accounts: DepositAccountStore,
    private val requests: DepositAccountRequestStore,
    private val holds: DepositHoldStore,
) {
    /** One account. */
    @GatedRead
    fun get(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
    ): DepositAccountView {
        val visibility = requireView(actor, policy)
        val account = seen(actor, policy, accountId, visibility)
        return DepositAccountView(
            account,
            accounts.beneficiary(account.organisationId, account.id),
        )
    }

    /** A page of accounts by number; a branch filter outside the caller's branches is refused. */
    @GatedRead
    fun list(
        actor: DepositActor,
        policy: FamilyPolicy,
        filter: DepositAccountFilter,
        page: Int,
        size: Int,
    ): DepositPage<DepositAccount> {
        val visibility = requireView(actor, policy)
        requireValidPage(page, size)
        if (filter.branchId?.let(visibility::covers) == false) {
            throw MissingPermissionException(policy.accountView)
        }
        return reader.accounts(scope(actor, policy), filter, visibility.restriction, page, size)
    }

    /** A page of one account's movements, newest first. */
    @GatedRead
    fun movements(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositAccountPage<DepositMovement> {
        val visibility = requireView(actor, policy)
        requireValidPage(page, size)
        val account = seen(actor, policy, accountId, visibility)
        return DepositAccountPage(
            account,
            reader.movements(scope(actor, policy), account.id, page, size),
        )
    }

    /** A page of what the member agreed to pay each month, the latest start first. */
    @GatedRead
    fun plans(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositAccountPage<ContributionPlan> {
        val visibility = requireView(actor, policy)
        requireValidPage(page, size)
        val account = seen(actor, policy, accountId, visibility)
        return DepositAccountPage(
            account,
            reader.plans(scope(actor, policy), account.id, page, size),
        )
    }

    /** A page of what holds money in one account, those in force first. */
    @GatedRead
    fun holds(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositAccountPage<DepositHold> {
        val visibility = requireView(actor, policy)
        requireValidPage(page, size)
        val account = seen(actor, policy, accountId, visibility)
        return DepositAccountPage(account, holds.page(account, page, size))
    }

    /** One request about an account. */
    @GatedRead
    fun request(
        actor: DepositActor,
        policy: FamilyPolicy,
        requestId: UUID,
    ): DepositAccountRequest {
        val visibility = requireView(actor, policy)
        return requests
            .find(scope(actor, policy), requestId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A page of requests about accounts, newest first. */
    @GatedRead
    fun requests(
        actor: DepositActor,
        policy: FamilyPolicy,
        status: DepositRequestStatus?,
        page: Int,
        size: Int,
    ): DepositPage<DepositAccountRequest> {
        val visibility = requireView(actor, policy)
        requireValidPage(page, size)
        return requests.page(scope(actor, policy), status, visibility.restriction, page, size)
    }

    private fun seen(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        visibility: DepositBranchVisibility,
    ): DepositAccount =
        reader.account(scope(actor, policy), accountId, visibility.restriction)
            ?: throw unseen(visibility)

    private fun scope(
        actor: DepositActor,
        policy: FamilyPolicy,
    ) = FamilyScope(actor.organisationId, policy.family)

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
