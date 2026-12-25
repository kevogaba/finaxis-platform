package com.finaxis.platform.shares.application.account

import com.finaxis.platform.member.MemberRegisterLookup
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.RegisteredMember
import com.finaxis.platform.shares.ShareBranchVisibility
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.product.ShareProductErrors
import com.finaxis.platform.shares.application.unseen
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** An admitted member held until the transaction ends, and the business date held with them. */
data class LockedMember(
    val registered: RegisteredMember,
    val status: MemberStandingStatus,
    val businessDate: LocalDate,
)

/** What a share movement needs of the member and the tenant. */
@Component
class ShareMembers(
    private val standings: MemberStandings,
    private val register: MemberRegisterLookup,
    private val tenants: ShareTenantLookup,
) {
    /**
     * Locks [memberId], before any lock of shares (ADR 0064 S12). Refuses a member the caller
     * cannot see under [visibility], and an applicant who was never admitted.
     */
    fun lock(
        organisationId: UUID,
        memberId: UUID,
        visibility: ShareBranchVisibility,
    ): LockedMember {
        val standing = standings.lockForAct(organisationId, memberId) ?: throw unseen(visibility)
        val registered = register.find(organisationId, memberId)
        if (registered == null) {
            if (visibility is ShareBranchVisibility.Branches) throw unseen(visibility)
            conflict(
                ShareAccountErrors.MEMBER_NOT_ELIGIBLE,
                "Only an admitted member who is not leaving may add shares.",
            )
        }
        val today =
            tenants.lockCurrentBusinessDate(organisationId)
                ?: conflict(
                    ShareProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        return LockedMember(registered, standing.status, today)
    }
}
