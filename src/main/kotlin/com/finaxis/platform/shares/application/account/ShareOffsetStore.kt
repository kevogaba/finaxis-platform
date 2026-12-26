package com.finaxis.platform.shares.application.account

import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.ShareOffsetKind
import com.finaxis.platform.shares.domain.ShareRequestStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The debt an offset pays and the decision and notice behind it (ADR 0064 S5). */
data class ShareOffsetGrounds(
    val kind: ShareOffsetKind,
    val loanReference: String,
    val noticeGivenOn: LocalDate,
    val approvingOfficers: Set<UUID>,
    val reason: String,
) {
    override fun toString(): String = "ShareOffsetGrounds(kind=$kind)"
}

/** A request to set shares off, with their account. The string form holds no typed text. */
data class ShareOffset(
    val id: UUID,
    val organisationId: UUID,
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    /** The account's branch, which decides who sees the offset. */
    val branchId: UUID,
    val grounds: ShareOffsetGrounds,
    val amount: BigDecimal,
    val currencyCode: String,
    val status: ShareRequestStatus,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ShareOffset(id=$id, status=$status)"
}

/** A request to record. */
data class NewShareOffset(
    val account: ShareAccount,
    val grounds: ShareOffsetGrounds,
    val amount: BigDecimal,
    val requestedBy: UUID,
) {
    override fun toString(): String = "NewShareOffset(account=${account.id})"
}

/** Persistence port of `share_offset` (`V105`); every method is scoped to one tenant. */
interface ShareOffsetStore {
    /** Inserts a PENDING request. */
    fun insert(offset: NewShareOffset): ShareOffset

    /** The offset [id], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): ShareOffset?

    /** The offset [id], locked `FOR UPDATE`, or null. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): ShareOffset?

    /**
     * Decides a PENDING offset; false when it is no longer pending. A rejection has a [reason],
     * and nothing else does.
     */
    fun decide(
        offset: ShareOffset,
        to: ShareRequestStatus,
        actorId: UUID,
        reason: String? = null,
    ): Boolean

    /** A page of offsets of the visible branches' accounts (null for all), newest first. */
    fun page(
        organisationId: UUID,
        status: ShareRequestStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): SharePage<ShareOffset>
}
