package com.finaxis.platform.member

import java.time.LocalDate
import java.util.UUID

/** A member who was admitted and is not leaving: active, dormant or suspended. */
data class AdmittedMember(
    val memberId: UUID,
    val memberNumber: String,
    val homeBranchId: UUID,
    val admittedOn: LocalDate,
)

/**
 * Every admitted member who is not leaving, for a product that owes each of them a rule even
 * before they first use it (#560, ADR 0064 S15). It asks no permission; the product authorises its
 * own act.
 */
interface AdmittedMembers {
    /** Those of [memberIds] who are such members, by member id. */
    fun find(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): List<AdmittedMember>

    /**
     * [find], with each row held `FOR SHARE` in ascending id until the caller's transaction ends,
     * for an act on many members at once that needs no more of their standing than that. For one
     * member use [MemberStandings.lockForAct].
     */
    fun lock(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): List<AdmittedMember>

    /** Those of them who hold one of [memberNumbers], exactly as written, by member number. */
    fun findByNumber(
        organisationId: UUID,
        memberNumbers: Set<String>,
    ): Map<String, AdmittedMember>

    /**
     * Up to [limit] of them after [after], by member id, in the home branches [branchIds] or, when
     * null, in every branch.
     */
    fun page(
        organisationId: UUID,
        branchIds: Set<UUID>?,
        after: UUID?,
        limit: Int,
    ): List<AdmittedMember>
}
