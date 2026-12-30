package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.exit.DroppedExitCancellation
import com.finaxis.platform.member.application.exit.DroppedExitCancellationStore
import com.finaxis.platform.member.application.exit.MemberExit
import com.finaxis.platform.member.application.exit.MemberExitReadiness
import com.finaxis.platform.member.application.exit.MemberExitSearch
import com.finaxis.platform.member.application.exit.MemberExitStore
import com.finaxis.platform.member.application.exit.ProductClearance
import com.finaxis.platform.member.application.exit.QueuedMemberExit
import com.finaxis.platform.member.domain.MemberExitEvidence
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

private const val DROPPED_SHOWN = 10

/** An exit with what follows from today's business date and the tenant's settings. */
data class MemberExitView(
    val exit: MemberExit,
    /** Days until the effective date, zero once reached; null when over or without a date. */
    val daysRemaining: Long?,
    /** What the exit still needs before it can complete; empty when over. */
    val missingEvidence: List<MemberExitEvidence>,
    /** The newest cancellations that did not go ahead. */
    val droppedCancellations: List<DroppedExitCancellation>,
    /** What each product says now, or said when the exit completed. */
    val clearance: List<ProductClearance>,
    /** True when nothing stops a second person completing it today. */
    val readyToComplete: Boolean,
    /** The day by which the law wants the member's money back with them; null when over. */
    val refundDueOn: LocalDate?,
    /** Nominees of a completed death exit whom no message can reach. */
    val nomineesToCall: List<NomineeToCall>,
    /** Who had a hand in an open exit, so may not complete it while its switch is on. */
    val makers: List<UUID>,
)

/**
 * A nominee staff have to call. [contact] is shown only to a holder of `member_exit.approve` at
 * the home branch, and is null for everyone else.
 */
data class NomineeToCall(
    val relatedPartyId: UUID,
    val fullName: String,
    val contact: String?,
) {
    override fun toString(): String = "NomineeToCall(relatedPartyId=$relatedPartyId)"
}

/** One page of a member's exits and the total of all of them. */
data class MemberExitViewPage(
    val items: List<MemberExitView>,
    val totalItems: Long,
)

/** An exit in the queue, with its days remaining. */
data class QueuedMemberExitView(
    val entry: QueuedMemberExit,
    val daysRemaining: Long?,
)

/** One page of the queue and the total of all matches. */
data class QueuedMemberExitViewPage(
    val items: List<QueuedMemberExitView>,
    val totalItems: Long,
)

/** What the queue lists; `status` is `REQUESTED` unless stated. */
data class MemberExitQueueFilter(
    val status: MemberExitStatus = MemberExitStatus.REQUESTED,
    val kind: MemberExitKind? = null,
    val withdrawalPending: Boolean? = null,
)

/**
 * The gated reads of exits: `member.view` tenant-wide or at the member's current home branch, as
 * [MemberQueryService]. A member's exit also says what each product makes of it.
 */
@Service
@Suppress("LongParameterList") // The collaborators of the exit reads; each is used directly.
class MemberExitQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val exits: MemberExitStore,
    private val cancellations: DroppedExitCancellationStore,
    private val businessDates: MemberBusinessDateLookup,
    private val readiness: MemberExitReadiness,
    private val nominees: MemberNomineeCalls,
) {
    /** A page of the member's exits, newest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        actor: MemberActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberExitViewPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val found = exits.ofMember(actor.organisationId, member.id, page, size)
        val today = businessDates.currentBusinessDate(actor.organisationId)
        val dropped =
            cancellations.droppedCancellations(
                actor.organisationId,
                found.items.map { it.id },
                DROPPED_SHOWN,
            )
        return MemberExitViewPage(
            found.items.map {
                view(actor, it, today, member.homeBranchId)
                    .copy(droppedCancellations = dropped[it.id].orEmpty())
            },
            found.totalItems,
        )
    }

    /** A page of the exits of the members the caller may see, earliest effective date first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun queue(
        actor: MemberActor,
        filter: MemberExitQueueFilter,
        page: Int,
        size: Int,
    ): QueuedMemberExitViewPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val found =
            exits.search(
                MemberExitSearch(
                    organisationId = actor.organisationId,
                    visibleBranchIds = visibility.restriction,
                    status = filter.status,
                    kind = filter.kind,
                    withdrawalPending = filter.withdrawalPending,
                    page = page,
                    size = size,
                ),
            )
        val today = businessDates.currentBusinessDate(actor.organisationId)
        return QueuedMemberExitViewPage(
            found.items.map { QueuedMemberExitView(it, daysRemaining(it.exit, today)) },
            found.totalItems,
        )
    }

    private fun view(
        actor: MemberActor,
        exit: MemberExit,
        today: LocalDate?,
        homeBranchId: UUID,
    ): MemberExitView {
        val open = exit.status == MemberExitStatus.REQUESTED
        val missing = if (open) readiness.missingEvidence(exit) else emptyList()
        val clearance = if (open) readiness.clearance(exit, homeBranchId) else exit.clearance
        val due = open && today != null && today >= exit.effectiveOn
        val settled = missing.isEmpty() && clearance.all { it.cleared }
        return MemberExitView(
            exit,
            daysRemaining(exit, today),
            missing,
            emptyList(),
            clearance,
            due && settled && nothingPending(exit),
            if (open) readiness.dueOn(exit, homeBranchId) else null,
            nominees.of(actor, exit, homeBranchId, today),
            if (open) readiness.makers(exit).sorted() else emptyList(),
        )
    }

    /** Whether no cancellation, status change or change of details waits on the member. */
    private fun nothingPending(exit: MemberExit): Boolean =
        !exit.withdrawalPending && !readiness.statusChangePending(exit) &&
            !readiness.memberChangePending(exit)

    private fun daysRemaining(
        exit: MemberExit,
        today: LocalDate?,
    ): Long? {
        if (exit.status != MemberExitStatus.REQUESTED || today == null) return null
        return maxOf(0, ChronoUnit.DAYS.between(today, exit.effectiveOn))
    }

    private fun requireView(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return visibility
    }
}
