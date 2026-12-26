package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.GuarantorEligibility
import com.finaxis.platform.member.GuarantorEligibilityResult
import com.finaxis.platform.member.MemberAcknowledgement
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementCodes
import com.finaxis.platform.member.application.acknowledgement.MemberAcknowledgementStore
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/** A page of a member's requests, each as it stands now. */
data class MemberAcknowledgementList(
    val items: List<MemberAcknowledgement>,
    val totalItems: Long,
    /** Whether a code can be texted to the member; false leaves the signed form. */
    val smsAvailable: Boolean,
)

/** A form waiting for a second person, with what names its member. */
data class QueuedAcknowledgement(
    val acknowledgement: MemberAcknowledgement,
    val memberNumber: String?,
    val displayName: String,
    val smsAvailable: Boolean,
) {
    override fun toString(): String = "QueuedAcknowledgement(id=${acknowledgement.id})"
}

/** A page of the forms waiting. */
data class AcknowledgementQueue(
    val items: List<QueuedAcknowledgement>,
    val totalItems: Long,
)

/**
 * The gated reads of requests and of guarantor eligibility: `member.view` tenant-wide or at the
 * member's home branch, as [MemberQueryService].
 */
@Service
class AcknowledgementQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val store: MemberAcknowledgementStore,
    private val eligibility: GuarantorEligibility,
    private val codes: AcknowledgementCodes,
    private val clock: Clock,
) {
    /** A page of the member's requests, newest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        actor: MemberActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberAcknowledgementList {
        val id = seen(actor, memberId)
        requireValidPage(page, size)
        val result = store.ofMember(actor.organisationId, id, page, size)
        val now = clock.instant()
        return MemberAcknowledgementList(
            result.items.map { it.viewAt(now) },
            result.totalItems,
            codes.canReach(actor.organisationId, id),
        )
    }

    /** Whether the member may guarantee, and why not. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun eligibility(
        actor: MemberActor,
        memberId: UUID,
    ): GuarantorEligibilityResult {
        val id = seen(actor, memberId)
        return checkNotNull(eligibility.check(actor.organisationId, id))
    }

    /** A page of the forms waiting for a second person, oldest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun waiting(
        actor: MemberActor,
        page: Int,
        size: Int,
    ): AcknowledgementQueue {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val now = clock.instant()
        val result =
            store.waiting(actor.organisationId, visibility.restriction, now, page, size)
        return AcknowledgementQueue(
            result.items.map {
                QueuedAcknowledgement(
                    it.acknowledgement.viewAt(now),
                    it.memberNumber,
                    it.displayName,
                    codes.canReach(actor.organisationId, it.acknowledgement.memberId),
                )
            },
            result.totalItems,
        )
    }

    private fun seen(
        actor: MemberActor,
        memberId: UUID,
    ): UUID {
        val visibility = requireView(actor)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        return member.id
    }

    private fun requireView(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return visibility
    }
}
