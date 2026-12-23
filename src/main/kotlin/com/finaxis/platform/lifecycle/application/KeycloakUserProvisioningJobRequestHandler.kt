package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningException
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningGateway
import com.finaxis.platform.lifecycle.application.port.outbound.KeycloakUserProvisioningRequest
import com.finaxis.platform.lifecycle.application.port.outbound.KeycloakUserRef
import com.finaxis.platform.lifecycle.application.port.outbound.MembershipProvisioningSnapshot
import com.finaxis.platform.lifecycle.application.port.outbound.UserProvisioningStore
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleState
import com.finaxis.platform.lifecycle.domain.UserLifecycleState
import com.finaxis.platform.lifecycle.domain.UserLifecycleTransition
import org.jobrunr.JobRunrException
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component

/** Processes durable Keycloak user provisioning jobs emitted by invitation approval. */
@Component
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class KeycloakUserProvisioningJobRequestHandler(
    private val gateway: IdentityProvisioningGateway,
    private val store: UserProvisioningStore,
    private val lifecycleService: FoundationLifecycleService,
    private val dispatchOutcomeAuditor: DispatchOutcomeAuditor,
    private val bootstrapService: InitialAdministratorBootstrapService,
    private val failureRecorder: InitialAdministratorBootstrapFailureRecorder,
    private val membershipActivation: ProvisionedMembershipActivation,
    private val completion: KeycloakProvisioningCompletion,
    @Value($$"""${finaxis.keycloak.admin.realm:finaxis}""") private val realm: String = "finaxis",
) : JobRequestHandler<KeycloakUserProvisioningJobRequest> {
    /**
     * Runs Keycloak provisioning idempotently and advances the local user and membership FSMs.
     * A job of an earlier life of a re-invited membership (its generation is not the membership's
     * current one) is cancelled without provisioning or activating anything, wherever it is found:
     * on entry, or after the Keycloak call if the re-invitation landed while it ran (ADR 0037).
     * Each step can run again: the account is found before it is created, and the link and both
     * state changes are skipped when done. The invitation email is a job of its own (ADR 0063,
     * decision 11), so a mail failure neither holds back the activation nor repeats these steps.
     * A failure the handler records leaves as a [SanitisedJobFailureException] carrying the closed
     * code; any other failure (a type not caught below, or one on the already-succeeded branch) is
     * logged without its message and sanitised the same way, without being recorded, so JobRunr
     * never receives an original message.
     */
    @Suppress("TooGenericExceptionCaught") // every failure, whatever its type, is sanitised
    override fun run(jobRequest: KeycloakUserProvisioningJobRequest) {
        try {
            provision(jobRequest)
        } catch (ex: Exception) {
            // Already sanitised, or a do-not-retry JobRunrException (wrapping it would make it
            // retryable): propagate unchanged; anything else is logged and sanitised.
            throw when (ex) {
                is SanitisedJobFailureException, is JobRunrException -> {
                    ex
                }

                else -> {
                    SanitisedJobFailureException.logged(
                        ex,
                        "Keycloak provisioning job ${jobRequest.dispatchKey}",
                    )
                }
            }
        }
    }

    private fun provision(jobRequest: KeycloakUserProvisioningJobRequest) {
        val membership =
            store.membershipSnapshot(jobRequest.organisationId, jobRequest.membershipId)
        when {
            membership != null && membership.generation != jobRequest.generation -> {
                cancelStale(jobRequest)
            }

            cancelIfRevoked(jobRequest, membership?.status) -> {}

            store.dispatchStatus(jobRequest.dispatchKey) == SUCCEEDED -> {
                bootstrapService.completeBootstrapIfCorrelated(
                    jobRequest.organisationId,
                    jobRequest.userId,
                )
            }

            else -> {
                provisionIdentity(jobRequest, membership)
            }
        }
    }

    private fun provisionIdentity(
        jobRequest: KeycloakUserProvisioningJobRequest,
        snapshot: MembershipProvisioningSnapshot?,
    ) {
        try {
            val membership = checkNotNull(snapshot) { "Membership not found for provisioning." }
            val keycloakUser = linkKeycloakUser(jobRequest, membership)
            inviteUserIfNeeded(jobRequest)
            val activated =
                membershipActivation.activate(
                    jobRequest.organisationId,
                    jobRequest.membershipId,
                    jobRequest.generation,
                )
            if (activated == ProvisionedActivation.STALE) {
                cancelStale(jobRequest)
            } else {
                completeProvisioning(jobRequest, membership, keycloakUser.subject)
            }
        } catch (ex: IdentityProvisioningException) {
            recordFailure(jobRequest, ex)
        } catch (ex: ConflictException) {
            recordFailure(jobRequest, ex)
        } catch (ex: ResourceNotFoundException) {
            recordFailure(jobRequest, ex)
        } catch (ex: IllegalArgumentException) {
            recordFailure(jobRequest, ex)
        } catch (ex: IllegalStateException) {
            recordFailure(jobRequest, ex)
        } catch (ex: DataAccessException) {
            recordFailure(jobRequest, ex)
        }
    }

    private fun linkKeycloakUser(
        jobRequest: KeycloakUserProvisioningJobRequest,
        membership: MembershipProvisioningSnapshot,
    ): KeycloakUserRef {
        val keycloakUser =
            gateway.findOrCreateUser(
                KeycloakUserProvisioningRequest(
                    email = membership.email,
                    username = membership.username,
                    displayName = membership.displayName,
                ),
            )
        val linked =
            store.linkKeycloakIdentity(
                userId = jobRequest.userId,
                subject = keycloakUser.subject,
                realm = realm,
                actorId = jobRequest.actorId,
            )
        if (!linked) {
            throw IdentityProvisioningException(
                IntegrationFailureKind.REJECTED,
                "The Keycloak account is linked to another user.",
            )
        }
        return keycloakUser
    }

    private fun completeProvisioning(
        jobRequest: KeycloakUserProvisioningJobRequest,
        membership: MembershipProvisioningSnapshot,
        subject: String,
    ) {
        bootstrapService.completeBootstrapIfCorrelated(
            jobRequest.organisationId,
            jobRequest.userId,
        )
        completion.complete(jobRequest, subject, membership.sendKeycloakInvite)
    }

    private fun recordFailure(
        jobRequest: KeycloakUserProvisioningJobRequest,
        ex: RuntimeException,
    ): Nothing {
        dispatchOutcomeAuditor.recordAttemptFailure(
            DispatchReference(
                dispatchKey = jobRequest.dispatchKey,
                externalSystemRef = KEYCLOAK,
                action = KEYCLOAK_PROVISIONING_ACTION,
                organisationId = jobRequest.organisationId,
                userId = jobRequest.userId,
                actorId = jobRequest.actorId,
            ),
            ex,
        )
        // Only the bootstrap administrator's own job can fail the bootstrap, as only its success
        // can complete it: another invitee's failure belongs to that user's dispatch alone.
        if (bootstrapService.isInitialAdministrator(jobRequest.organisationId, jobRequest.userId)) {
            failureRecorder.recordFailure(jobRequest.organisationId, ex)
            // JobRunr logs and stores what it is given with its message and causes; give it only
            // the closed code, so retries and backoff are unchanged but no email or SQL text
            // reaches it. The recorder has logged the failure (message-free).
            throw SanitisedJobFailureException.forFailure(ex)
        }
        // Nothing is recorded for another invitee, so no recorder line exists: log a
        // message-free WARN here so an operator still finds the class names and frames.
        throw SanitisedJobFailureException.logged(
            ex,
            "Keycloak provisioning job ${jobRequest.dispatchKey}",
        )
    }

    /**
     * Ends the job when its membership was revoked while it was queued (#274): there is no member
     * to provision, and failing would have JobRunr retry a job that can never succeed. The dispatch
     * is left FAILED with its reason, so the invitation status shows what happened, unless it had
     * already succeeded.
     */
    private fun cancelIfRevoked(
        jobRequest: KeycloakUserProvisioningJobRequest,
        status: MembershipLifecycleState?,
    ): Boolean {
        if (status != MembershipLifecycleState.REVOKED) return false
        // A dispatch that already succeeded stays so: the invitation did go out, and a redelivered
        // job must not rewrite that as a failure. The cancellation is audited with the state
        // change, like every other dispatch outcome.
        if (store.dispatchStatus(jobRequest.dispatchKey) != SUCCEEDED) {
            dispatchOutcomeAuditor.recordFailure(
                dispatchKey = jobRequest.dispatchKey,
                externalSystemRef = KEYCLOAK,
                actorId = jobRequest.actorId,
                tenantId = jobRequest.organisationId,
                action = KEYCLOAK_PROVISIONING_ACTION,
                resourceId = jobRequest.userId.toString(),
                subjectUserId = jobRequest.userId,
                reason = "MembershipRevoked",
                detail = "CANCELLED:MembershipRevoked",
                metadata = mapOf("dispatchKey" to jobRequest.dispatchKey),
            )
        }
        return true
    }

    /**
     * Ends a job whose membership was revoked and invited again since it was queued. A job from
     * the first life must neither provision for the second nor activate its row (that would bypass
     * the new checker), and failing would have JobRunr retry a job that can never be right. The
     * new invitation has its own dispatch and job. A dispatch still PENDING is left FAILED with its
     * reason, audited with the state change; one that already succeeded or failed is left as is.
     */
    private fun cancelStale(jobRequest: KeycloakUserProvisioningJobRequest) {
        if (store.dispatchStatus(jobRequest.dispatchKey) != PENDING) return
        dispatchOutcomeAuditor.recordFailure(
            dispatchKey = jobRequest.dispatchKey,
            externalSystemRef = KEYCLOAK,
            actorId = jobRequest.actorId,
            tenantId = jobRequest.organisationId,
            action = KEYCLOAK_PROVISIONING_ACTION,
            resourceId = jobRequest.userId.toString(),
            subjectUserId = jobRequest.userId,
            reason = "MembershipReinvited",
            detail = "CANCELLED:MembershipReinvited",
            metadata = mapOf("dispatchKey" to jobRequest.dispatchKey),
        )
    }

    private fun inviteUserIfNeeded(jobRequest: KeycloakUserProvisioningJobRequest) {
        when (store.userStatus(jobRequest.userId)) {
            UserLifecycleState.PROVISIONING_IDP -> {
                lifecycleService.transition(
                    UserTransitionCommand(
                        organisationId = jobRequest.organisationId,
                        userId = jobRequest.userId,
                        transition = UserLifecycleTransition.INVITE,
                    ),
                )
            }

            UserLifecycleState.INVITED,
            UserLifecycleState.ACTIVE,
            -> {}

            else -> {
                error("User is not waiting for Keycloak provisioning.")
            }
        }
    }

    private companion object {
        const val SUCCEEDED = "SUCCEEDED"
        const val PENDING = "PENDING"
    }
}
