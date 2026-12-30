package com.finaxis.platform.deposits.application.contribution

import com.finaxis.platform.deposits.application.account.DepositDues
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.member.MemberStandingContributor
import com.finaxis.platform.member.StandingReason
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Tells a member's standing that they are behind with their monthly deposits (#598, ADR 0068 N4).
 * It only informs: what a member may then not do is for the module that would let them.
 */
@Component
class ContributionStanding(
    private val members: AdmittedMembers,
    private val dues: DepositDues,
) : MemberStandingContributor {
    override fun reasons(
        organisationId: UUID,
        memberId: UUID,
        today: LocalDate,
    ): Set<StandingReason> {
        val member = members.find(organisationId, setOf(memberId))
        return if (dues.behind(organisationId, member, today).isEmpty()) {
            emptySet()
        } else {
            setOf(StandingReason.BOSA_CONTRIBUTION_OVERDUE)
        }
    }
}
