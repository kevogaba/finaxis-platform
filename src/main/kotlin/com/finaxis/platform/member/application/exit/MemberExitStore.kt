package com.finaxis.platform.member.application.exit

import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.MemberStatus
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A cancellation of an exit that took effect, waiting for a second person. */
data class PendingExitWithdrawal(
    val requestedBy: UUID,
    val requestedAt: Instant,
    /** Free text; never logged. */
    val reason: String?,
) {
    override fun toString(): String = "PendingExitWithdrawal(requestedBy=$requestedBy)"
}

/** How a waiting cancellation ended without withdrawing the exit. */
enum class DroppedCancellationOutcome {
    REJECTED,
    TAKEN_BACK,
}

/** A cancellation that did not go ahead. The string form holds no reason. */
data class DroppedExitCancellation(
    val outcome: DroppedCancellationOutcome,
    val asked: PendingExitWithdrawal,
    val decidedBy: UUID,
    val decidedAt: Instant,
    /** Set exactly for a rejection. Free text; never logged. */
    val rejectionReason: String?,
) {
    override fun toString(): String = "DroppedExitCancellation(outcome=$outcome)"
}

/** One exit of a member. The string form holds no free text. */
data class MemberExit(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val kind: MemberExitKind,
    val status: MemberExitStatus,
    val noticeGivenOn: LocalDate,
    val effectiveOn: LocalDate,
    val previousStatus: MemberStatus,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val rowVersion: Long,
    val deathRecordDocumentId: UUID? = null,
    val signedFormDocumentId: UUID? = null,
    /** The resolution that expelled the member. Free text; never logged. */
    val resolutionReference: String? = null,
    /** Set while a cancellation waits, and kept on a withdrawn exit. */
    val withdrawal: PendingExitWithdrawal? = null,
    val decidedBy: UUID? = null,
    val decidedAt: Instant? = null,
    /** Who stated [resolutionReference], who may not complete the exit. */
    val resolutionRecordedBy: UUID? = null,
    /** What each product said when the exit completed. */
    val clearance: List<ProductClearance> = emptyList(),
) {
    /** A cancellation that waits for a second person. */
    val withdrawalPending: Boolean
        get() = status == MemberExitStatus.REQUESTED && withdrawal != null

    override fun toString(): String = "MemberExit(id=$id, kind=$kind, status=$status)"
}

/** An exit to insert as `REQUESTED`. The string form holds no free text. */
data class NewMemberExit(
    val organisationId: UUID,
    val memberId: UUID,
    val kind: MemberExitKind,
    val noticeGivenOn: LocalDate,
    val effectiveOn: LocalDate,
    val previousStatus: MemberStatus,
    val resolutionReference: String?,
    val actorId: UUID,
) {
    override fun toString(): String = "NewMemberExit(memberId=$memberId, kind=$kind)"
}

/** One page of a member's exits and the total of all of them. */
data class MemberExitPage(
    val items: List<MemberExit>,
    val totalItems: Long,
)

/** An exit in the queue, with what names its member. */
data class QueuedMemberExit(
    val exit: MemberExit,
    val memberNumber: String?,
    val displayName: String,
    val memberStatus: MemberStatus,
) {
    override fun toString(): String = "QueuedMemberExit(exit=${exit.id})"
}

/** One page of the queue and the total of all matches. */
data class QueuedMemberExitPage(
    val items: List<QueuedMemberExit>,
    val totalItems: Long,
)

/**
 * Which exits to list: [visibleBranchIds] null means every home branch, [kind] null every kind,
 * [withdrawalPending] null whether or not a cancellation waits.
 */
data class MemberExitSearch(
    val organisationId: UUID,
    val visibleBranchIds: Set<UUID>?,
    val status: MemberExitStatus,
    val kind: MemberExitKind?,
    val withdrawalPending: Boolean?,
    val page: Int,
    val size: Int,
)

/** The persistence port of `member_exit`. Every statement is restricted to one tenant. */
interface MemberExitStore {
    /** Inserts a `REQUESTED` exit; null when the member already has one. */
    fun insert(exit: NewMemberExit): MemberExit?

    /** The member's exit that is neither completed nor withdrawn, or null. */
    fun openId(
        organisationId: UUID,
        memberId: UUID,
    ): UUID?

    /** The member's exit [exitId], or null. */
    fun find(
        organisationId: UUID,
        memberId: UUID,
        exitId: UUID,
    ): MemberExit?

    /** As [find], locking the row `FOR UPDATE`. */
    fun lock(
        organisationId: UUID,
        memberId: UUID,
        exitId: UUID,
    ): MemberExit?

    /** Writes the changeable columns of the locked [before] from [after]; bumps `row_version`. */
    fun write(
        before: MemberExit,
        after: MemberExit,
        actorId: UUID,
    ): MemberExit

    /** A page of the member's exits, newest first. */
    fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberExitPage

    /** A page of the exits matching [search] of members not erased, earliest effective first. */
    fun search(search: MemberExitSearch): QueuedMemberExitPage

    /** The documents any exit of the member holds as evidence. */
    fun evidenceDocumentIds(
        organisationId: UUID,
        memberId: UUID,
    ): Set<UUID>
}

/** The persistence port of `member_exit_dropped_cancellation`, restricted to one tenant. */
interface DroppedExitCancellationStore {
    /** Keeps [dropped], a cancellation of [exit] that did not go ahead. */
    fun keep(
        exit: MemberExit,
        dropped: DroppedExitCancellation,
    )

    /** The newest [limit] cancellations of each of [exitIds] that did not go ahead. */
    fun droppedCancellations(
        organisationId: UUID,
        exitIds: Collection<UUID>,
        limit: Int,
    ): Map<UUID, List<DroppedExitCancellation>>
}
