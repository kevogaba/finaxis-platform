package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.jobs.JobStepGuard
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.lifecycle.application.port.outbound.UserProvisioningStore
import com.finaxis.platform.notifications.application.port.outbound.email.EmailCategory
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryException
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.email.EmailMessage
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component

/** Sends the real organisation-invite email, at most once per JobRunr job. */
@Component
class ApplicationInviteJobRequestHandler(
    private val store: UserProvisioningStore,
    private val emailGateway: EmailGateway,
    private val jobStepGuard: JobStepGuard,
    private val dispatchOutcomeAuditor: DispatchOutcomeAuditor,
) : JobRequestHandler<ApplicationInviteJobRequest> {
    /**
     * Resolves the membership and organisation, sends the organisation-invite email at most once
     * per job, and records the outcome. A failure is rethrown with its kind, which decides whether
     * the job runs again: a refused address does not, everything else does. A job of an earlier
     * life of a re-invited membership (its generation is not the membership's current one) sends
     * nothing and ends (ADR 0037).
     *
     * @param jobRequest the application-invite job details
     */
    override fun run(jobRequest: ApplicationInviteJobRequest) {
        if (store.dispatchStatus(jobRequest.dispatchKey) == SUCCEEDED) return
        try {
            val snapshot =
                checkNotNull(
                    store.membershipSnapshot(jobRequest.organisationId, jobRequest.membershipId),
                ) { "Membership not found for application invite." }
            if (snapshot.generation != jobRequest.generation) {
                cancelStale(jobRequest)
                return
            }
            val organisationName =
                checkNotNull(store.organisationDisplayName(jobRequest.organisationId)) {
                    "Organisation not found for application invite."
                }
            jobStepGuard.runOnce("send-application-invite-email") {
                emailGateway.send(
                    EmailMessage(
                        category = EmailCategory.ORGANISATION_INVITE,
                        recipientEmail = jobRequest.email,
                        recipientDisplayName = snapshot.displayName,
                        organisationDisplayName = organisationName,
                    ),
                )
            }
            dispatchOutcomeAuditor.recordSuccess(
                dispatchKey = jobRequest.dispatchKey,
                dispatchRef = APPLICATION_INVITE,
                externalSystemRef = APPLICATION_INVITE,
                actorId = SystemActor.ID,
                tenantId = jobRequest.organisationId,
                action = APPLICATION_INVITE_ACTION,
                resourceId = jobRequest.userId.toString(),
                subjectUserId = jobRequest.userId,
                metadata = mapOf("dispatchKey" to jobRequest.dispatchKey),
            )
        } catch (ex: IllegalStateException) {
            recordFailure(jobRequest, ex)
        } catch (ex: DataAccessException) {
            recordFailure(jobRequest, ex)
        } catch (ex: EmailDeliveryException) {
            recordFailure(jobRequest, ex)
        }
    }

    /**
     * Ends a job whose membership was revoked and invited again since it was queued. The new
     * invitation has its own dispatch and job, so this one has nothing to send. A dispatch still
     * PENDING is left FAILED with its reason, audited with the state change; one that already
     * succeeded or failed is left as it is.
     */
    private fun cancelStale(jobRequest: ApplicationInviteJobRequest) {
        if (store.dispatchStatus(jobRequest.dispatchKey) != PENDING) return
        dispatchOutcomeAuditor.recordFailure(
            dispatchKey = jobRequest.dispatchKey,
            externalSystemRef = APPLICATION_INVITE,
            actorId = SystemActor.ID,
            tenantId = jobRequest.organisationId,
            action = APPLICATION_INVITE_ACTION,
            resourceId = jobRequest.userId.toString(),
            subjectUserId = jobRequest.userId,
            reason = "MembershipReinvited",
            detail = "CANCELLED:MembershipReinvited",
            metadata = mapOf("dispatchKey" to jobRequest.dispatchKey),
        )
    }

    private fun recordFailure(
        jobRequest: ApplicationInviteJobRequest,
        ex: RuntimeException,
    ): Nothing {
        dispatchOutcomeAuditor.recordAttemptFailure(
            DispatchReference(
                dispatchKey = jobRequest.dispatchKey,
                externalSystemRef = APPLICATION_INVITE,
                action = APPLICATION_INVITE_ACTION,
                organisationId = jobRequest.organisationId,
                userId = jobRequest.userId,
                actorId = SystemActor.ID,
            ),
            ex,
        )
        throw SanitisedJobFailureException.logged(
            ex,
            "Application invite job ${jobRequest.dispatchKey}",
            ex.toAuditFailureReason(),
        )
    }

    private companion object {
        const val SUCCEEDED = "SUCCEEDED"
        const val PENDING = "PENDING"
        const val APPLICATION_INVITE = "APPLICATION_INVITE"
        const val APPLICATION_INVITE_ACTION = "user.application_invite"
    }
}
