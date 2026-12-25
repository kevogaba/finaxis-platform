package com.finaxis.platform.shares.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.shares.ShareBranchVisibility
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareAccountFilter
import com.finaxis.platform.shares.application.account.ShareAccountReader
import com.finaxis.platform.shares.application.account.ShareMovement
import com.finaxis.platform.shares.application.account.ShareOffset
import com.finaxis.platform.shares.application.account.ShareOffsetStore
import com.finaxis.platform.shares.application.account.ShareReversal
import com.finaxis.platform.shares.application.account.ShareReversalStore
import com.finaxis.platform.shares.application.account.ShareTransfer
import com.finaxis.platform.shares.application.account.ShareTransferStore
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.application.product.ShareProductVersionStore
import com.finaxis.platform.shares.application.unseen
import com.finaxis.platform.shares.domain.ShareAmounts
import com.finaxis.platform.shares.domain.SharePermissions
import com.finaxis.platform.shares.domain.ShareRequestStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** An account and the whole shares its balance buys, null while no terms are in force. */
data class ShareAccountView(
    val account: ShareAccount,
    val fullShares: Long?,
)

/** A page of an account's movements, with the account they belong to. */
data class ShareMovementPage(
    val account: ShareAccount,
    val movements: SharePage<ShareMovement>,
)

/** A page of requests to read, reversals, transfers or offsets. */
data class ShareRequestQuery(
    val status: ShareRequestStatus?,
    val page: Int,
    val size: Int,
)

/**
 * The gated reads of the share sub-ledger (ADR 0030 point 5, target-aware): `share_account.view`
 * tenant-wide or at the account's branch. These checks are the only gate of the GET routes. A
 * branch-scoped caller gets the same 403 for an unknown id and an account of another branch.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
@Suppress("LongParameterList") // One store for each kind of record it reads.
class ShareAccountQueryService(
    private val guard: SharePermissionGuard,
    private val reader: ShareAccountReader,
    private val reversals: ShareReversalStore,
    private val transfers: ShareTransferStore,
    private val offsets: ShareOffsetStore,
    private val versions: ShareProductVersionStore,
    private val tenants: ShareTenantLookup,
) {
    /** One account. */
    @GatedRead
    fun get(
        actor: ShareActor,
        accountId: UUID,
    ): ShareAccountView {
        val visibility = requireView(actor)
        return viewed(actor, listOf(seen(actor, accountId, visibility))).single()
    }

    /** A page of accounts by number; a branch filter outside the caller's branches is refused. */
    @GatedRead
    fun list(
        actor: ShareActor,
        filter: ShareAccountFilter,
        page: Int,
        size: Int,
    ): SharePage<ShareAccountView> {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        if (filter.branchId?.let(visibility::covers) == false) {
            throw MissingPermissionException(SharePermissions.ACCOUNT_VIEW)
        }
        val found =
            reader.accounts(actor.organisationId, filter, visibility.restriction, page, size)
        return SharePage(viewed(actor, found.items), found.totalItems)
    }

    /** A page of one account's movements, newest first. */
    @GatedRead
    fun movements(
        actor: ShareActor,
        accountId: UUID,
        page: Int,
        size: Int,
    ): ShareMovementPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val account = seen(actor, accountId, visibility)
        return ShareMovementPage(
            account,
            reader.movements(actor.organisationId, account.id, page, size),
        )
    }

    /** One reversal request. */
    @GatedRead
    fun reversal(
        actor: ShareActor,
        reversalId: UUID,
    ): ShareReversal {
        val visibility = requireView(actor)
        return reversals
            .find(actor.organisationId, reversalId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A page of reversal requests, newest first. */
    @GatedRead
    fun reversals(
        actor: ShareActor,
        query: ShareRequestQuery,
    ): SharePage<ShareReversal> {
        val visibility = requireView(actor)
        requireValidPage(query.page, query.size)
        return reader.reversals(
            actor.organisationId,
            query.status,
            visibility.restriction,
            query.page,
            query.size,
        )
    }

    /** One transfer, by the branch of the account the shares leave. */
    @GatedRead
    fun transfer(
        actor: ShareActor,
        transferId: UUID,
    ): ShareTransfer {
        val visibility = requireView(actor)
        return transfers
            .find(actor.organisationId, transferId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A page of transfers, newest first. */
    @GatedRead
    fun transfers(
        actor: ShareActor,
        query: ShareRequestQuery,
    ): SharePage<ShareTransfer> {
        val visibility = requireView(actor)
        requireValidPage(query.page, query.size)
        return transfers.page(
            actor.organisationId,
            query.status,
            visibility.restriction,
            query.page,
            query.size,
        )
    }

    /** One offset, by the branch of its account. */
    @GatedRead
    fun offset(
        actor: ShareActor,
        offsetId: UUID,
    ): ShareOffset {
        val visibility = requireView(actor)
        return offsets
            .find(actor.organisationId, offsetId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** A page of offsets, newest first. */
    @GatedRead
    fun offsets(
        actor: ShareActor,
        query: ShareRequestQuery,
    ): SharePage<ShareOffset> {
        val visibility = requireView(actor)
        requireValidPage(query.page, query.size)
        return offsets.page(
            actor.organisationId,
            query.status,
            visibility.restriction,
            query.page,
            query.size,
        )
    }

    private fun seen(
        actor: ShareActor,
        accountId: UUID,
        visibility: ShareBranchVisibility,
    ): ShareAccount =
        reader.account(actor.organisationId, accountId, visibility.restriction)
            ?: throw unseen(visibility)

    private fun viewed(
        actor: ShareActor,
        accounts: List<ShareAccount>,
    ): List<ShareAccountView> {
        val products = accounts.map { it.shareProductId }.toSet()
        val terms =
            tenants
                .currentBusinessDate(actor.organisationId)
                ?.let { versions.inForce(actor.organisationId, products, it) }
                .orEmpty()
        return accounts.map { account ->
            val parValue = terms[account.shareProductId]?.terms?.parValue
            ShareAccountView(
                account,
                parValue?.let { ShareAmounts.fullShares(account.paidAmount, it) },
            )
        }
    }

    private fun requireView(actor: ShareActor): ShareBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                SharePermissions.ACCOUNT_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(SharePermissions.ACCOUNT_VIEW)
        }
        return visibility
    }
}
