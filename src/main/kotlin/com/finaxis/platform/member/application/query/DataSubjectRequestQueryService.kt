package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberRetentionLookup
import com.finaxis.platform.member.application.privacy.DataSubjectRequest
import com.finaxis.platform.member.application.privacy.DataSubjectRequestPage
import com.finaxis.platform.member.application.privacy.DataSubjectRequestSearch
import com.finaxis.platform.member.application.privacy.DataSubjectRequestStore
import com.finaxis.platform.member.application.privacy.ErasureMember
import com.finaxis.platform.member.application.privacy.ExpiredRecordPage
import com.finaxis.platform.member.application.privacy.ExpiredRecordSearch
import com.finaxis.platform.member.application.privacy.MemberErasureStore
import com.finaxis.platform.member.application.privacy.NamedMember
import com.finaxis.platform.member.application.privacy.ResponseDeadline
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.DataSubjectRequestStatus
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** Which requests to list. [overdue] keeps the open ones past their deadline. */
data class DataSubjectRequestFilter(
    val status: DataSubjectRequestStatus?,
    val overdue: Boolean,
    val memberId: UUID?,
    val page: Int,
    val size: Int,
)

/** One request and whether it is late today. */
data class DataSubjectRequestView(
    val request: DataSubjectRequest,
    val overdue: Boolean,
    /** Whose request it is. */
    val member: NamedMember? = null,
    /** For an erasure, the member as the approver is to check them. */
    val subject: ErasureMember? = null,
)

/** One page of requests. */
data class DataSubjectRequestViewPage(
    val items: List<DataSubjectRequestView>,
    val totalItems: Long,
)

/** This request as read on the business date [today]: an open one past its deadline is late. */
internal fun DataSubjectRequest.viewOn(today: LocalDate) =
    DataSubjectRequestView(
        this,
        status == DataSubjectRequestStatus.OPEN && dueOn?.isBefore(today) == true,
    )

/**
 * The data protection officer's reads (`data_subject_request.view`, tenant-wide): the requests,
 * the late ones among them, and the records past the period they are kept for. Nothing here
 * erases.
 */
@Service
class DataSubjectRequestQueryService(
    private val guard: MemberPermissionGuard,
    private val requests: DataSubjectRequestStore,
    private val members: MemberErasureStore,
    private val retention: MemberRetentionLookup,
    private val deadlines: ResponseDeadline,
) {
    /** A page of the requests matching [filter], the nearest deadline first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: MemberActor,
        filter: DataSubjectRequestFilter,
    ): DataSubjectRequestViewPage {
        require(actor)
        requireValidPage(filter.page, filter.size)
        val today = deadlines.today(actor.organisationId)
        val page: DataSubjectRequestPage =
            requests.search(
                DataSubjectRequestSearch(
                    actor.organisationId,
                    filter.status,
                    today.takeIf { filter.overdue },
                    filter.memberId,
                    filter.page,
                    filter.size,
                ),
            )
        val named = requests.named(actor.organisationId, page.items.map { it.memberId }.distinct())
        return DataSubjectRequestViewPage(
            page.items.map { it.viewOn(today).copy(member = named[it.memberId]) },
            page.totalItems,
        )
    }

    /** One request; an erasure names the member its approver is to check. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: MemberActor,
        requestId: UUID,
    ): DataSubjectRequestView {
        require(actor)
        val request =
            requests.find(actor.organisationId, requestId) ?: throw ResourceNotFoundException()
        val subject =
            if (request.kind == DataSubjectRequestKind.ERASURE) {
                members.find(actor.organisationId, request.memberId)
            } else {
                null
            }
        return request
            .viewOn(deadlines.today(actor.organisationId))
            .copy(
                member =
                    requests
                        .named(actor.organisationId, listOf(request.memberId))[request.memberId],
                subject = subject,
            )
    }

    /**
     * The days the tenant's regulatory pack gives to answer a request, or null where it states
     * none and a new request must carry its own due date. For whoever records one.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun responseDays(actor: MemberActor): Long? {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.REQUEST_MANAGE,
        )
        return deadlines.days(actor.organisationId)
    }

    /**
     * Rejected and withdrawn applications closed a year ago or more, and former members past the
     * tenant's retention period. A former member is listed only once a period is stated.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun expiredRecords(
        actor: MemberActor,
        page: Int,
        size: Int,
    ): ExpiredRecordPage {
        require(actor)
        requireValidPage(page, size)
        val today = deadlines.today(actor.organisationId)
        val years = retention.exitedMemberRetentionYears(actor.organisationId)
        return members.expired(
            ExpiredRecordSearch(
                actor.organisationId,
                today.minusYears(APPLICATION_RETENTION_YEARS),
                years?.let { today.minusYears(it.toLong()) },
                page,
                size,
            ),
        )
    }

    private fun require(actor: MemberActor) =
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.REQUEST_VIEW,
        )

    private companion object {
        /** How long a refused or withdrawn application is kept (owner decision, 2026-12-24). */
        const val APPLICATION_RETENTION_YEARS = 1L
    }
}
