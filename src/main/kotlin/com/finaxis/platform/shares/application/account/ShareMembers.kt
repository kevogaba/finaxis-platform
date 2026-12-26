package com.finaxis.platform.shares.application.account

import com.finaxis.platform.common.persistence.UuidLockOrder
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.member.MemberRegisterLookup
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.RegisteredMember
import com.finaxis.platform.shares.ShareBranchVisibility
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.invalid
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
) {
    /** Whether they may add shares: not while they leave (ADR 0064 S16). */
    val mayHoldMore: Boolean =
        status == MemberStandingStatus.ACTIVE ||
            status == MemberStandingStatus.DORMANT ||
            status == MemberStandingStatus.SUSPENDED
}

/** The two people of a transfer, held as [LockedMember] is. */
data class TransferParties(
    val transferor: MemberStandingStatus,
    val transferee: MemberStandingStatus,
    /** How the register knows the transferee; null while they are an applicant. */
    val receiver: RegisteredMember?,
    val businessDate: LocalDate,
)

/** What a share movement needs of the member and the tenant. */
@Component
class ShareMembers(
    private val standings: MemberStandings,
    private val register: MemberRegisterLookup,
    private val admitted: AdmittedMembers,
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
        return LockedMember(registered, standing.status, businessDate(organisationId))
    }

    /**
     * Locks [memberIds] in ascending id and answers those who were ever admitted. The caller has
     * authorised the act for the whole tenant.
     */
    fun lockAdmitted(
        organisationId: UUID,
        memberIds: Collection<UUID>,
    ): Map<UUID, LockedMember> {
        val businessDate = businessDate(organisationId)
        return UuidLockOrder
            .sorted(memberIds.distinct())
            .mapNotNull { id ->
                val standing = standings.lockForAct(organisationId, id)
                val registered = register.find(organisationId, id)
                if (standing == null || registered == null) {
                    null
                } else {
                    id to LockedMember(registered, standing.status, businessDate)
                }
            }.toMap()
    }

    /**
     * Locks those of [memberIds] who were admitted and are not leaving, in a statement or two
     * however many they are, and the business date with them. The caller has authorised the act for
     * the whole tenant.
     */
    fun lockStaying(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, RegisteredMember> {
        val staying = admitted.lock(organisationId, memberIds)
        businessDate(organisationId)
        return staying.associate {
            it.memberId to RegisteredMember(it.memberNumber, it.homeBranchId)
        }
    }

    /**
     * Locks the member who gives shares and the member or applicant who is to receive them, in
     * ascending id (ADR 0064 S12). The caller has authorised the act on the giver's account.
     */
    fun lockParties(
        organisationId: UUID,
        transferorId: UUID,
        transfereeId: UUID,
    ): TransferParties {
        val standing =
            UuidLockOrder
                .sorted(listOf(transferorId, transfereeId))
                .associateWith { standings.lockForAct(organisationId, it)?.status }
        return TransferParties(
            transferor = checkNotNull(standing[transferorId]) { "An account has a member." },
            transferee =
                standing[transfereeId] ?: invalid(
                    ShareAccountErrors.TRANSFEREE_UNKNOWN,
                    "No member or applicant has this id.",
                ),
            receiver = register.find(organisationId, transfereeId),
            businessDate = businessDate(organisationId),
        )
    }

    private fun businessDate(organisationId: UUID): LocalDate =
        tenants.lockCurrentBusinessDate(organisationId)
            ?: conflict(
                ShareProductErrors.BUSINESS_DATE_MISSING,
                "The organisation has no business date.",
            )
}
