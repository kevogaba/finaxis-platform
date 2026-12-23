package com.finaxis.platform.lifecycle.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import com.finaxis.platform.common.transitions.TransitionEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A tenant became active for the first time; its initial administrator is created next. */
data class OrganisationActivated(
    val organisationId: UUID,
) : OutboxEvent

/** An approved user needs a Keycloak account. */
data class KeycloakProvisioningRequested(
    val organisationId: UUID,
    val membershipId: UUID,
    val userId: UUID,
    /** The approver, on whose behalf the account is created. */
    val actorId: UUID,
    /** The dispatch this is, and the name of its one job. */
    val dispatchKey: String,
    /** The life of the membership the request belongs to (ADR 0037). */
    val generation: Int,
) : OutboxEvent

/** An approved member is to be told about the organisation by email. */
data class ApplicationInviteRequested(
    val organisationId: UUID,
    val membershipId: UUID,
    val userId: UUID,
    /** The dispatch this is, and the name of its one job. */
    val dispatchKey: String,
    /** The life of the membership the request belongs to (ADR 0037). */
    val generation: Int,
) : OutboxEvent

/** Keycloak is to send an invited account its invitation email, the first or a later one. */
data class InvitationEmailRequested(
    val organisationId: UUID,
    val userId: UUID,
    val dispatchKey: String,
    /** Numbers the emails of one dispatch, so each is one job. */
    val attempt: Int,
) : OutboxEvent

/**
 * A tenant's business date moved on from [businessDate], so no journal can be recorded against it
 * any more and accounting can settle that day's balances (ADR 0027).
 */
data class BusinessDateLeft(
    val organisationId: UUID,
    /** The date left behind, not the new one. */
    val businessDate: LocalDate,
) : OutboxEvent

/** An event about one membership, which ends what other modules cached about it. */
sealed interface MembershipEvent : TransitionEvent {
    /** The membership that changed. */
    val membershipId: UUID
}

/** A membership was approved; the member is welcomed by email. */
data class MembershipActivated(
    val organisationId: UUID,
    override val membershipId: UUID,
    val userId: UUID,
    /** Tells one activation of the membership from a later one. */
    val occurredAt: Instant,
) : MembershipEvent,
    OutboxEvent

/** A revoked membership was invited again (ADR 0037). In-process only. */
data class MembershipReinvited(
    override val membershipId: UUID,
) : MembershipEvent
