package com.finaxis.platform.lifecycle.adapter.inbound.outbox

import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.lifecycle.adapter.outbound.jobrunr.BuildDailyBalanceJobRequest
import com.finaxis.platform.lifecycle.adapter.outbound.jobrunr.DayLeftJobRequest
import com.finaxis.platform.lifecycle.application.ApplicationInviteJobRequest
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapJobRequest
import com.finaxis.platform.lifecycle.application.KeycloakInvitationResendJobRequest
import com.finaxis.platform.lifecycle.application.KeycloakUserProvisioningJobRequest
import com.finaxis.platform.lifecycle.domain.ApplicationInviteRequested
import com.finaxis.platform.lifecycle.domain.BusinessDateLeft
import com.finaxis.platform.lifecycle.domain.InvitationEmailRequested
import com.finaxis.platform.lifecycle.domain.KeycloakProvisioningRequested
import com.finaxis.platform.lifecycle.domain.MembershipActivated
import com.finaxis.platform.lifecycle.domain.OrganisationActivated
import com.finaxis.platform.notifications.WelcomeEmails
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/**
 * What happens after a lifecycle transaction commits. Every effect here calls another system or is
 * slow, so each handler only queues one JobRunr job (ADR 0063, decision 3). The outbox delivers at
 * least once: a job's id comes from the event, so a repeated delivery queues nothing new.
 *
 * A handler's id is stored in each outbox record and finds the handler again on dispatch. Renaming
 * one strands the records already waiting, unless the old id stays as an alias.
 */
@Component
@ImportRuntimeHints(LifecycleOutboxHints::class)
class LifecycleOutboxHandlers(
    private val jobs: JobRequestScheduler,
    private val welcomeEmails: WelcomeEmails,
    private val dayLeftTasks: List<DayLeftTask>,
) {
    /** Creates and approves the tenant's first administrator. */
    @OutboxHandler(id = "lifecycle.bootstrap-administrator")
    fun bootstrapAdministrator(event: OrganisationActivated) {
        jobs.enqueue(
            deterministicJobId("${event.organisationId}:BOOTSTRAP"),
            InitialAdministratorBootstrapJobRequest(event.organisationId),
        )
    }

    /** Creates or finds the user's Keycloak account and links it. */
    @OutboxHandler(id = "lifecycle.provision-keycloak-user")
    fun provisionKeycloakUser(event: KeycloakProvisioningRequested) {
        jobs.enqueue(
            deterministicJobId(event.dispatchKey),
            KeycloakUserProvisioningJobRequest(
                organisationId = event.organisationId,
                membershipId = event.membershipId,
                userId = event.userId,
                dispatchKey = event.dispatchKey,
                actorId = event.actorId,
                generation = event.generation,
            ),
        )
    }

    /** Has Keycloak send the invitation email: one job for each numbered request. */
    @OutboxHandler(id = "lifecycle.send-keycloak-invitation")
    fun sendKeycloakInvitation(event: InvitationEmailRequested) {
        jobs.enqueue(
            deterministicJobId("${event.dispatchKey}:resend:${event.attempt}"),
            KeycloakInvitationResendJobRequest(
                organisationId = event.organisationId,
                userId = event.userId,
                dispatchKey = event.dispatchKey,
                attempt = event.attempt,
            ),
        )
    }

    /** Sends the organisation's own invitation email. */
    @OutboxHandler(id = "lifecycle.send-application-invite")
    fun sendApplicationInvite(event: ApplicationInviteRequested) {
        jobs.enqueue(
            deterministicJobId(event.dispatchKey),
            ApplicationInviteJobRequest(
                organisationId = event.organisationId,
                membershipId = event.membershipId,
                userId = event.userId,
                dispatchKey = event.dispatchKey,
                generation = event.generation,
            ),
        )
    }

    /**
     * Settles accounting's derived balances for the day left behind, and has each module do its
     * own work for that day, a job each. The work is long, and a job keeps it off the business
     * date's row, which every posting reads.
     */
    @OutboxHandler(id = "lifecycle.build-daily-balances")
    fun settleDayLeft(event: BusinessDateLeft) {
        jobs.enqueue(
            deterministicJobId("daily-balance:${event.organisationId}:${event.businessDate}"),
            BuildDailyBalanceJobRequest(event.organisationId, event.businessDate),
        )
        dayLeftTasks.forEach {
            jobs.enqueue(
                deterministicJobId("${it.name}:${event.organisationId}:${event.businessDate}"),
                DayLeftJobRequest(it.name, event.organisationId, event.businessDate),
            )
        }
    }

    /** Welcomes the member by email. */
    @OutboxHandler(id = "lifecycle.welcome-member")
    fun welcomeMember(event: MembershipActivated) {
        welcomeEmails.schedule(
            organisationId = event.organisationId,
            membershipId = event.membershipId,
            userId = event.userId,
            activatedAt = event.occurredAt,
        )
    }
}
