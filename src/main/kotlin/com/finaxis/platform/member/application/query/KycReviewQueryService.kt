package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.kyc.KycReviewPage
import com.finaxis.platform.member.application.kyc.KycReviewSearch
import com.finaxis.platform.member.application.kyc.KycReviewStore
import com.finaxis.platform.member.application.kyc.QueuedKycReviewPage
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** What the work list is narrowed by; [statuses] holds open ones only. */
data class KycWorkListFilter(
    val statuses: Set<KycReviewStatus>,
    val dueBefore: LocalDate?,
    /** Only reviews past their date when true, only those not yet past it when false. */
    val overdue: Boolean?,
)

/** A page of the work list and the business date its lateness is read on. */
data class KycWorkList(
    val reviews: QueuedKycReviewPage,
    val businessDate: LocalDate?,
)

/**
 * The gated reads of KYC reviews: `member.view` tenant-wide or at the member's current home
 * branch, as [MemberQueryService].
 */
@Service
class KycReviewQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val reviews: KycReviewStore,
    private val businessDates: MemberBusinessDateLookup,
    private val readiness: KycReviewReadiness,
) {
    /** A page of the member's reviews, newest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        actor: MemberActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): KycReviewPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        return reviews.ofMember(actor.organisationId, member.id, page, size)
    }

    /** What the member's open review still needs; not found when none is open. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun readiness(
        actor: MemberActor,
        memberId: UUID,
    ): UpkeepReadiness {
        val visibility = requireView(actor)
        val member =
            members.find(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val latest = reviews.ofMember(actor.organisationId, member.id, 0, 1).items.firstOrNull()
        if (latest?.status?.open != true) throw ResourceNotFoundException()
        return readiness.of(member)
    }

    /** A page of the open reviews of the members the caller may see, earliest due first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun workList(
        actor: MemberActor,
        filter: KycWorkListFilter,
        page: Int,
        size: Int,
    ): KycWorkList {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val today = businessDates.currentBusinessDate(actor.organisationId)
        if (filter.overdue != null && today == null) {
            throw ConflictException(
                code = MemberErrors.BUSINESS_DATE_MISSING,
                safeDetail = "The organisation has no business date.",
            )
        }
        val before =
            listOfNotNull(filter.dueBefore, today.takeIf { filter.overdue == true }).minOrNull()
        val search =
            KycReviewSearch(
                organisationId = actor.organisationId,
                visibleBranchIds = visibility.restriction,
                statuses = filter.statuses,
                dueBefore = before,
                dueFrom = today.takeIf { filter.overdue == false },
                page = page,
                size = size,
            )
        return KycWorkList(reviews.search(search), today)
    }

    private fun requireView(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return visibility
    }
}
