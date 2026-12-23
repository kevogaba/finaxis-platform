package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.common.integration.failureKind
import com.finaxis.platform.common.jobs.JobAttempts
import com.finaxis.platform.common.jobs.JobStepGuard
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningException
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningGateway
import com.finaxis.platform.lifecycle.application.port.outbound.UserProvisioningStore
import com.finaxis.platform.lifecycle.domain.UserLifecycleState
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.springframework.stereotype.Component

/**
 * Sends the Keycloak invitation email, the first one and every resend (#274), to the subject the
 * account is linked to. It creates and looks up nothing, so a deleted Keycloak account fails the
 * job for a person to look at instead of being replaced by an identity the platform cannot
 * authenticate. The account is checked again when the job runs, because the member may have signed
 * in since it was queued; an account that is no longer `INVITED` needs no email.
 *
 * The email is sent at most once per job, except that a lost answer is retried: a second email is
 * better than none. The first and the final failure are audited, because the dispatch that
 * provisioned the account has already succeeded and cannot show them.
 */
@Component
class KeycloakInvitationResendJobRequestHandler(
    private val gateway: IdentityProvisioningGateway,
    private val store: UserProvisioningStore,
    private val jobStepGuard: JobStepGuard,
    private val attempts: JobAttempts,
    private val auditService: AuditService,
) : JobRequestHandler<KeycloakInvitationResendJobRequest> {
    /** Emails the linked Keycloak account's required actions, if it is still invited. */
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: KeycloakInvitationResendJobRequest) {
        try {
            if (store.userStatus(jobRequest.userId) != UserLifecycleState.INVITED) return
            val subject =
                store.linkedKeycloakSubject(jobRequest.userId)
                    ?: throw IdentityProvisioningException(
                        IntegrationFailureKind.REJECTED,
                        "The account has no linked Keycloak identity.",
                    )
            jobStepGuard.runOnce(SEND_STEP) { gateway.sendRequiredActionsEmail(subject) }
        } catch (ex: Exception) {
            // A database outage may be the failure itself: its message must not replace this one.
            runCatching { auditFailure(jobRequest, ex) }
                .onFailure { SanitisedJobFailureException.logFailure(it, "Its audit row") }
            throw SanitisedJobFailureException.logged(
                ex,
                "Keycloak invitation email job ${jobRequest.dispatchKey}",
            )
        }
    }

    private fun auditFailure(
        jobRequest: KeycloakInvitationResendJobRequest,
        failure: Exception,
    ) {
        val attempt = attempts.current()
        val kind = failure.failureKind
        if (!attempt.isAudited(kind)) return
        auditService.recordExternalDispatch(
            actorId = SystemActor.ID,
            tenantId = jobRequest.organisationId,
            action = ACTION,
            outcome = AuditOutcome.FAILURE,
            externalSystemRef = KEYCLOAK,
            resourceType = "USER",
            resourceId = jobRequest.userId.toString(),
            reason = failure.toAuditFailureReason(),
            metadata =
                mapOf(
                    "dispatchKey" to jobRequest.dispatchKey,
                    "failureKind" to kind.name,
                    "retrying" to !attempt.endsWith(kind),
                ),
            subjectUserId = jobRequest.userId,
        )
    }

    private companion object {
        const val SEND_STEP = "send-keycloak-invitation-email"
        const val ACTION = "user.keycloak_invitation_email"
    }
}
