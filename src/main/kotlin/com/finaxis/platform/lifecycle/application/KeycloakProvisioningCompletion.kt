package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.lifecycle.domain.InvitationEmailRequested
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * Ends a successful Keycloak provisioning: the dispatch is SUCCEEDED, the outcome is audited and
 * the invitation email is requested, all in one transaction, so a crash can neither lose the email
 * nor ask for it twice (ADR 0063, decision 11).
 */
@Component
class KeycloakProvisioningCompletion(
    private val dispatchOutcomeAuditor: DispatchOutcomeAuditor,
    private val eventPublisher: TransitionEventPublisher,
) {
    /**
     * Records the success of [jobRequest], which gave the user the Keycloak [subject], and asks for
     * the invitation email when [sendInvitation].
     */
    @Transactional
    fun complete(
        jobRequest: KeycloakUserProvisioningJobRequest,
        subject: String,
        sendInvitation: Boolean,
    ) {
        dispatchOutcomeAuditor.recordSuccess(
            dispatchKey = jobRequest.dispatchKey,
            dispatchRef = subject,
            externalSystemRef = KEYCLOAK,
            actorId = jobRequest.actorId,
            tenantId = jobRequest.organisationId,
            action = KEYCLOAK_PROVISIONING_ACTION,
            resourceId = jobRequest.userId.toString(),
            subjectUserId = jobRequest.userId,
            metadata = mapOf("dispatchKey" to jobRequest.dispatchKey),
        )
        if (sendInvitation) {
            eventPublisher.publish(
                InvitationEmailRequested(
                    organisationId = jobRequest.organisationId,
                    userId = jobRequest.userId,
                    dispatchKey = jobRequest.dispatchKey,
                    attempt = FIRST_EMAIL,
                ),
            )
        }
    }

    private companion object {
        /** A resend is numbered by the attempts, which are at least 1 once it succeeded. */
        const val FIRST_EMAIL = 0
    }
}

/** The external system name in the audit rows of Keycloak jobs. */
internal const val KEYCLOAK = "KEYCLOAK"

/** The audit action of a Keycloak provisioning attempt. */
internal const val KEYCLOAK_PROVISIONING_ACTION = "user.keycloak_provisioning"
