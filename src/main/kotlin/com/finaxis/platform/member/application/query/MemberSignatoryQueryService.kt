package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberSignatoryStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.SignedForPage
import com.finaxis.platform.member.application.SignedForSearch
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.countsTowardsMandate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * One signatory as a reader sees them. Their number and name are null when their own home branch
 * is not one the reader may view. The string form holds neither.
 */
data class MemberSignatoryView(
    val signatoryMemberId: UUID,
    val role: String,
    val status: MemberStatus,
    val countsTowardsMandate: Boolean,
    val memberNumber: String?,
    val displayName: String?,
) {
    override fun toString(): String =
        "MemberSignatoryView(signatory=$signatoryMemberId, status=$status)"
}

/** A member's mandate and current signatories, and the version a replacement must name. */
data class MemberSignatorySet(
    val memberId: UUID,
    val rowVersion: Long,
    val mandateRule: MandateRule?,
    val requiredSignatories: Int?,
    val signatories: List<MemberSignatoryView>,
) {
    /** How many of them can still sign. */
    val countedSignatories: Int get() = signatories.count { it.countsTowardsMandate }

    /** True when a rule is set and enough can sign; a warning to the officer when false. */
    val mandateSatisfied: Boolean
        get() = requiredSignatories != null && countedSignatories >= requiredSignatories
}

/**
 * The gated reads of signatories (ADR 0030 point 5): `member.view` tenant-wide or at the named
 * member's home branch. A signatory who has left is flagged here on every member they sign for,
 * derived from their status.
 */
@Service
class MemberSignatoryQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val signatories: MemberSignatoryStore,
) {
    /** The signatories of [memberId], read from one snapshot. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun signatories(
        actor: MemberActor,
        memberId: UUID,
    ): MemberSignatorySet {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val restriction = visibility.restriction
        val member =
            members.findSummary(actor.organisationId, memberId, restriction)
                ?: throw unseenMember(visibility)
        val views =
            signatories.current(actor.organisationId, member.id).map {
                val seen = restriction == null || it.homeBranchId in restriction
                MemberSignatoryView(
                    signatoryMemberId = it.signatoryMemberId,
                    role = it.role,
                    status = it.status,
                    countsTowardsMandate = it.status.countsTowardsMandate,
                    memberNumber = it.memberNumber.takeIf { _ -> seen },
                    displayName = it.displayName.takeIf { _ -> seen },
                )
            }
        return MemberSignatorySet(
            memberId = member.id,
            rowVersion = member.rowVersion,
            mandateRule = member.mandateRule,
            requiredSignatories = member.mandateRule?.requiredSignatories(member.memberType),
            signatories = views,
        )
    }

    /**
     * The members [memberId] signs for, among those whose home branch the caller can view; the
     * others are neither listed nor counted.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun mandates(
        actor: MemberActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): SignedForPage {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        requireValidPage(page, size)
        val restriction = visibility.restriction
        val member =
            members.findSummary(actor.organisationId, memberId, restriction)
                ?: throw unseenMember(visibility)
        return signatories.signedFor(
            SignedForSearch(actor.organisationId, member.id, restriction, page, size),
        )
    }
}
