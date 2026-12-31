package com.finaxis.platform.member.application

import com.finaxis.platform.member.MemberRegisterLookup
import com.finaxis.platform.member.RegisteredMember
import org.springframework.stereotype.Component
import java.util.UUID

/** [MemberRegisterLookup] over the register; it decrypts nothing. */
@Component
class MemberRegisterReader(
    private val members: MemberStore,
) : MemberRegisterLookup {
    override fun find(
        organisationId: UUID,
        memberId: UUID,
    ): RegisteredMember? =
        members.findSummary(organisationId, memberId, visibleBranchIds = null)?.let { member ->
            member.memberNumber?.let {
                RegisteredMember(it, member.homeBranchId, erased = member.erasedAt != null)
            }
        }
}
