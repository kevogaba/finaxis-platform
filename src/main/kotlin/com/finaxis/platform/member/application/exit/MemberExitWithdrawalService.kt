package com.finaxis.platform.member.application.exit

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberMove
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStateChange
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.requireStatedReason
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.exitWithdrawalTransition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/** A cancellation of an exit and why. The string form holds no reason. */
data class WithdrawMemberExitCommand(
    val act: MemberExitActCommand,
    val reason: String,
) {
    init {
        requireStatedReason(reason)
    }

    override fun toString(): String = "WithdrawMemberExitCommand(exit=${act.exitId})"
}

/** A refusal of a waiting cancellation and why. The string form holds no reason. */
data class RejectExitCancellationCommand(
    val act: MemberExitActCommand,
    val reason: String,
) {
    init {
        requireStatedReason(reason)
    }

    override fun toString(): String = "RejectExitCancellationCommand(exit=${act.exitId})"
}

/**
 * Cancels an exit, which stays open until it completes (decision 46). Before its effective date
 * any holder of `member_status.change` cancels it at once: the exit is the member's, not the
 * officer's who recorded it. On or after that date the cancellation waits for a holder of
 * `member_status.approve`, who must be another person while the tenant's switch is on (ADR 0065).
 * The member returns to the state the exit's row holds.
 */
@Service
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class MemberExitWithdrawalService(
    private val guard: MemberPermissionGuard,
    private val locks: MemberExitLock,
    private val exits: MemberExitStore,
    private val dropped: DroppedExitCancellationStore,
    private val businessDates: MemberBusinessDateLookup,
    private val secondPerson: MemberExitSecondPerson,
    private val stateChange: MemberStateChange,
    private val documents: MemberDocumentStore,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /** Cancels the exit, or asks for it to be cancelled when it has taken effect. */
    @Transactional
    fun withdraw(command: WithdrawMemberExitCommand): MemberExit {
        val hand =
            locks.lock(
                command.act,
                visibility(command.act.actor, MemberPermissions.STATUS_CHANGE),
            )
        val actorId = command.act.actor.actorId
        if (hand.exit.withdrawalPending) {
            throw ConflictException(
                code = MemberErrors.EXIT_WITHDRAWAL_PENDING,
                safeDetail = "A cancellation of this exit already waits.",
            )
        }
        val today =
            businessDates.lockCurrentBusinessDate(command.act.actor.organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The society has no business date.",
                )
        val asked = PendingExitWithdrawal(actorId, clock.instant(), command.reason)
        val facts = mapOf<String, Any>(MemberAuditCommands.REASON_LENGTH to command.reason.length)
        if (today < hand.exit.effectiveOn) {
            return apply(actorId, hand, asked, MemberAuditActions.EXIT_WITHDRAW, facts)
        }
        val written = exits.write(hand.exit, hand.exit.copy(withdrawal = asked), actorId)
        record(MemberAuditActions.EXIT_WITHDRAW_REQUEST, actorId, hand.member, written, facts)
        return written
    }

    /** Agrees to a waiting cancellation and returns the member to where they were. */
    @Transactional
    fun approve(command: MemberExitActCommand): MemberExit {
        val hand = locks.lock(command, visibility(command.actor, MemberPermissions.STATUS_APPROVE))
        val actorId = command.actor.actorId
        val asked = waiting(hand)
        val self = selfDecision(actorId, hand, asked, MemberAuditActions.EXIT_WITHDRAW)
        return apply(actorId, hand, asked, MemberAuditActions.EXIT_WITHDRAW, self)
    }

    /** Refuses a waiting cancellation, keeping both reasons; the exit goes on. */
    @Transactional
    fun reject(command: RejectExitCancellationCommand): MemberExit {
        val act = command.act
        val hand = locks.lock(act, visibility(act.actor, MemberPermissions.STATUS_APPROVE))
        val actorId = act.actor.actorId
        val asked = waiting(hand)
        val self = selfDecision(actorId, hand, asked, MemberAuditActions.EXIT_WITHDRAW_REJECT)
        keep(actorId, hand, asked, DroppedCancellationOutcome.REJECTED, command.reason)
        return clear(
            actorId,
            hand,
            MemberAuditActions.EXIT_WITHDRAW_REJECT,
            self + (MemberAuditCommands.REASON_LENGTH to command.reason.length),
        )
    }

    /** Takes a waiting cancellation back, by whoever asked. */
    @Transactional
    fun cancel(command: MemberExitActCommand): MemberExit {
        val hand = locks.lock(command, visibility(command.actor, MemberPermissions.STATUS_CHANGE))
        val actorId = command.actor.actorId
        val asked = waiting(hand)
        if (asked.requestedBy != actorId) {
            locks.deny(
                MemberAuditActions.EXIT_WITHDRAW_CANCEL,
                actorId,
                hand,
                MemberErrors.EXIT_WITHDRAWAL_NOT_REQUESTER,
                "Only the person who asked may take the cancellation back.",
            )
        }
        keep(actorId, hand, asked, DroppedCancellationOutcome.TAKEN_BACK, null)
        return clear(actorId, hand, MemberAuditActions.EXIT_WITHDRAW_CANCEL, emptyMap())
    }

    private fun keep(
        actorId: UUID,
        hand: ExitInHand,
        asked: PendingExitWithdrawal,
        outcome: DroppedCancellationOutcome,
        rejectionReason: String?,
    ) = dropped.keep(
        hand.exit,
        DroppedExitCancellation(outcome, asked, actorId, clock.instant(), rejectionReason),
    )

    private fun visibility(
        actor: MemberActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun waiting(hand: ExitInHand): PendingExitWithdrawal =
        hand.exit.withdrawal
            ?: throw ConflictException(
                code = MemberErrors.EXIT_WITHDRAWAL_NOT_PENDING,
                safeDetail = "No cancellation of this exit waits.",
            )

    private fun selfDecision(
        actorId: UUID,
        hand: ExitInHand,
        asked: PendingExitWithdrawal,
        action: String,
    ): Map<String, Any> {
        if (asked.requestedBy != actorId) return emptyMap()
        if (secondPerson.requiredBy(hand.member.organisationId)) {
            locks.deny(
                action,
                actorId,
                hand,
                MemberErrors.EXIT_CHECKER_IS_REQUESTER,
                "A cancellation is decided by a second person.",
            )
        }
        return mapOf(MemberAuditCommands.SELF_APPROVED to true)
    }

    private fun apply(
        actorId: UUID,
        hand: ExitInHand,
        asked: PendingExitWithdrawal,
        action: String,
        facts: Map<String, Any>,
    ): MemberExit {
        val changed =
            stateChange.apply(
                actorId,
                hand.member,
                MemberMove(
                    transition = exitWithdrawalTransition(hand.exit.previousStatus),
                    desired = hand.member,
                    reason = asked.reason,
                ),
            )
        endEvidence(actorId, hand)
        val written =
            exits.write(
                hand.exit,
                hand.exit.copy(
                    status = MemberExitStatus.WITHDRAWN,
                    withdrawal = asked,
                    decidedBy = actorId,
                    decidedAt = clock.instant(),
                ),
                actorId,
            )
        record(action, actorId, changed, written, facts)
        return written
    }

    /**
     * A withdrawn exit's files stay, as what was recorded, but are no longer the member's current
     * documents.
     */
    private fun endEvidence(
        actorId: UUID,
        hand: ExitInHand,
    ) {
        val held = listOfNotNull(hand.exit.deathRecordDocumentId, hand.exit.signedFormDocumentId)
        val current: List<MemberDocument> =
            documents.current(hand.member.organisationId, hand.member.id).filter { it.id in held }
        documents.end(
            hand.member.organisationId,
            current.map { it.id },
            MemberDocumentStatus.SUPERSEDED,
            actorId,
        )
    }

    private fun clear(
        actorId: UUID,
        hand: ExitInHand,
        action: String,
        facts: Map<String, Any>,
    ): MemberExit {
        val written = exits.write(hand.exit, hand.exit.copy(withdrawal = null), actorId)
        record(action, actorId, hand.member, written, facts)
        return written
    }

    private fun record(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        exit: MemberExit,
        facts: Map<String, Any>,
    ) {
        auditService.record(
            MemberAuditCommands.success(action, actorId, member, exitAuditFacts(exit) + facts),
        )
    }
}
