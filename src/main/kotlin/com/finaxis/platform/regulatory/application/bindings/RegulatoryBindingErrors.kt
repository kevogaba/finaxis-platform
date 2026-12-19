package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException

/**
 * The named refusals of the tenant regulatory binding (#512, ADR 0060 W2, Q5, Q6, D8). Each code is
 * stable so a client can act on it. Every detail is fixed text: no pack code, market, date, rate,
 * reason or identifier is ever named (ADR 0060 decision N). Each refusal is a property that builds
 * its exception, so a caller writes `RegulatoryBindingErrors.pendingExists`; a property, not a
 * function, keeps this object within detekt's function budget. Each access builds a new exception:
 * never hold one in a shared constant, since a thrown exception carries its own stack trace.
 */
object RegulatoryBindingErrors {
    /** The deployment does not serve the country of the tenant's draft. */
    const val MARKET_NOT_DEPLOYED = "regulatory.market_not_deployed"

    /** No pack has the code the binding names. */
    const val BINDING_PACK_NOT_FOUND = "regulatory.binding_pack_not_found"

    /** The named pack is retired, so it can no longer be bound. */
    const val BINDING_PACK_RETIRED = "regulatory.binding_pack_retired"

    /** The named pack belongs to a market other than the tenant's country. */
    const val BINDING_MARKET_MISMATCH = "regulatory.binding_market_mismatch"

    /** A tenant cannot be submitted or approved without a pending binding. */
    const val BINDING_REQUIRED = "regulatory.binding_required"

    /** An amend named a different pack, and the actor is not the pending binding's requester. */
    const val BINDING_PACK_CHANGE_NOT_REQUESTER = "regulatory.binding_pack_change_not_requester"

    /** The binding id names no binding of the tenant. */
    const val BINDING_NOT_FOUND = "regulatory.binding_not_found"

    /** The binding's status does not allow the requested transition. */
    const val BINDING_TRANSITION_NOT_ALLOWED = "regulatory.binding_transition_not_allowed"

    /** The binding changed since it was read (its conditional update matched no row). */
    const val BINDING_STALE = "regulatory.binding_stale"

    /** The tenant already has a pending binding (`uq_organisation_regulatory_binding_pending`). */
    const val BINDING_PENDING_EXISTS = "regulatory.binding_pending_exists"

    /** The window overlaps one in force (`ex_organisation_regulatory_binding_in_force`). */
    const val BINDING_DATES_OVERLAP = "regulatory.binding_dates_overlap"

    /** The checker of a binding request is the person who requested it. */
    const val BINDING_CHECKER_IS_REQUESTER = "regulatory.binding_checker_is_requester"

    /** A system actor tried to request, approve or reject a binding. */
    const val BINDING_SYSTEM_ACTOR = "regulatory.binding_system_actor"

    /** The target is the reserved platform organisation, which is never bound. */
    const val BINDING_PLATFORM_ORGANISATION = "regulatory.binding_platform_organisation"

    /** The organisation id names no tenant. */
    const val BINDING_TENANT_NOT_FOUND = "regulatory.binding_tenant_not_found"

    /** The tenant's status does not allow a binding act of this kind. */
    const val BINDING_TENANT_NOT_OPERATING = "regulatory.binding_tenant_not_operating"

    /** A change of a tenant that is already bound names no effective date. */
    const val BINDING_EFFECTIVE_FROM_REQUIRED = "regulatory.binding_effective_from_required"

    /** An initial binding of an existing tenant names an effective date, which it must not. */
    const val BINDING_EFFECTIVE_FROM_NOT_ALLOWED = "regulatory.binding_effective_from_not_allowed"

    /** The effective date is not after the tenant's current business date. */
    const val BINDING_EFFECTIVE_FROM_NOT_FUTURE = "regulatory.binding_effective_from_not_future"

    /** The effective date is not after the start of the binding it would end. */
    const val BINDING_STARTS_BEFORE_PREDECESSOR = "regulatory.binding_starts_before_predecessor"

    /** A change names the pack the tenant is already bound to. */
    const val BINDING_PACK_UNCHANGED = "regulatory.binding_pack_unchanged"

    /** A rejection reason is blank or longer than 500 code points. */
    const val BINDING_REASON_INVALID = "regulatory.binding_reason_invalid"

    /** The fixed text of the pending-binding refusal, shared by both builders of it. */
    private const val PENDING_EXISTS_DETAIL =
        "The tenant already has a regulatory binding awaiting approval."

    /** The fixed text of the overlap refusal, shared by both builders of it. */
    private const val DATES_OVERLAP_DETAIL =
        "The regulatory binding's dates overlap a binding in force."

    /** The tenant's country is not a market this deployment serves. */
    val marketNotDeployed: InvalidOperationException
        get() =
            InvalidOperationException(
                MARKET_NOT_DEPLOYED,
                "The tenant's country is not served by this deployment.",
            )

    /** No pack has the code the binding names. */
    val bindingPackNotFound: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_PACK_NOT_FOUND,
                "The regulatory pack named for the binding was not found.",
            )

    /** The named pack is retired. */
    val bindingPackRetired: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_PACK_RETIRED,
                "The regulatory pack named for the binding is retired.",
            )

    /** The named pack belongs to another market. */
    val bindingMarketMismatch: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_MARKET_MISMATCH,
                "The regulatory pack named for the binding is for another market.",
            )

    /** A tenant has no pending binding and cannot be submitted or approved. */
    val bindingRequired: ConflictException
        get() =
            ConflictException(
                BINDING_REQUIRED,
                "The tenant has no regulatory binding awaiting approval.",
            )

    /** Only the pending binding's requester may change the pack named on the draft. */
    val bindingPackChangeNotRequester: ForbiddenOperationException
        get() =
            ForbiddenOperationException(
                BINDING_PACK_CHANGE_NOT_REQUESTER,
                "Only the person who requested the pending binding may change its pack.",
            )

    /** The binding id names no binding of the tenant. */
    val bindingNotFound: ResourceNotFoundException
        get() =
            ResourceNotFoundException(
                BINDING_NOT_FOUND,
                "The regulatory binding was not found.",
            )

    /** The binding's status does not allow the requested transition. */
    val bindingTransitionNotAllowed: ConflictException
        get() =
            ConflictException(
                BINDING_TRANSITION_NOT_ALLOWED,
                "The regulatory binding cannot make that transition from its current status.",
            )

    /** The binding changed since it was read. */
    val bindingStale: ConflictException
        get() =
            ConflictException(
                BINDING_STALE,
                "The regulatory binding changed since it was read. Reload it and try again.",
            )

    /** The tenant already has a pending binding. */
    val pendingExists: ConflictException
        get() = ConflictException(BINDING_PENDING_EXISTS, PENDING_EXISTS_DETAIL)

    /**
     * The pending-binding refusal, carrying [cause]: the driver failure that named the constraint,
     * kept for the logs as `JooqRegulatoryPackVersionStore` keeps its own.
     */
    fun pendingExistsCausedBy(cause: Throwable): ConflictException =
        ConflictException(BINDING_PENDING_EXISTS, PENDING_EXISTS_DETAIL, cause)

    /** The binding's window overlaps one in force. */
    val datesOverlap: ConflictException
        get() = ConflictException(BINDING_DATES_OVERLAP, DATES_OVERLAP_DETAIL)

    /**
     * The overlap refusal, carrying [cause]: the driver failure that named the exclusion
     * constraint.
     */
    fun datesOverlapCausedBy(cause: Throwable): ConflictException =
        ConflictException(BINDING_DATES_OVERLAP, DATES_OVERLAP_DETAIL, cause)

    /** The checker is the requester. */
    val checkerIsRequester: ForbiddenOperationException
        get() =
            ForbiddenOperationException(
                BINDING_CHECKER_IS_REQUESTER,
                "The person who requested the regulatory binding cannot decide it.",
            )

    /** A system actor cannot act on a binding. */
    val systemActor: ForbiddenOperationException
        get() =
            ForbiddenOperationException(
                BINDING_SYSTEM_ACTOR,
                "A system actor cannot request or decide a regulatory binding.",
            )

    /** The target is the platform organisation. */
    val platformOrganisation: ConflictException
        get() =
            ConflictException(
                BINDING_PLATFORM_ORGANISATION,
                "The platform organisation has no regulatory binding.",
            )

    /** The organisation names no tenant. */
    val tenantNotFound: ResourceNotFoundException
        get() =
            ResourceNotFoundException(
                BINDING_TENANT_NOT_FOUND,
                "The tenant was not found.",
            )

    /** The tenant's status does not allow this binding act. */
    val tenantNotOperating: ConflictException
        get() =
            ConflictException(
                BINDING_TENANT_NOT_OPERATING,
                "The tenant's status does not allow this regulatory binding change.",
            )

    /** A change of a bound tenant names no effective date. */
    val effectiveFromRequired: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_EFFECTIVE_FROM_REQUIRED,
                "A change to a bound tenant's regulatory binding must name its effective date.",
            )

    /** An initial binding of an existing tenant names an effective date. */
    val effectiveFromNotAllowed: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_EFFECTIVE_FROM_NOT_ALLOWED,
                "An initial binding of an existing tenant starts on its current business date.",
            )

    /** The effective date is not after the current business date. */
    val effectiveFromNotFuture: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_EFFECTIVE_FROM_NOT_FUTURE,
                "The regulatory binding must take effect after the tenant's current business date.",
            )

    /** The effective date is not after the predecessor's start. */
    val startsBeforePredecessor: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_STARTS_BEFORE_PREDECESSOR,
                "The regulatory binding must take effect after the binding it replaces starts.",
            )

    /** The change names the pack already bound. */
    val packUnchanged: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_PACK_UNCHANGED,
                "The tenant is already bound to that regulatory pack.",
            )

    /** The rejection reason is invalid. */
    val reasonInvalid: InvalidOperationException
        get() =
            InvalidOperationException(
                BINDING_REASON_INVALID,
                "A rejection reason must be present and at most 500 characters.",
            )
}
