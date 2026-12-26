package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.status.MemberStatusRequestPage
import com.finaxis.platform.member.application.status.MemberStatusRequestSearch
import com.finaxis.platform.member.application.status.MemberStatusRequestStore
import com.finaxis.platform.member.application.status.QueuedMemberStatusRequestPage
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The gated reads of status requests: `member.view` tenant-wide or at the member's current home
 * branch, as [MemberQueryService].
 */
@Service
class MemberStatusRequestQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val requests: MemberStatusRequestStore,
) {
    /** A page of the member's requests, newest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        actor: MemberActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberStatusRequestPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        return requests.ofMember(actor.organisationId, member.id, page, size)
    }

    /** A page of the requests of one state of the members the caller may see, oldest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun queue(
        actor: MemberActor,
        status: MemberStatusRequestStatus,
        kind: MemberStatusChangeKind?,
        page: Int,
        size: Int,
    ): QueuedMemberStatusRequestPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        return requests.search(
            MemberStatusRequestSearch(
                organisationId = actor.organisationId,
                visibleBranchIds = visibility.restriction,
                status = status,
                kind = kind,
                page = page,
                size = size,
            ),
        )
    }

    private fun requireView(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return visibility
    }
}
