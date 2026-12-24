package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberEmployment
import com.finaxis.platform.member.application.MemberEmploymentStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.maskAllButTail
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * A member's current employments and the version a replacement of them must name. When [masked],
 * each payroll number shows only its tail.
 */
data class MemberEmploymentSet(
    val memberId: UUID,
    val rowVersion: Long,
    val masked: Boolean,
    val employments: List<MemberEmployment>,
)

/** The gated read of a member's employments, authorised as [MemberQueryService] is. */
@Service
class MemberEmploymentQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val employmentStore: MemberEmploymentStore,
) {
    /**
     * One member's current employments, read from one snapshot. Payroll numbers are whole only
     * for the author of a `DRAFT`, who states them; every other reader gets them masked.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun employments(
        actor: MemberActor,
        memberId: UUID,
    ): MemberEmploymentSet {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val whole = member.status == MemberStatus.DRAFT && member.createdBy == actor.actorId
        val employments = employmentStore.current(actor.organisationId, member.id)
        return MemberEmploymentSet(
            memberId = member.id,
            rowVersion = member.rowVersion,
            masked = !whole,
            employments =
                if (whole) {
                    employments
                } else {
                    employments.map { row ->
                        row.copy(payrollNumber = row.payrollNumber?.let(::maskAllButTail))
                    }
                },
        )
    }
}
