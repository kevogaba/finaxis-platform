package com.finaxis.platform.member.application

import com.finaxis.platform.member.MemberMandate
import com.finaxis.platform.member.MemberMandates
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.countsTowardsMandate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [MemberMandates] over the register; who has left is read from their member status. */
@Component
class MemberMandateReader(
    private val members: MemberStore,
    private val signatories: MemberSignatoryStore,
) : MemberMandates {
    @Transactional(readOnly = true)
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): MemberMandate? {
        val member = members.findSummary(organisationId, memberId, null) ?: return null
        return mandateOf(member) { signatories.current(organisationId, member.id) }
    }

    @Transactional(readOnly = true)
    override fun signedForBy(
        organisationId: UUID,
        signatoryMemberIds: Set<UUID>,
    ): Set<UUID> = signatories.signedForBy(organisationId, signatoryMemberIds)
}

/** The mandate of [member], or null for an individual, who signs alone. */
internal fun mandateOf(
    member: MemberSummary,
    signatories: () -> List<MemberSignatory>,
): MemberMandate? {
    if (member.memberType == MemberType.INDIVIDUAL) return null
    val rule = member.mandateRule
    return MemberMandate(
        memberId = member.id,
        rule = rule,
        signatoryMemberIds =
            signatories()
                .filter { it.status.countsTowardsMandate }
                .map { it.signatoryMemberId }
                .toSet(),
        requiredSignatories = rule?.requiredSignatories(member.memberType) ?: 0,
    )
}
