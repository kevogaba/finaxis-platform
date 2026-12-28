package com.finaxis.platform.common.application

import java.time.Duration
import java.util.UUID

/** Base class for application failures that have a stable public error contract. */
sealed class ApplicationException(
    val code: String,
    val safeDetail: String,
    cause: Throwable? = null,
    /** The request entry the refusal is about, such as `identifiers[1]`; never a value. */
    val field: String? = null,
) : RuntimeException(safeDetail, cause)

/** Raised when a requested resource is unknown or deliberately hidden. */
class ResourceNotFoundException(
    code: String = "resource_not_found",
    safeDetail: String = "The requested resource was not found.",
    field: String? = null,
) : ApplicationException(code, safeDetail, field = field)

/** Raised when a request conflicts with the current resource state. */
class ConflictException(
    code: String = "conflict",
    safeDetail: String = "The request conflicts with the current resource state.",
    cause: Throwable? = null,
    field: String? = null,
) : ApplicationException(code, safeDetail, cause, field)

/** Raised when an authenticated caller cannot perform an operation. */
open class ForbiddenOperationException(
    code: String = "forbidden",
    safeDetail: String = "You are not permitted to perform this action.",
    field: String? = null,
) : ApplicationException(code, safeDetail, field = field) {
    /**
     * The authenticated user the refusal is about, for a refusal raised before any request context
     * names one (a JWT-only caller choosing an organisation): the denial audit uses it when the
     * context has no actor. Null when the context already identifies the caller.
     */
    open val actorUserId: UUID? get() = null
}

/**
 * Raised when a caller lacks a specific permission code (ADR 0030, decision 4). It is still a
 * `403` with the stable `forbidden` code, but the detail names the first missing [permissionCode]
 * ("Missing permission: branch.view."): codes are public vocabulary, so naming one adds no oracle.
 * The mutation code is checked first, then each view code the catalogue pairs with it.
 */
class MissingPermissionException(
    val permissionCode: String,
) : ForbiddenOperationException(safeDetail = "Missing permission: $permissionCode.")

/**
 * The `403` refusals of a route called from the wrong organisation context. The [code] is the
 * stable machine value and the sentence is the `detail`, so the idempotency scope check and the
 * controller-level caller resolution answer identically.
 */
object WrongContext {
    /** Stable code of a route that needs the reserved platform organisation context. */
    const val PLATFORM_CONTEXT_REQUIRED = "platform_context_required"

    /** Stable code of a route that needs an active non-platform tenant context. */
    const val TENANT_CONTEXT_REQUIRED = "tenant_context_required"

    /** A platform route was called with no context or with a tenant context. */
    fun platformRequired() =
        ForbiddenOperationException(
            code = PLATFORM_CONTEXT_REQUIRED,
            safeDetail = "Reserved platform organisation context is required for this route.",
        )

    /** A tenant route was called with no active tenant context. */
    fun tenantRequired() =
        ForbiddenOperationException(
            code = TENANT_CONTEXT_REQUIRED,
            safeDetail = "Active tenant context is required for this route.",
        )

    /** A tenant route was called with the reserved platform organisation as context. */
    fun tenantNotPlatform() =
        ForbiddenOperationException(
            code = TENANT_CONTEXT_REQUIRED,
            safeDetail = "This route is restricted to non-platform tenant context.",
        )
}

/** Raised when syntactically valid input is rejected by an application rule. */
class InvalidOperationException(
    code: String = "invalid_operation",
    safeDetail: String = "The request cannot be processed in its current state.",
    field: String? = null,
    cause: Throwable? = null,
) : ApplicationException(code, safeDetail, cause, field = field)

/** Raised when a bounded request payload exceeds the configured public limit. */
class RequestTooLargeException(
    code: String = "request_body_too_large",
    safeDetail: String = "The request body exceeds the allowed size.",
) : ApplicationException(code, safeDetail)

/**
 * Raised when something the request needs is down for now. Nothing about the request is wrong: the
 * caller may send it again after [retryAfter].
 */
class ServiceUnavailableException(
    code: String = "service_unavailable",
    safeDetail: String = "The service is temporarily unavailable. Try again shortly.",
    val retryAfter: Duration = DEFAULT_RETRY_AFTER,
) : ApplicationException(code, safeDetail) {
    /** The wait asked for when nothing better is known. */
    companion object {
        val DEFAULT_RETRY_AFTER: Duration = Duration.ofSeconds(10)
    }
}

/** Raised when URL query encoding is malformed and cannot be canonicalized safely. */
class InvalidRequestException(
    code: String = "invalid_request",
    safeDetail: String = "The request is malformed.",
    field: String? = null,
) : ApplicationException(code, safeDetail, field = field)
