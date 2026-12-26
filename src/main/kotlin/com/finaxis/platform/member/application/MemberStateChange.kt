package com.finaxis.platform.member.application

import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.member.domain.MemberAggregate
import com.finaxis.platform.member.domain.MemberLifecycle
import com.finaxis.platform.member.domain.MemberTransition
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * One transition of a locked member. [desired] carries the status columns to write (the status
 * itself comes from the graph); [event] names the message to send, when there is one. [reason]
 * is why, for an act that states one: it becomes `status_reason` and the history entry's reason.
 */
data class MemberMove(
    val transition: MemberTransition,
    val desired: MemberRecord,
    val event: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val reason: String? = null,
    /** Where the change log rows go, when not the module's own: an approval's names it. */
    val changeLog: MemberChangeRecorder? = null,
) {
    override fun toString(): String = "MemberMove(transition=$transition)"
}

/**
 * Drives one edge of the member state machine: the status write, the transition-log row, the
 * change-log row and the message, in the caller's transaction and under its member row lock. The
 * caller writes the audit row. A reason is never put in the log row itself (ADR 0062 P11).
 */
@Component
class MemberStateChange(
    private val executor: TransitionExecutor,
    private val members: MemberStatusStore,
    private val changes: MemberChangeRecorder,
    private val messaging: MemberMessaging,
) {
    /** The member after [move], at its new version. */
    fun apply(
        actorId: UUID,
        before: MemberRecord,
        move: MemberMove,
    ): MemberRecord {
        var saved = before
        executor.execute(
            TransitionExecution(
                aggregate = MemberAggregate(before.id, before.status),
                transition = move.transition,
                graph = MemberLifecycle.GRAPH,
                command =
                    TransitionCommand(
                        reason = move.reason,
                        metadata =
                            mapOf(
                                "organisationId" to before.organisationId.toString(),
                                "branchId" to before.homeBranchId.toString(),
                            ) + move.metadata,
                    ),
                actor = TransitionActor(type = "USER", id = actorId.toString()),
                persist = { aggregate ->
                    saved =
                        members.changeStatus(
                            before,
                            move.desired.copy(
                                status = aggregate.state,
                                statusReason = move.reason ?: move.desired.statusReason,
                            ),
                            actorId,
                        )
                    aggregate
                },
            ),
        )
        (move.changeLog ?: changes).statusChanged(actorId, before, saved)
        move.event?.let { event ->
            messaging.request(
                MemberMessage(
                    organisationId = saved.organisationId,
                    eventCode = event,
                    recipientKind = RecipientKind.MEMBER,
                    recipientId = saved.id,
                    dedupeKey = "$event:${saved.id}:${saved.rowVersion}",
                ),
            )
        }
        return saved
    }
}
