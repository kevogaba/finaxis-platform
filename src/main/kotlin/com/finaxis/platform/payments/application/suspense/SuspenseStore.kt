package com.finaxis.platform.payments.application.suspense

import com.finaxis.platform.payments.PaymentDeadline
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.domain.RequestedPart
import com.finaxis.platform.payments.domain.SuspenseResolutionKind
import com.finaxis.platform.payments.domain.SuspenseResolutionStatus
import com.finaxis.platform.payments.domain.SuspenseStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Money of a receipt whose owner is not known (`V119`). [toString] shows no amount. */
data class SuspenseItem(
    val id: UUID,
    val organisationId: UUID,
    val receiptId: UUID,
    val branchId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    val status: SuspenseStatus,
    val openedOn: LocalDate,
    val resolveBy: LocalDate?,
    val escalateOn: LocalDate?,
    val escalatedOn: LocalDate?,
    val closedOn: LocalDate?,
    val openingJournalId: UUID,
    val releaseJournalId: UUID?,
    val rowVersion: Long,
) {
    override fun toString(): String = "SuspenseItem(id=$id, status=$status)"
}

/** What somebody says the money of an item is. Reasons are personal data: [toString] is short. */
data class SuspenseClaim(
    val kind: SuspenseResolutionKind,
    /** Whose money it is; exactly for `IDENTIFY`. */
    val memberId: UUID?,
    /** Which employer paid it; exactly for `EMPLOYER`. */
    val employerId: UUID?,
    /** What it pays, the rest being held for them, or null to follow the by-laws. */
    val split: List<RequestedPart>?,
    /** How the bank or provider sent it back; exactly for `REFUND`. */
    val refundReference: String?,
    val reason: String,
) {
    override fun toString(): String = "SuspenseClaim(kind=$kind)"
}

/** A claim and its decision. */
data class SuspenseResolution(
    val id: UUID,
    val organisationId: UUID,
    val itemId: UUID,
    val claim: SuspenseClaim,
    val status: SuspenseResolutionStatus,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "SuspenseResolution(id=$id, status=$status)"
}

/** Which items a list shows; a null shows all. */
data class SuspenseFilter(
    val status: SuspenseStatus? = null,
    val branchId: UUID? = null,
    /** Only those that were, or were not, brought to management. */
    val escalated: Boolean? = null,
    /** Only open items whose last day to be settled is before this one. */
    val overdueOn: LocalDate? = null,
)

/** Stores the items of a tenant. */
interface SuspenseItemStore {
    /** Opens an item for the money of [receipt], which [journalId] put in suspense. */
    fun open(
        receipt: Receipt,
        openedOn: LocalDate,
        deadline: PaymentDeadline,
        journalId: UUID,
        actorId: UUID,
    ): SuspenseItem

    /** One item, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): SuspenseItem?

    /** The items of [receipt], the first one first. */
    fun of(receipt: Receipt): List<SuspenseItem>

    /** A page of items in [visibleBranchIds] (null: all), the oldest first. */
    fun list(
        organisationId: UUID,
        filter: SuspenseFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<SuspenseItem>

    /** Closes the locked, open [item] as [to]; [journalId] took its money out of suspense. */
    fun close(
        item: SuspenseItem,
        to: SuspenseStatus,
        closedOn: LocalDate,
        journalId: UUID,
        actorId: UUID,
    ): SuspenseItem

    /** Marks every open item past its last day on [today] that is not marked, and counts them. */
    fun escalate(
        organisationId: UUID,
        today: LocalDate,
    ): Int
}

/** Stores the resolutions of a tenant's items. */
interface SuspenseResolutionStore {
    /**
     * Inserts a `PENDING` resolution.
     *
     * @throws org.springframework.dao.DuplicateKeyException when one already waits
     */
    fun insert(
        item: SuspenseItem,
        claim: SuspenseClaim,
        actorId: UUID,
    ): SuspenseResolution

    /** One resolution, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): SuspenseResolution?

    /** The resolutions of [item], latest first. */
    fun of(item: SuspenseItem): List<SuspenseResolution>

    /** A page of resolutions of items in [visibleBranchIds] (null: all), latest first. */
    fun list(
        organisationId: UUID,
        status: SuspenseResolutionStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<SuspenseResolution>

    /** Decides the locked, pending [resolution]; [reason] exactly for a rejection. */
    fun decide(
        resolution: SuspenseResolution,
        to: SuspenseResolutionStatus,
        reason: String?,
        actorId: UUID,
    ): SuspenseResolution

    /** Whether settling [item] waits for a decision. */
    fun isWaitingFor(item: SuspenseItem): Boolean

    /** Whether money that somebody says is the member's waits for a decision. */
    fun isWaitingFor(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean
}
