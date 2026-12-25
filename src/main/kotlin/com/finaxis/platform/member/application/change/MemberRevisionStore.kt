package com.finaxis.platform.member.application.change

import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.MemberRevisionStatus
import java.time.Instant
import java.util.UUID

/** One proposed change, without its values. The string form holds no reason. */
data class MemberRevision(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val sections: List<ChangeSection>,
    val status: MemberRevisionStatus,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val rowVersion: Long,
    val decidedBy: UUID? = null,
    val decidedAt: Instant? = null,
    /** Why it was rejected. Free text; never logged. */
    val decisionReason: String? = null,
) {
    override fun toString(): String = "MemberRevision(id=$id, status=$status)"
}

/** A change to insert as `PENDING`. Its [id] is taken first: the envelope is bound to it. */
data class NewMemberRevision(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val sections: List<ChangeSection>,
    /** The member's version at proposal, kept for information. */
    val baseRowVersion: Long,
    val proposedBy: UUID,
    val payload: MemberChangePayload,
)

/** How a pending change ends; [reason] is set for a rejection only. */
data class MemberRevisionDecision(
    val status: MemberRevisionStatus,
    val actorId: UUID,
    val reason: String? = null,
) {
    override fun toString(): String = "MemberRevisionDecision(status=$status)"
}

/** One page of changes and the total of all of them. */
data class MemberRevisionPage(
    val items: List<MemberRevision>,
    val totalItems: Long,
)

/** A change in the queue, with what names its member. */
data class QueuedMemberRevision(
    val revision: MemberRevision,
    val memberNumber: String?,
    val displayName: String,
) {
    override fun toString(): String = "QueuedMemberRevision(revision=${revision.id})"
}

/** One page of the queue and the total of all matches. */
data class QueuedRevisionPage(
    val items: List<QueuedMemberRevision>,
    val totalItems: Long,
)

/** Which changes to queue: [visibleBranchIds] null means every home branch; zero-based [page]. */
data class RevisionQueueSearch(
    val organisationId: UUID,
    val visibleBranchIds: Set<UUID>?,
    val status: MemberRevisionStatus,
    val page: Int,
    val size: Int,
)

/** The persistence port of `member_revision`. Every statement is restricted to one tenant. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface MemberRevisionStore {
    /** Inserts a `PENDING` change, sealing its payload. */
    fun insert(revision: NewMemberRevision): MemberRevision

    /** The member's change [changeId], or null. Nothing is decrypted. */
    fun find(
        organisationId: UUID,
        memberId: UUID,
        changeId: UUID,
    ): MemberRevision?

    /**
     * Refuses a payload longer than a record takes. Asked before a proposal is compared with what
     * is held, so the refusal says nothing about the comparison.
     */
    fun requireFits(payload: MemberChangePayload)

    /** As [find], locking the row `FOR UPDATE` until the transaction ends. */
    fun lock(
        organisationId: UUID,
        memberId: UUID,
        changeId: UUID,
    ): MemberRevision?

    /** The values of a change, or null once the member is erased. */
    fun payload(
        organisationId: UUID,
        changeId: UUID,
    ): MemberChangePayload?

    /** The member's pending change, or null. */
    fun pendingId(
        organisationId: UUID,
        memberId: UUID,
    ): UUID?

    /** Whether a change of the member was approved after [since], or ever when it is null. */
    fun approvedSince(
        organisationId: UUID,
        memberId: UUID,
        since: Instant?,
    ): Boolean

    /** A page of the member's changes, newest first. Nothing is decrypted. */
    fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberRevisionPage

    /**
     * A page of the tenant's changes in one status, oldest first, of members who are not erased.
     * Nothing is decrypted.
     */
    fun queue(search: RevisionQueueSearch): QueuedRevisionPage

    /** Ends the locked pending [revision] and bumps its `row_version`. */
    fun decide(
        revision: MemberRevision,
        decision: MemberRevisionDecision,
    ): MemberRevision

    /** Bumps the `row_version` of the locked [revision] for a file added or removed. */
    fun touch(
        revision: MemberRevision,
        actorId: UUID,
    ): MemberRevision

    /** Seals [payload] in place of the locked [revision]'s and bumps its `row_version`. */
    fun amend(
        revision: MemberRevision,
        payload: MemberChangePayload,
        actorId: UUID,
    ): MemberRevision

    /**
     * Empties the payload and any reason of every change of the member, and blanks their role in
     * every other change of the tenant that names them as a signatory, whatever its status. Every
     * row it may write is locked first, in id order.
     */
    fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    )
}
