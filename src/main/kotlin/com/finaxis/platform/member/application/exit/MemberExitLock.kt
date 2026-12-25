package com.finaxis.platform.member.application.exit

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.MemberApplicationLock
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberExitStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** An act on one exit, naming the **exit's** version the caller read. */
data class MemberExitActCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val exitId: UUID,
    val rowVersion: Long,
)

/** A locked member and its locked exit. */
data class ExitInHand(
    val member: MemberRecord,
    val exit: MemberExit,
)

/**
 * What every act on an exit holds first: the member row, then the exit row, both at the home branch
 * the permission is held at (ADR 0030 point 6).
 */
@Component
class MemberExitLock(
    private val members: MemberApplicationLock,
    private val exits: MemberExitStore,
) {
    /** Locks both, refusing an exit that is over or was written since it was read. */
    fun lock(
        command: MemberExitActCommand,
        visibility: MemberBranchVisibility,
    ): ExitInHand {
        val member = members.lock(command.actor, visibility, command.memberId)
        val exit =
            exits.lock(command.actor.organisationId, member.id, command.exitId)
                ?: throw ResourceNotFoundException()
        requireUnchanged(exit, command.rowVersion)
        return ExitInHand(member, exit)
    }

    /** Refuses an exit that is over or has moved on. */
    fun requireUnchanged(
        exit: MemberExit,
        rowVersion: Long,
    ) {
        val refusal =
            when {
                exit.status != MemberExitStatus.REQUESTED -> {
                    MemberErrors.EXIT_NOT_PENDING to "The exit is no longer open."
                }

                exit.rowVersion != rowVersion -> {
                    MemberErrors.EXIT_STALE to "The exit was written since it was read."
                }

                else -> {
                    null
                }
            }
        refusal?.let { (code, detail) -> throw ConflictException(code = code, safeDetail = detail) }
    }

    /** A refused act on [hand], recorded in a transaction of its own. */
    fun deny(
        action: String,
        actorId: UUID,
        hand: ExitInHand,
        code: String,
        detail: String,
    ): Nothing {
        members.deny(action, actorId, hand.member, code, exitAuditFacts(hand.exit))
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
