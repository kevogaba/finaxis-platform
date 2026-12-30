package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.member.MemberRegisterLookup
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.RegisteredMember
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The member an application is about, held until the transaction ends. What an application says is
 * personal data, so none is written down for a member whose own was erased: an erasure takes the
 * same row, so the two never cross. The member is locked before the application.
 */
@Component
class LoanApplicants(
    private val standings: MemberStandings,
    private val members: MemberRegisterLookup,
) {
    /** The member, held; null when the tenant has none or they were never admitted. */
    fun hold(
        organisationId: UUID,
        memberId: UUID,
    ): RegisteredMember? {
        standings.lockForAct(organisationId, memberId)
        return members.find(organisationId, memberId)
    }

    /** Refuses a member whose personal data was erased. */
    fun requireKept(member: RegisteredMember?) {
        if (member?.erased != false) {
            conflict(
                LoanApplicationErrors.MEMBER_NOT_ELIGIBLE,
                "The member's personal data was erased, so nothing new is written down for them.",
            )
        }
    }
}
