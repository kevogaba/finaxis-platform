package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.shares.application.product.SharePage
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What an account held before the society used Finaxis, as an opening batch states it. */
data class ShareOpeningLine(
    val shareAccountId: UUID,
    val amount: BigDecimal,
    /** When the member first paid, if known; without it the opening date counts (S15). */
    val firstPaidOn: LocalDate?,
)

/** A line of an opening batch, with the account it opens. */
data class StatedShareOpening(
    val account: ShareAccount,
    val amount: BigDecimal,
    val firstPaidOn: LocalDate?,
) {
    override fun toString(): String = "StatedShareOpening(account=${account.id})"
}

/** What the lines of a batch open in one branch and currency, over [accounts] accounts. */
data class ShareOpeningTotal(
    val branchId: UUID,
    val currencyCode: String,
    val amount: BigDecimal,
    val accounts: Long,
)

/** An account of a member, and what an opening batch states for it: nothing unless listed. */
data class OpenableAccount(
    val memberId: UUID,
    val shareProductId: UUID,
    val branchId: UUID,
    val amount: BigDecimal,
)

/**
 * The opening detail of the share sub-ledger (`V104`) and the movements an opening batch makes, all
 * of them in a few statements however many members there are. Only [ShareOpeningDetail] moves
 * balances through it (`ShareLedgerRuleTests`). Every method is scoped to one tenant and joins the
 * caller's transaction.
 */
interface ShareOpeningStore {
    /**
     * States [lines] for the draft [batchId]: each replaces the account's line, and one of zero
     * takes it away. The lines of other accounts stay.
     */
    fun putLines(
        organisationId: UUID,
        batchId: UUID,
        lines: List<ShareOpeningLine>,
        actorId: UUID,
    )

    /** A page of the lines of [batchId], by account number. */
    fun page(
        organisationId: UUID,
        batchId: UUID,
        page: Int,
        size: Int,
    ): SharePage<StatedShareOpening>

    /** Every account of [memberIds], with what [batchId] states for it. */
    fun accountsOf(
        organisationId: UUID,
        batchId: UUID,
        memberIds: Set<UUID>,
    ): List<OpenableAccount>

    /** What the lines of [batchId] total, one for each branch and currency. */
    fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<ShareOpeningTotal>

    /** Whether [batchId] states a first payment after [openingDate]. */
    fun paidAfter(
        organisationId: UUID,
        batchId: UUID,
        openingDate: LocalDate,
    ): Boolean

    /**
     * Makes one `OPENING` movement of each line on an open account, naming the journal of the
     * account's branch, and moves the balances and the tenant's totals with them. The caller holds
     * the totals ([SharePositionStore.lockTotal]). Returns how many movements it made.
     */
    fun open(posting: OpeningDetailPosting): Int

    /** Whether every account still holds what the batch opened, which a reversal takes back. */
    fun stillHeld(
        organisationId: UUID,
        batchId: UUID,
    ): Boolean

    /** Reverses every movement [open] made for the batch, and returns how many. */
    fun reverse(posting: OpeningDetailPosting): Int
}
