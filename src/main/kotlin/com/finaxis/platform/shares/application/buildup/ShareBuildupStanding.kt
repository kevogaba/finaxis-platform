package com.finaxis.platform.shares.application.buildup

import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.member.MemberStandingContributor
import com.finaxis.platform.member.StandingReason
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Tells a member's standing that they are behind with their shares (ADR 0064 S8). It only informs:
 * which right a member then loses is for the module that grants the right.
 */
@Component
class ShareBuildupStanding(
    private val members: AdmittedMembers,
    private val rules: ShareBuildupRules,
) : MemberStandingContributor {
    override fun reasons(
        organisationId: UUID,
        memberId: UUID,
        today: LocalDate,
    ): Set<StandingReason> {
        val rule = rules.on(organisationId, today) ?: return emptySet()
        val member = members.find(organisationId, setOf(memberId))
        return if (rules.behind(organisationId, member, rule, today).isEmpty()) {
            emptySet()
        } else {
            setOf(StandingReason.SHARE_BUILDUP_OVERDUE)
        }
    }
}
