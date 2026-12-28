package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.deposits.DepositOffsetDivision
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.OffsetPart
import com.finaxis.platform.deposits.domain.OffsetStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Who ended the wait of an offset, when, and why if they refused it. */
data class OffsetDecision(
    val by: UUID,
    val at: Instant,
    val reason: String?,
    /** Whether the person who asked approved it too (ADR 0066). */
    val selfApproved: Boolean,
) {
    override fun toString(): String = "OffsetDecision(by=$by)"
}

/** A request to pay a loan from an account (`V136`). The string form holds no typed text. */
data class DepositOffset(
    val id: UUID,
    val organisationId: UUID,
    val depositAccountId: UUID,
    val accountNumber: String,
    val family: DepositFamily,
    val memberId: UUID,
    /** The account's branch, which decides who sees the offset. */
    val branchId: UUID,
    val obligationReference: String,
    val amount: BigDecimal,
    val currencyCode: String,
    /** What it paid of the loan; empty until it is approved. */
    val parts: Map<OffsetPart, BigDecimal>,
    val noticeGivenOn: LocalDate,
    val status: OffsetStatus,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decision: OffsetDecision?,
    val rowVersion: Long,
) {
    override fun toString(): String = "DepositOffset(id=$id, status=$status)"
}

/** What an approved offset pays of each part of the loan. */
internal fun DepositOffsetDivision.parts(): Map<OffsetPart, BigDecimal> =
    mapOf(
        OffsetPart.PRINCIPAL to principal,
        OffsetPart.INTEREST to interest,
        OffsetPart.FEES to fees,
    )

/** A request to record. */
data class NewDepositOffset(
    val account: DepositAccount,
    val obligationReference: String,
    val amount: BigDecimal,
    val noticeGivenOn: LocalDate,
    val reason: String,
    val requestedBy: UUID,
) {
    override fun toString(): String = "NewDepositOffset(account=${account.id})"
}

/** Persistence port of `deposit_offset` (`V136`); every method is scoped to one tenant. */
interface DepositOffsetStore {
    /** Records a pending request, or answers null when one for the same loan waits already. */
    fun insert(offset: NewDepositOffset): DepositOffset?

    /** The offset [id], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): DepositOffset?

    /** The offset [id], locked `FOR UPDATE`, or null. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): DepositOffset?

    /** Records that [actorId] approved the locked pending [offset], which pays [parts]. */
    fun approve(
        offset: DepositOffset,
        parts: Map<OffsetPart, BigDecimal>,
        actorId: UUID,
    ): DepositOffset

    /** Ends the locked pending [offset] without paying; a rejection has a [reason]. */
    fun close(
        offset: DepositOffset,
        to: OffsetStatus,
        actorId: UUID,
        reason: String?,
    ): DepositOffset

    /** A page of offsets in [status] when given, of the visible branches, newest first. */
    fun page(
        scope: FamilyScope,
        status: OffsetStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<DepositOffset>
}
