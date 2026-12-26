package com.finaxis.platform.member.application.exit

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberMove
import com.finaxis.platform.member.application.MemberStateChange
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberTransition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Completes an exit (ADR 0062 D11, W5): `member_exit.approve` at the home branch, by someone who
 * neither recorded the exit nor its evidence while the tenant's switch is on (ADR 0066). The
 * notice has ended, the evidence is held, nothing waits for a second person and every product has
 * cleared. Each product then settles, and the member is `EXITED`.
 *
 * Locks are taken in the order member row, exit row, business date, then whatever the products
 * take, in the order of their codes. A product may post, so the caller's transaction is
 * `SERIALIZABLE` and one failure rolls all of it back.
 */
@Service
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
class MemberExitCompletionService(
    private val guard: MemberPermissionGuard,
    private val locks: MemberExitLock,
    private val exits: MemberExitStore,
    private val businessDates: MemberBusinessDateLookup,
    private val readiness: MemberExitReadiness,
    private val clearances: MemberExitClearances,
    private val secondPerson: MemberExitSecondPerson,
    private val stateChange: MemberStateChange,
    private val aftermath: MemberExitAftermath,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /** The completed exit; [command] names the exit's version the caller read. */
    @Transactional
    fun complete(command: MemberExitActCommand): MemberExit {
        val actor = command.actor
        val hand =
            locks.lock(
                command,
                guard.mutationBranchVisibility(
                    actor.actorId,
                    actor.organisationId,
                    MemberPermissions.EXIT_APPROVE,
                ),
            )
        val self = selfCompletion(actor.actorId, hand)
        val today =
            businessDates.lockCurrentBusinessDate(actor.organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The society has no business date.",
                )
        requireCompletable(hand.exit, today)
        val clearance = requireCleared(hand)
        clearances.settle(readiness.facts(hand.exit, hand.member.homeBranchId), actor.actorId)
        return finish(actor.actorId, hand, today, clearance, self)
    }

    private fun selfCompletion(
        actorId: UUID,
        hand: ExitInHand,
    ): Map<String, Any> {
        if (actorId !in readiness.makers(hand.member, hand.exit)) return emptyMap()
        if (secondPerson.requiredForCompletionBy(hand.member.organisationId)) {
            locks.deny(
                MemberAuditActions.EXIT_COMPLETE,
                actorId,
                hand,
                MemberErrors.EXIT_CHECKER_IS_REQUESTER,
                "An exit is completed by someone who did not record it or its evidence.",
            )
        }
        return mapOf(MemberAuditCommands.SELF_APPROVED to true)
    }

    private fun requireCompletable(
        exit: MemberExit,
        today: LocalDate,
    ) {
        val refusal =
            when {
                today < exit.effectiveOn -> {
                    MemberErrors.EXIT_NOTICE_NOT_ENDED to "The notice period has not ended."
                }

                exit.withdrawalPending -> {
                    MemberErrors.EXIT_WITHDRAWAL_PENDING to
                        "The waiting cancellation is decided first."
                }

                readiness.statusChangePending(exit) -> {
                    MemberErrors.STATUS_REQUEST_PENDING to
                        "The member's pending status change is decided first."
                }

                readiness.memberChangePending(exit) -> {
                    MemberErrors.CHANGE_PENDING to
                        "The pending change to the member is decided first."
                }

                readiness.missingEvidence(exit).isNotEmpty() -> {
                    MemberErrors.EXIT_EVIDENCE_MISSING to
                        "The exit still needs: " +
                        readiness.missingEvidence(exit).joinToString { it.name } + "."
                }

                else -> {
                    null
                }
            }
        refusal?.let { (code, detail) -> throw ConflictException(code = code, safeDetail = detail) }
    }

    /** What every product said, refusing with each blocking product's codes. */
    private fun requireCleared(hand: ExitInHand): List<ProductClearance> {
        val asked = readiness.clearance(hand.exit, hand.member.homeBranchId)
        val blocked = asked.filterNot { it.cleared }
        if (blocked.isNotEmpty()) {
            val codes =
                blocked.joinToString("; ") { "${it.product}: ${it.reasons.joinToString()}" }
            throw ConflictException(
                code = MemberErrors.EXIT_NOT_CLEARED,
                safeDetail = "The member is not cleared to leave ($codes).",
            )
        }
        return asked
    }

    private fun finish(
        actorId: UUID,
        hand: ExitInHand,
        today: LocalDate,
        clearance: List<ProductClearance>,
        self: Map<String, Any>,
    ): MemberExit {
        val changed =
            stateChange.apply(
                actorId,
                hand.member,
                MemberMove(
                    transition = MemberTransition.COMPLETE_EXIT,
                    desired = hand.member.copy(exitedOn = today),
                    // A dead member is sent nothing.
                    event =
                        MemberEvents.EXITED.takeIf { hand.exit.kind != MemberExitKind.DECEASED },
                ),
            )
        val written =
            exits.write(
                hand.exit,
                hand.exit.copy(
                    status = MemberExitStatus.COMPLETED,
                    clearance = clearance,
                    decidedBy = actorId,
                    decidedAt = clock.instant(),
                ),
                actorId,
            )
        aftermath.apply(actorId, changed, written)
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.EXIT_COMPLETE,
                actorId,
                changed,
                exitAuditFacts(written) + self,
            ),
        )
        return written
    }
}
