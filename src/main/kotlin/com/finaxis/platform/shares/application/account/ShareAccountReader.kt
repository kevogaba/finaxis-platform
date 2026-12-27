package com.finaxis.platform.shares.application.account

import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareRequestStatus
import java.util.UUID

/** Which share accounts to list; a null filter leaves it open. */
data class ShareAccountFilter(
    val memberId: UUID? = null,
    val shareProductId: UUID? = null,
    val branchId: UUID? = null,
    val status: ShareAccountStatus? = null,
)

/**
 * The reads of the share sub-ledger. Every method is scoped to one tenant and, where it takes
 * `visibleBranchIds`, to those branches (null for all).
 */
interface ShareAccountReader {
    /** The account [id], or null when it is unknown or outside the visible branches. */
    fun account(
        organisationId: UUID,
        id: UUID,
        visibleBranchIds: Set<UUID>?,
    ): ShareAccount?

    /** A page of accounts by account number. */
    fun accounts(
        organisationId: UUID,
        filter: ShareAccountFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): SharePage<ShareAccount>

    /** The movement [id], or null. */
    fun movement(
        organisationId: UUID,
        id: UUID,
    ): ShareMovement?

    /** The contribution that journal [journalEntryId] posted, or null. */
    fun contributionBy(
        organisationId: UUID,
        journalEntryId: UUID,
    ): ShareMovement?

    /** A page of the account's movements, newest first. */
    fun movements(
        organisationId: UUID,
        accountId: UUID,
        page: Int,
        size: Int,
    ): SharePage<ShareMovement>

    /** A page of reversal requests, newest first. */
    fun reversals(
        organisationId: UUID,
        status: ShareRequestStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): SharePage<ShareReversal>
}
