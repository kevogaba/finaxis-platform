package com.finaxis.platform.member

import java.util.UUID

/**
 * Who may sign for a joint, group or company member, as it stands now. [signatoryMemberIds] holds
 * only the signatories who can still sign; when fewer than [requiredSignatories] remain, the
 * mandate is not [satisfied] and a product refuses the instruction.
 */
data class MemberMandate(
    val memberId: UUID,
    val rule: MandateRule?,
    val signatoryMemberIds: Set<UUID>,
    val requiredSignatories: Int,
) {
    /** True when a rule is set and enough signatories remain for it. */
    val satisfied: Boolean
        get() = rule != null && signatoryMemberIds.size >= requiredSignatories
}

/**
 * The mandate of a member (ADR 0062 D10), for `MemberStanding` and products. It asks no
 * permission: a route that shows signatories uses the gated read instead.
 */
interface MemberMandates {
    /**
     * The mandate of [memberId] in [organisationId], or null when there is no such member or the
     * member is an individual, who signs alone.
     */
    fun of(
        organisationId: UUID,
        memberId: UUID,
    ): MemberMandate?

    /** The members of [organisationId] that one of [signatoryMemberIds] can sign for now. */
    fun signedForBy(
        organisationId: UUID,
        signatoryMemberIds: Set<UUID>,
    ): Set<UUID>
}
