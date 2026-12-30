package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import java.util.UUID

/** Which accounts to list; a null filter leaves it open. */
data class DepositAccountFilter(
    val memberId: UUID? = null,
    val productId: UUID? = null,
    val branchId: UUID? = null,
    val status: DepositAccountStatus? = null,
)

/**
 * The reads of the deposit accounts, each within one tenant and family and, where it takes
 * `visibleBranchIds`, those branches (null for all).
 */
interface DepositAccountReader {
    /** The account [id], or null when it is unknown or outside the visible branches. */
    fun account(
        scope: FamilyScope,
        id: UUID,
        visibleBranchIds: Set<UUID>?,
    ): DepositAccount?

    /** A page of accounts by account number. */
    fun accounts(
        scope: FamilyScope,
        filter: DepositAccountFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<DepositAccount>

    /** A page of the account's movements, newest first. */
    fun movements(
        scope: FamilyScope,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<DepositMovement>

    /** A page of what the member agreed to pay each month, the latest start first. */
    fun plans(
        scope: FamilyScope,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<ContributionPlan>
}
