package com.finaxis.platform.member.application.exit

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.ExpectedState
import com.finaxis.platform.member.application.MemberApplicationLock
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberMove
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStateChange
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.status.MemberStatusRequestStore
import com.finaxis.platform.member.domain.EXITABLE_STATUSES
import com.finaxis.platform.member.domain.FreeText
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.exitRequestTransition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** An exit to request, naming the member's version the caller read. */
data class RequestMemberExitCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val kind: MemberExitKind,
    /** When a voluntary leaver gave notice; the business date when not stated. */
    val noticeGivenOn: LocalDate?,
    val resolutionReference: String?,
) {
    override fun toString(): String = "RequestMemberExitCommand(memberId=$memberId, kind=$kind)"
}

/** The resolution reference of an expulsion, stated after the request. */
data class RecordExitResolutionCommand(
    val act: MemberExitActCommand,
    val resolutionReference: String,
) {
    override fun toString(): String = "RecordExitResolutionCommand(exit=${act.exitId})"
}

private const val MAXIMUM_REFERENCE_LENGTH = 100

/**
 * Requests an exit and states its resolution reference (ADR 0062 D11, W5). The member leaves
 * service at once (`EXITING`) and completes later (#547c). `member_status.change` at the home
 * branch. Every act holds the member row, then the exit row, then the business date.
 *
 * A status change still waiting for its second person refuses the request: it is decided first, so
 * that none revives if the exit is withdrawn. No clearance is asked here.
 */
@Service
@Suppress("LongParameterList") // The collaborators of two acts; each is used directly.
class MemberExitService(
    private val guard: MemberPermissionGuard,
    private val locks: MemberExitLock,
    private val members: MemberApplicationLock,
    private val exits: MemberExitStore,
    private val statusRequests: MemberStatusRequestStore,
    private val businessDates: MemberBusinessDateLookup,
    private val society: SocietyPolicy,
    private val stateChange: MemberStateChange,
    private val auditService: AuditService,
) {
    /**
     * Records the exit and moves the member to `EXITING`. A voluntary exit takes effect after the
     * by-law notice in force today, which a later by-law change does not move; a death or an
     * expulsion takes effect today.
     */
    @Transactional
    fun request(command: RequestMemberExitCommand): MemberExit {
        val actor = command.actor
        val member = leaver(command)
        val today =
            businessDates.lockCurrentBusinessDate(actor.organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The society has no business date.",
                )
        val reference = command.resolutionReference?.let { referenceFor(command.kind, it) }
        val dates = dates(command, member, today)
        val exit =
            exits.insert(
                NewMemberExit(
                    organisationId = actor.organisationId,
                    memberId = member.id,
                    kind = command.kind,
                    noticeGivenOn = dates.givenOn,
                    effectiveOn = dates.effectiveOn,
                    previousStatus = member.status,
                    resolutionReference = reference,
                    actorId = actor.actorId,
                ),
            ) ?: error("A member that is not EXITING already has an open exit.")
        val changed =
            stateChange.apply(
                actor.actorId,
                member,
                MemberMove(
                    transition = exitRequestTransition(member.status),
                    desired = member,
                    // A dead member is sent nothing.
                    event =
                        MemberEvents.EXIT_REQUESTED.takeIf {
                            command.kind != MemberExitKind.DECEASED
                        },
                    metadata =
                        dates.bylawVersionId
                            ?.let { mapOf("bylawVersionId" to it.toString()) }
                            .orEmpty(),
                ),
            )
        record(MemberAuditActions.EXIT_REQUEST, actor.actorId, changed, exit)
        return exit
    }

    /** States or corrects the resolution that expelled the member. */
    @Transactional
    fun recordResolution(command: RecordExitResolutionCommand): MemberExit {
        val hand =
            locks.lock(
                command.act,
                guard.mutationBranchVisibility(
                    command.act.actor.actorId,
                    command.act.actor.organisationId,
                    MemberPermissions.STATUS_CHANGE,
                ),
            )
        val actorId = command.act.actor.actorId
        val reference = referenceFor(hand.exit.kind, command.resolutionReference)
        val written =
            exits.write(
                hand.exit,
                hand.exit.copy(resolutionReference = reference, resolutionRecordedBy = actorId),
                actorId,
            )
        record(MemberAuditActions.EXIT_RESOLUTION, actorId, hand.member, written)
        return written
    }

    /** The member row, locked and fit to start this exit. */
    private fun leaver(command: RequestMemberExitCommand): MemberRecord {
        val actor = command.actor
        val member =
            members.lock(
                actor,
                guard.mutationBranchVisibility(
                    actor.actorId,
                    actor.organisationId,
                    MemberPermissions.STATUS_CHANGE,
                ),
                command.memberId,
            )
        members.requireState(
            member,
            ExpectedState(
                command.rowVersion,
                EXITABLE_STATUSES,
                MemberErrors.EXIT_NOT_ALLOWED,
                "Only an active, dormant or suspended member leaves.",
            ),
        )
        requireKindFor(command.kind, member)
        if (statusRequests.hasPending(actor.organisationId, member.id)) {
            throw ConflictException(
                code = MemberErrors.STATUS_REQUEST_PENDING,
                safeDetail = "The member's pending status change is decided first.",
            )
        }
        return member
    }

    private data class ExitDates(
        val givenOn: LocalDate,
        val effectiveOn: LocalDate,
        val bylawVersionId: UUID?,
    )

    private fun dates(
        command: RequestMemberExitCommand,
        member: MemberRecord,
        today: LocalDate,
    ): ExitDates {
        val stated = command.noticeGivenOn
        if (command.kind != MemberExitKind.VOLUNTARY) {
            if (stated != null && stated != today) refuseNoticeDate()
            return ExitDates(today, today, null)
        }
        val givenOn = stated ?: today
        val admittedOn = member.admittedOn
        if (givenOn > today || (admittedOn != null && givenOn < admittedOn)) refuseNoticeDate()
        val bylaws = society.forTenant(member.organisationId, today)
        return ExitDates(
            givenOn,
            givenOn.plusDays(bylaws.exitNoticeDays.toLong()),
            bylaws.policyVersionId,
        )
    }

    private fun requireKindFor(
        kind: MemberExitKind,
        member: MemberRecord,
    ) {
        if (kind == MemberExitKind.DECEASED && member.memberType != MemberType.INDIVIDUAL) {
            throw InvalidOperationException(
                code = MemberErrors.EXIT_KIND_NOT_ALLOWED,
                safeDetail = "Only an individual member is recorded as deceased.",
            )
        }
    }

    private fun referenceFor(
        kind: MemberExitKind,
        stated: String,
    ): String {
        if (kind != MemberExitKind.EXPELLED) {
            throw InvalidOperationException(
                code = MemberErrors.EXIT_EVIDENCE_NOT_ALLOWED,
                safeDetail = "Only an expulsion has a resolution reference.",
            )
        }
        val reference = FreeText.trim(stated)
        val acceptable =
            reference.length in 1..MAXIMUM_REFERENCE_LENGTH &&
                FreeText.isClean(reference) && FreeText.shows(reference)
        if (!acceptable) {
            throw InvalidOperationException(
                code = MemberErrors.EXIT_RESOLUTION_INVALID,
                safeDetail = "The resolution reference is not valid.",
            )
        }
        return reference
    }

    private fun refuseNoticeDate(): Nothing =
        throw InvalidOperationException(
            code = MemberErrors.EXIT_NOTICE_DATE_INVALID,
            safeDetail =
                "Notice is given between admission and today, and only a voluntary exit " +
                    "states an earlier day.",
        )

    private fun record(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        exit: MemberExit,
    ) {
        auditService.record(
            MemberAuditCommands.success(action, actorId, member, exitAuditFacts(exit)),
        )
    }
}
