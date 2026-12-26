package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AppropriationAggregate
import com.finaxis.platform.accounting.domain.AppropriationLifecycle
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.AppropriationTransition
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Moves an appropriation through its lifecycle (#524): the legality of the move, the
 * compare-and-set of the header with the state it moves to, and the transition-log row, in the
 * caller's transaction and under the caller's lock.
 */
@Component
class AppropriationMover(
    private val appropriations: SurplusAppropriationStore,
    private val transitions: TransitionExecutor,
) {
    /**
     * Writes [appropriation]'s header, refusing a lost race as stale and a second posted
     * appropriation of one year as already existing.
     */
    fun write(
        appropriation: SurplusAppropriation,
        actorId: UUID,
    ) {
        val written =
            try {
                appropriations.update(appropriation, actorId)
            } catch (ex: DuplicateKeyException) {
                throw alreadyAppropriated(ex)
            }
        if (!written) {
            throw ConflictException(
                code = PostingErrorCodes.APPROPRIATION_STALE,
                safeDetail = "The appropriation changed while it was being changed.",
            )
        }
    }

    /**
     * Moves [appropriation] through [transition], writing [next]'s header and recording the log
     * row, and returns the appropriation as it now stands.
     */
    fun move(
        context: AccountingContext,
        appropriation: SurplusAppropriation,
        transition: AppropriationTransition,
        reason: String?,
        next: (SurplusAppropriation) -> SurplusAppropriation,
    ): SurplusAppropriation {
        requireTransition(appropriation.status, transition)
        write(next(appropriation), context.actorId)
        transitions.execute(
            TransitionExecution(
                aggregate = AppropriationAggregate(appropriation.id, appropriation.status),
                graph = AppropriationLifecycle.GRAPH,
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
        return checkNotNull(appropriations.find(context.organisationId, appropriation.id)) {
            "a locked appropriation is found"
        }
    }

    private companion object {
        const val ACTOR_TYPE_USER = "USER"
        const val ORGANISATION_ID = "organisationId"
    }
}

/** The refusal of a second posted appropriation for one year. */
internal fun alreadyAppropriated(cause: Throwable? = null) =
    ConflictException(
        code = PostingErrorCodes.APPROPRIATION_EXISTS,
        safeDetail = "The year already has a posted surplus appropriation.",
        cause = cause,
    )

/** Refuses [transition] from [status] when the lifecycle graph does not allow it. */
internal fun requireTransition(
    status: AppropriationStatus,
    transition: AppropriationTransition,
) {
    try {
        AppropriationLifecycle.GRAPH.requireDefinition(status, transition)
    } catch (ex: TransitionException) {
        throw ConflictException(
            code = PostingErrorCodes.APPROPRIATION_TRANSITION_NOT_ALLOWED,
            safeDetail = "An appropriation in $status cannot undergo ${transition.name}.",
            cause = ex,
        )
    }
}

/** Refuses an act on an appropriation that changed since the caller read it, if they said which. */
internal fun SurplusAppropriation.requireAsRead(expectedRowVersion: Long?) {
    if (expectedRowVersion != null && rowVersion != expectedRowVersion) {
        throw ConflictException(
            code = PostingErrorCodes.APPROPRIATION_STALE,
            safeDetail = "The appropriation changed since it was read.",
        )
    }
}
