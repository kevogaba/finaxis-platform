package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositRequestKind
import com.finaxis.platform.deposits.domain.DepositRequestStatus
import java.time.Instant
import java.util.UUID

/**
 * A request for an act on an account and its decision, with the account it concerns. The string
 * form holds no typed text.
 */
data class DepositAccountRequest(
    val id: UUID,
    val organisationId: UUID,
    val depositAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    val act: DepositAccountAct,
    /** The hold it names, or once approved the one it placed. */
    val holdId: UUID?,
    val status: DepositRequestStatus,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    /** What it asks. */
    val kind: DepositRequestKind get() = act.kind

    override fun toString(): String = "DepositAccountRequest(id=$id, kind=$kind, status=$status)"
}

/** Persistence port of `deposit_account_request` (`V127`), scoped to one tenant and family. */
interface DepositAccountRequestStore {
    /**
     * Inserts a PENDING request about the locked [account], or answers null when one already
     * awaits a decision.
     */
    fun insert(
        account: DepositAccount,
        act: DepositAccountAct,
        requestedBy: UUID,
        reason: String,
    ): DepositAccountRequest?

    /** The request [id] in [scope], locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        scope: FamilyScope,
        id: UUID,
        forUpdate: Boolean = false,
    ): DepositAccountRequest?

    /**
     * Moves a PENDING request to [to]; false when it is no longer pending. [holdId] is the hold
     * its approval placed or ended, if any.
     */
    fun decide(
        request: DepositAccountRequest,
        to: DepositRequestStatus,
        actorId: UUID,
        reason: String?,
        holdId: UUID?,
    ): Boolean

    /** A page of requests about accounts of [visibleBranchIds] (null for all), newest first. */
    fun page(
        scope: FamilyScope,
        status: DepositRequestStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<DepositAccountRequest>
}
