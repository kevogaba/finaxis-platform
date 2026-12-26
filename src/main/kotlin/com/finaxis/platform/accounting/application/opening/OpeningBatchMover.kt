package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningBatchAggregate
import com.finaxis.platform.accounting.domain.OpeningBatchLifecycle
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.OpeningBatchTransition
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Moves an opening batch through its lifecycle (#520, ADR 0061 W3): the legality of the move, the
 * compare-and-set of the header with the state it moves to, and the transition-log row, in the
 * caller's transaction and under the caller's lock. Shared by the maker's and the checker's
 * services so the three writes cannot drift apart.
 */
@Component
class OpeningBatchMover(
    private val batches: OpeningBatchStore,
    private val transitions: TransitionExecutor,
) {
    /**
     * Writes [batch]'s header. The compare-and-set on its row version refuses a lost race as a
     * stale batch, so a write is never silently overwritten.
     */
    fun write(
        batch: OpeningBatch,
        actorId: UUID,
    ) {
        if (!batches.update(batch, actorId)) {
            throw ConflictException(
                code = PostingErrorCodes.OPENING_BATCH_STALE,
                safeDetail = "The opening batch changed while it was being changed.",
            )
        }
    }

    /**
     * Moves [batch] through [transition], writing [next]'s header and recording the log row, and
     * returns the batch as it now stands. The move is refused before anything is written when the
     * graph does not allow it from the batch's status.
     */
    fun move(
        context: AccountingContext,
        batch: OpeningBatch,
        transition: OpeningBatchTransition,
        reason: String?,
        next: (OpeningBatch) -> OpeningBatch,
    ): OpeningBatch {
        requireTransition(batch.status, transition)
        write(next(batch), context.actorId)
        transitions.execute(
            TransitionExecution(
                aggregate = OpeningBatchAggregate(batch.id, batch.status),
                graph = OpeningBatchLifecycle.GRAPH,
                transition = transition,
                actor = TransitionActor(type = ACTOR_TYPE_USER, id = context.actorId.toString()),
                command =
                    TransitionCommand(
                        reason = reason,
                        metadata = mapOf(ORGANISATION_ID to context.organisationId.toString()),
                    ),
                persist = { it },
            ),
        )
        return checkNotNull(batches.find(context.organisationId, batch.id)) {
            "a locked batch is found"
        }
    }

    private companion object {
        const val ACTOR_TYPE_USER = "USER"
        const val ORGANISATION_ID = "organisationId"
    }
}

/**
 * Refuses [transition] from [status] when the lifecycle graph does not allow it (ADR 0061 W3).
 * The one refusal every opening act shares, so a batch in the wrong state gets the same answer
 * whichever act asked.
 */
internal fun requireTransition(
    status: OpeningBatchStatus,
    transition: OpeningBatchTransition,
) {
    try {
        OpeningBatchLifecycle.GRAPH.requireDefinition(status, transition)
    } catch (ex: TransitionException) {
        throw ConflictException(
            code = PostingErrorCodes.OPENING_BATCH_TRANSITION_NOT_ALLOWED,
            safeDetail = "An opening batch in $status cannot undergo ${transition.name}.",
            cause = ex,
        )
    }
}

/** Refuses an act on a batch that changed since the caller read it, when they said which one. */
internal fun OpeningBatch.requireAsRead(expectedRowVersion: Long?) {
    if (expectedRowVersion != null && rowVersion != expectedRowVersion) {
        throw ConflictException(
            code = PostingErrorCodes.OPENING_BATCH_STALE,
            safeDetail = "The opening batch changed since it was read.",
        )
    }
}
