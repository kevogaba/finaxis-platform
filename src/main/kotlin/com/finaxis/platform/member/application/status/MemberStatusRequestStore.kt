package com.finaxis.platform.member.application.status

import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import java.time.Instant
import java.util.UUID

/** One status request. The string form holds no reason. */
data class MemberStatusRequest(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val kind: MemberStatusChangeKind,
    val status: MemberStatusRequestStatus,
    /** Why it was asked. Free text; never logged. */
    val reason: String,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val rowVersion: Long,
    val decidedBy: UUID? = null,
    val decidedAt: Instant? = null,
    /** Why it was rejected. Free text; never logged. */
    val decisionReason: String? = null,
) {
    override fun toString(): String = "MemberStatusRequest(id=$id, kind=$kind, status=$status)"
}

/** A request to insert as `PENDING`. The string form holds no reason. */
data class NewMemberStatusRequest(
    val organisationId: UUID,
    val memberId: UUID,
    val kind: MemberStatusChangeKind,
    val reason: String,
    val actorId: UUID,
) {
    override fun toString(): String = "NewMemberStatusRequest(memberId=$memberId, kind=$kind)"
}

/** One page of a member's requests and the total of all of them. */
data class MemberStatusRequestPage(
    val items: List<MemberStatusRequest>,
    val totalItems: Long,
)

/** A request in the queue, with what names its member. */
data class QueuedMemberStatusRequest(
    val request: MemberStatusRequest,
    val memberNumber: String?,
    val displayName: String,
    val memberStatus: MemberStatus,
) {
    override fun toString(): String = "QueuedMemberStatusRequest(request=${request.id})"
}

/** One page of the queue and the total of all matches. */
data class QueuedMemberStatusRequestPage(
    val items: List<QueuedMemberStatusRequest>,
    val totalItems: Long,
)

/**
 * Which requests to list: [visibleBranchIds] null means every home branch, [kind] null every kind.
 */
data class MemberStatusRequestSearch(
    val organisationId: UUID,
    val visibleBranchIds: Set<UUID>?,
    val status: MemberStatusRequestStatus,
    val kind: MemberStatusChangeKind?,
    val page: Int,
    val size: Int,
)

/** The persistence port of `member_status_request`. Every statement is restricted to one tenant. */
interface MemberStatusRequestStore {
    /** Inserts a `PENDING` request; null when the member already has one. */
    fun insert(request: NewMemberStatusRequest): MemberStatusRequest?

    /** Whether a change of the member's status waits for its second person. */
    fun hasPending(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean

    /** The member's status change waiting for its second person, or null. */
    fun pendingId(
        organisationId: UUID,
        memberId: UUID,
    ): UUID?

    /** The member's request [requestId], locked `FOR UPDATE`, or null. */
    fun lock(
        organisationId: UUID,
        memberId: UUID,
        requestId: UUID,
    ): MemberStatusRequest?

    /** Writes the decision of the locked [before] from [after] and bumps the `row_version`. */
    fun decide(
        before: MemberStatusRequest,
        after: MemberStatusRequest,
        actorId: UUID,
    ): MemberStatusRequest

    /** A page of the member's requests, newest first. */
    fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberStatusRequestPage

    /** A page of the requests matching [search] of members not erased, oldest first. */
    fun search(search: MemberStatusRequestSearch): QueuedMemberStatusRequestPage
}
