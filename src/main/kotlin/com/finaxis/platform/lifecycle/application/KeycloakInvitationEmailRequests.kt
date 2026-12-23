package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.transitions.ExternalizedTransitionEvent
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.lifecycle.domain.UserLifecycleState
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.UUID

/**
 * Asks for an invited account's Keycloak invitation email, through the outbox. The first email and
 * every resend take this path and become one job each.
 */
@Component
class KeycloakInvitationEmailRequests(
    private val eventPublisher: TransitionEventPublisher,
    private val clock: Clock,
) {
    /** Publishes the request; [attempt] numbers the emails of one dispatch and names the job. */
    fun request(
        organisationId: UUID,
        userId: UUID,
        actorId: UUID,
        dispatchKey: String,
        attempt: Int,
    ) {
        eventPublisher.publish(
            ExternalizedTransitionEvent(
                target = TARGET,
                aggregateType = "USER_ACCOUNT",
                aggregateId = userId.toString(),
                transition = "INVITATION_RESEND_REQUESTED",
                fromState = UserLifecycleState.INVITED.name,
                toState = UserLifecycleState.INVITED.name,
                actor = TransitionActor("USER", actorId.toString()),
                occurredAt = clock.instant(),
                metadata =
                    mapOf(
                        "organisationId" to organisationId.toString(),
                        "userId" to userId.toString(),
                        "dispatchKey" to dispatchKey,
                        "attempt" to attempt.toString(),
                    ),
            ),
        )
    }

    private companion object {
        const val TARGET = "finaxis.lifecycle.user.invitation-resend-requested"
    }
}
