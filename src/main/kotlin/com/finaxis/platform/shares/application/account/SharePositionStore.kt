package com.finaxis.platform.shares.application.account

import com.finaxis.platform.member.RegisteredMember
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareMovementType
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A member's account of one share product, with what is paid on it. */
data class ShareAccount(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val shareProductId: UUID,
    val productCode: String,
    val productName: String,
    val shareClass: ShareClass,
    val currencyCode: String,
    val branchId: UUID,
    val accountNumber: String,
    val status: ShareAccountStatus,
    val openedOn: LocalDate,
    val closedOn: LocalDate?,
    val paidAmount: BigDecimal,
    val lastMovementOn: LocalDate?,
    val rowVersion: Long,
    /** Where the member wants its dividends; null for the by-laws' default. */
    val dividendPayoutRoute: DividendPayoutRoute? = null,
)

/** An account to open, empty, in the member's home branch (ADR 0064 S17). */
data class NewShareAccount(
    val organisationId: UUID,
    val memberId: UUID,
    val shareProductId: UUID,
    val registered: RegisteredMember,
    val productCode: String,
    val openedOn: LocalDate,
    val openedBy: UUID,
) {
    val branchId: UUID = registered.homeBranchId

    /** The member's number and the product's code (S22). */
    val accountNumber: String = "${registered.memberNumber}-$productCode"
}

/** One movement of an account; [amount] is signed. The string form holds no reason. */
data class ShareMovement(
    val id: UUID,
    val organisationId: UUID,
    val shareAccountId: UUID,
    val type: ShareMovementType,
    val amount: BigDecimal,
    val valueDate: LocalDate,
    val sourceReference: String,
    val journalEntryId: UUID,
    val reversesMovementId: UUID?,
    val reversedByMovementId: UUID?,
    val reason: String?,
    val createdAt: Instant,
    val createdBy: UUID?,
) {
    override fun toString(): String = "ShareMovement(id=$id, type=$type)"
}

/** A movement to apply to a locked account. */
data class NewShareMovement(
    val type: ShareMovementType,
    val amount: BigDecimal,
    val valueDate: LocalDate,
    val sourceReference: String,
    val journalEntryId: UUID,
    val actorId: UUID,
    val reversesMovementId: UUID? = null,
    val reason: String? = null,
) {
    override fun toString(): String = "NewShareMovement(type=$type)"
}

/**
 * The write port of the share sub-ledger (`V102`): accounts, movements, balances and the tenant's
 * total. **Only [ShareMovementService] may use it** (`ShareLedgerRuleTests`), so no balance moves
 * without a movement and a journal. Every method is scoped to one tenant and joins the caller's
 * transaction.
 */
interface SharePositionStore {
    /**
     * Locks the tenant's paid-up total in [currencyCode] and returns it, creating it at zero. It is
     * the first share lock of every movement (ADR 0064 S12), so the ownership cap is judged on a
     * total no other movement can change.
     */
    fun lockTotal(
        organisationId: UUID,
        currencyCode: String,
        actorId: UUID,
    ): BigDecimal

    /** The accounts [memberIds] have of the product, locked in ascending id. */
    fun lockAccountsOf(
        organisationId: UUID,
        shareProductId: UUID,
        memberIds: Set<UUID>,
    ): List<ShareAccount>

    /** The account [accountId], locked, or null. */
    fun lockAccount(
        organisationId: UUID,
        accountId: UUID,
    ): ShareAccount?

    /** Opens an empty account, which the caller then holds. */
    fun open(account: NewShareAccount): ShareAccount

    /** What the member has paid on every account in [currencyCode]; stable under the total. */
    fun heldBy(
        organisationId: UUID,
        memberId: UUID,
        currencyCode: String,
    ): BigDecimal

    /**
     * The least the locked [account] held at any time from the end of [since] until now, which is
     * what it has held throughout. An opening counts from the day the member first paid, if known.
     */
    fun heldThroughout(
        account: ShareAccount,
        since: LocalDate,
    ): BigDecimal

    /** The movement [sourceReference] made on the account, or null. */
    fun movementBySource(
        account: ShareAccount,
        sourceReference: String,
    ): ShareMovement?

    /** Records [movement] on the locked [account] and moves its balance and the total with it. */
    fun apply(
        account: ShareAccount,
        movement: NewShareMovement,
    ): ShareMovement
}
