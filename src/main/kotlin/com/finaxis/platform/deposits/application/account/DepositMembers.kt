package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.member.MemberMandate
import com.finaxis.platform.member.MemberRegisterLookup
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.RegisteredMember
import com.finaxis.platform.member.StandingReason
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** An admitted member held until the transaction ends, and the business date held with them. */
data class LockedDepositor(
    val memberId: UUID,
    val registered: RegisteredMember,
    val status: MemberStandingStatus,
    val restrictions: Set<StandingReason>,
    val businessDate: LocalDate,
    /** Who signs for a joint, group or company member; null for an individual. */
    val mandate: MemberMandate?,
) {
    /** Whether money may leave an account of theirs: not while they are suspended or leave. */
    val mayTakeOut: Boolean = mayTakeOut(status, restrictions)

    /** Whether [signed] are enough of the member's signatories, and nobody else. */
    fun isSignedBy(signed: Set<UUID>): Boolean =
        if (mandate == null) {
            signed.isEmpty()
        } else {
            mandate.signatoryMemberIds.containsAll(signed) &&
                signed.size >= mandate.requiredSignatories
        }

    /** Whether money may still be added for them: not while they leave, nor after. */
    val mayPayIn: Boolean =
        status == MemberStandingStatus.ACTIVE ||
            status == MemberStandingStatus.DORMANT ||
            status == MemberStandingStatus.SUSPENDED

    /** The rule itself, for a read that locks nobody. */
    companion object {
        private val NOTHING_LEAVES =
            setOf(StandingReason.KYC_EXPIRED, StandingReason.SIGNATORIES_INSUFFICIENT)

        /** Whether money may leave an account of a member who stands so. */
        fun mayTakeOut(
            status: MemberStandingStatus,
            restrictions: Set<StandingReason>,
        ): Boolean =
            (status == MemberStandingStatus.ACTIVE || status == MemberStandingStatus.DORMANT) &&
                restrictions.none { it in NOTHING_LEAVES }
    }
}

/** What a deposit act needs of the member and the tenant. */
@Component
class DepositMembers(
    private val standings: MemberStandings,
    private val register: MemberRegisterLookup,
    private val admitted: AdmittedMembers,
    private val tenants: DepositTenantLookup,
) {
    /**
     * Locks [memberId], before any lock of deposits (ADR 0068 N15), or answers null when the
     * tenant has no such member or they were never admitted. The caller has authorised the act.
     */
    fun lockAdmitted(
        organisationId: UUID,
        memberId: UUID,
    ): LockedDepositor? {
        val standing = standings.lockForAct(organisationId, memberId) ?: return null
        val registered = register.find(organisationId, memberId) ?: return null
        val businessDate =
            tenants.lockCurrentBusinessDate(organisationId)
                ?: conflict(
                    DepositProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        return LockedDepositor(
            memberId,
            registered,
            standing.status,
            standing.restrictions,
            businessDate,
            standing.mandate,
        )
    }

    /**
     * Locks [memberId] for a new account in their home branch: a member in good standing whose
     * identity is current. One whom [visibility] does not cover is refused as unknown.
     */
    fun lockForOpening(
        organisationId: UUID,
        memberId: UUID,
        visibility: DepositBranchVisibility,
    ): LockedDepositor {
        val member = lockAdmitted(organisationId, memberId)
        if (member == null || !visibility.covers(member.registered.homeBranchId)) {
            throw unseen(visibility)
        }
        if (member.status != MemberStandingStatus.ACTIVE) {
            conflict(
                DepositAccountErrors.MEMBER_NOT_ELIGIBLE,
                "An account is opened for an active member only.",
            )
        }
        if (StandingReason.KYC_EXPIRED in member.restrictions) {
            conflict(
                DepositAccountErrors.KYC_EXPIRED,
                "The member's identity documents or review have expired.",
            )
        }
        return member
    }

    /**
     * Locks those of [memberIds] who were admitted and are not leaving, in a statement or two
     * however many they are. The caller has authorised the act for the whole tenant.
     */
    fun lockStaying(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, RegisteredMember> =
        admitted.lock(organisationId, memberIds).associate {
            it.memberId to RegisteredMember(it.memberNumber, it.homeBranchId)
        }

    /**
     * The ids of those admitted and not leaving who have one of [memberNumbers], by number. The
     * caller has authorised the act for the whole tenant.
     */
    fun findStaying(
        organisationId: UUID,
        memberNumbers: Set<String>,
    ): Map<String, UUID> =
        admitted.findByNumber(organisationId, memberNumbers).mapValues { it.value.memberId }
}
