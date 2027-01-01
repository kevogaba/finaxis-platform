package com.finaxis.platform.member.application

import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.MemberStatus
import java.util.UUID

/** A signatory as a caller states one. A role is free text about a person: never log it. */
data class MemberSignatoryInput(
    val signatoryMemberId: UUID,
    val role: String,
) {
    override fun toString(): String = "MemberSignatoryInput(signatory=$signatoryMemberId)"
}

/** A current signatory row with what the signatory's own member row says now. */
data class MemberSignatory(
    val id: UUID,
    val signatoryMemberId: UUID,
    val role: String,
    val status: MemberStatus,
    val memberNumber: String?,
    val displayName: String,
    val homeBranchId: UUID,
) {
    override fun toString(): String = "MemberSignatory(id=$id, status=$status)"
}

/** The number and name of a member named as a signatory. The string form holds neither. */
data class SignatoryName(
    val memberNumber: String?,
    val displayName: String,
) {
    override fun toString(): String = "SignatoryName([redacted])"
}

/** A member someone signs for, with the role they hold. The string form holds no name or role. */
data class SignedForMember(
    val memberId: UUID,
    val memberType: MemberType,
    val status: MemberStatus,
    val memberNumber: String?,
    val displayName: String,
    val mandateRule: MandateRule?,
    val role: String,
) {
    override fun toString(): String = "SignedForMember(member=$memberId, status=$status)"
}

/** One page of the members a person signs for and the total of all of them. */
data class SignedForPage(
    val items: List<SignedForMember>,
    val totalItems: Long,
)

/** Whom to list: [visibleBranchIds] null means every branch; [page] is zero-based. */
data class SignedForSearch(
    val organisationId: UUID,
    val signatoryMemberId: UUID,
    val visibleBranchIds: Set<UUID>?,
    val page: Int,
    val size: Int,
)

/** The persistence port of member signatories. Every read is restricted to one tenant. */
interface MemberSignatoryStore {
    /**
     * The number and name of those of [memberIds] whose home branch is in [visibleBranchIds]
     * (null means every branch), by id, read in one query.
     */
    fun names(
        organisationId: UUID,
        memberIds: Set<UUID>,
        visibleBranchIds: Set<UUID>?,
    ): Map<UUID, SignatoryName>

    /** The current signatories of [memberId], by signatory id. */
    fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberSignatory>

    /**
     * The members [SignedForSearch.signatoryMemberId] currently signs for, among those of the
     * visible branches, by name then id.
     */
    fun signedFor(search: SignedForSearch): SignedForPage

    /** The members that one of [signatoryMemberIds] counts as a signatory of now. */
    fun signedForBy(
        organisationId: UUID,
        signatoryMemberIds: Set<UUID>,
    ): Set<UUID>

    /**
     * As [current], holding each signatory's member row `FOR SHARE` until the transaction ends,
     * so that none can leave between a check and the act that relies on it.
     */
    fun lockCurrent(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberSignatory>

    /**
     * Which of [memberIds] are individual members of the tenant who have not been erased, holding
     * their rows `FOR SHARE` in id order until the transaction ends, so none can be erased while
     * it names them.
     */
    fun lockEligible(
        organisationId: UUID,
        memberIds: Collection<UUID>,
    ): Set<UUID>

    /** Adds a signatory and returns the row id. */
    fun insert(
        organisationId: UUID,
        memberId: UUID,
        signatory: MemberSignatoryInput,
        actorId: UUID,
    ): UUID

    /** Ends the rows [ids]. */
    fun end(
        organisationId: UUID,
        ids: List<UUID>,
        actorId: UUID,
    )
}
