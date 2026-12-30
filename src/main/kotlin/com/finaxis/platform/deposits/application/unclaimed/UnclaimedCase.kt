package com.finaxis.platform.deposits.application.unclaimed

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.domain.UnclaimedAssetClass
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
import com.finaxis.platform.deposits.domain.UnclaimedDestination
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What the regulatory pack [packVersionId] said of unclaimed savings when a case was opened. */
data class UnclaimedRule(
    val packVersionId: UUID,
    val destination: UnclaimedDestination,
    val noticeDays: Int,
    val needsGeneralMeeting: Boolean,
)

/** When the member, or their next of kin, was told, and until when the money then waits. */
data class UnclaimedNotice(
    val memberToldOn: LocalDate?,
    val kinToldOn: LocalDate?,
    val endsOn: LocalDate,
)

/** What a second person approved, and what left the account. */
data class UnclaimedSettlement(
    val decidedBy: UUID,
    val selfApproved: Boolean,
    val amount: BigDecimal,
    val movementId: UUID,
    /** Null until it is stored. */
    val decidedAt: Instant? = null,
) {
    override fun toString(): String = "UnclaimedSettlement(movementId=$movementId)"
}

/** A savings account whose member has not been heard of for as long as the law allows (`V135`). */
data class UnclaimedCase(
    val id: UUID,
    val organisationId: UUID,
    val depositAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    val assetClass: UnclaimedAssetClass,
    /** The day the months of the law were over. */
    val presumedOn: LocalDate,
    val rule: UnclaimedRule,
    val status: UnclaimedCaseStatus,
    val notice: UnclaimedNotice?,
    val meetingDocumentId: UUID?,
    val proposedBy: UUID?,
    val proposedAt: Instant?,
    /** Why the last proposal was sent back: typed text. */
    val returnReason: String?,
    val settlement: UnclaimedSettlement?,
    val restoredMovementId: UUID?,
    /** The authority's own reference of the member's claim there: typed text. */
    val externalReference: String?,
    val rowVersion: Long,
) {
    override fun toString(): String = "UnclaimedCase(id=$id, status=$status)"
}

/** The persistence port of `unclaimed_asset_case` (`V135`), scoped to one tenant. */
interface UnclaimedCaseStore {
    /** Opens a case of the locked [account], which has none open. */
    fun open(
        account: DepositAccount,
        assetClass: UnclaimedAssetClass,
        presumedOn: LocalDate,
        rule: UnclaimedRule,
        actorId: UUID,
    ): UnclaimedCase

    /** The newest case of the locked [account], locked too, or null. */
    fun lockLast(account: DepositAccount): UnclaimedCase?

    /** The case [id], locked, or null. The caller holds its account. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): UnclaimedCase?

    /** Stores what an act made of the locked case [after]. */
    fun update(
        after: UnclaimedCase,
        actorId: UUID,
    ): UnclaimedCase

    /** The case [id], or null when it is unknown or outside the visible branches. */
    fun find(
        organisationId: UUID,
        id: UUID,
        visibleBranchIds: Set<UUID>?,
    ): UnclaimedCase?

    /** A page of cases in [status], or in any, newest first. */
    fun page(
        organisationId: UUID,
        status: UnclaimedCaseStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<UnclaimedCase>
}

/** An account of [productId], or any savings when null, that is due once [months] are over. */
data class UnusedScan(
    val organisationId: UUID,
    val today: LocalDate,
    val months: Long,
    val productId: UUID? = null,
)

/** A locked account whose member was silent until [since]. */
data class UnusedAccount(
    val account: DepositAccount,
    /** The day the months were over. */
    val since: LocalDate,
)

/** Finds the accounts nobody uses, scoped to one tenant; every answer is locked, by id. */
interface UnusedAccounts {
    /** The next [limit] accounts in use, after [after], whose months of silence are over. */
    fun nextUnused(
        scan: UnusedScan,
        after: UUID?,
        limit: Int,
    ): List<UnusedAccount>

    /**
     * The next [limit] accounts with money nobody claims, after [after], that have no case open
     * and nothing held. [renewing] asks for fixed deposits that go on renewing themselves, whose
     * silence began when the first term ended; otherwise no term runs.
     */
    fun nextUnclaimed(
        scan: UnusedScan,
        renewing: Boolean,
        after: UUID?,
        limit: Int,
    ): List<UnusedAccount>
}
