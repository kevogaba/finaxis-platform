package com.finaxis.platform.architecture.fixtures.accountingweb.dto

/** Non-compliant: a request that lets the caller choose the reconciliation tolerance. */
data class ToleranceRequest(
    val toleranceAmount: String,
)

/** Non-compliant: a request that lets the caller name the actor. */
data class ActorRequest(
    val actorId: String,
)

/** Non-compliant: a request that lets the caller name the organisation. */
data class OrganisationRequest(
    val organisationId: String,
)

/** Non-compliant: a request that lets the caller name the requester. */
data class RequestedByRequest(
    val requestedBy: String,
)

/** Non-compliant: a request that lets the caller name the decider. */
data class DecidedByRequest(
    val decidedBy: String,
)

/** Compliant: a request that carries only what the caller may choose. */
data class CompliantRequest(
    val code: String,
    val reason: String?,
)

/** Compliant: a response may name who requested and who decided; only input is constrained. */
data class RequesterResponse(
    val requestedBy: String,
    val decidedBy: String?,
)
