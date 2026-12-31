package com.finaxis.platform.deposits

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A lender's wish to pay a member's loan with money of their account (ADR 0068 N11). */
data class DepositOffsetRequest(
    val organisationId: UUID,
    /** Who asks; they need the offset code of the account's family, at its branch. */
    val actorId: UUID,
    val depositAccountId: UUID,
    /** The lender's opaque id of the loan, 1 to 200 characters; never a person's name. */
    val obligationReference: String,
    /** Positive, in the account's currency, which is the tenant's own. */
    val amount: BigDecimal,
    /** When the member was told. */
    val noticeGivenOn: LocalDate,
    val reason: String?,
    /** What this account's pledge for the loan is known by, when that is not the loan's own id. */
    val pledgeReference: String? = null,
) {
    override fun toString(): String = "DepositOffsetRequest(redacted)"
}

/** What an approved offset pays of the loan, as the lender divides it. The parts sum to it. */
data class DepositOffsetDivision(
    val principal: BigDecimal,
    val interest: BigDecimal,
    val fees: BigDecimal,
    /** The branch that keeps the loan, where its receivable is credited. */
    val loanBranchId: UUID,
    /**
     * As in [DepositOffsetRequest]. With it the lender keeps the pledges of the loan itself, so the
     * offset frees no more of this one than it needs; without it, as much as it pays.
     */
    val pledgeReference: String? = null,
) {
    override fun toString(): String = "DepositOffsetDivision(redacted)"
}

/** An offset that waits for its approval, for the module that divides it. */
data class PendingDepositOffset(
    val depositOffsetId: UUID,
    val depositAccountId: UUID,
    val memberId: UUID,
    val obligationReference: String,
    val amount: BigDecimal,
) {
    override fun toString(): String = "PendingDepositOffset(depositOffsetId=$depositOffsetId)"
}

/**
 * An approved offset; one receipt for each part of the loan it paid: principal, then interest, then
 * fees, without the parts that are zero.
 */
data class DepositOffsetResult(
    val depositOffsetId: UUID,
    val amount: BigDecimal,
    val receipts: List<PostingReceipt>,
) {
    override fun toString(): String = "DepositOffsetResult(depositOffsetId=$depositOffsetId)"
}

/**
 * Pays a member's loan from their deposits or savings for the module that lends (#600, ADR 0068
 * N11). That module decides which account pays; this one checks and posts. Both calls join the
 * caller's posting transaction (`PostingTransactions`), because the loan's own balance moves with
 * the approval. The caller holds no lock of its own yet: the member is locked first (N15).
 *
 * The two officers who decided (SASRA circular 2.d) are who asked and who approved. A request is
 * rejected or withdrawn at its own routes, where nothing of the loan moves.
 */
interface DepositOffsets {
    /** Records [request] for a second person to decide, and returns its id. No money moves. */
    fun request(request: DepositOffsetRequest): UUID

    /**
     * The offset [depositOffsetId] while it waits, or null. It checks no permission, which
     * [approve] does.
     */
    fun pending(
        organisationId: UUID,
        depositOffsetId: UUID,
    ): PendingDepositOffset?

    /**
     * Approves the pending offset [depositOffsetId], which takes the money and pays the loan as
     * [division] says. What was pledged for that loan on the account is freed by as much. It
     * refuses until the notice the regulatory pack asks for has run out.
     */
    fun approve(
        organisationId: UUID,
        actorId: UUID,
        depositOffsetId: UUID,
        division: DepositOffsetDivision,
    ): DepositOffsetResult
}
