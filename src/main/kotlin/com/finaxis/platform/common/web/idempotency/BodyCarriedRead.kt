package com.finaxis.platform.common.web.idempotency

/**
 * Marks a `POST` handler that is a read, for a search whose criteria must travel in the body and
 * never in a URL (ADR 0062 P11).
 *
 * Such a route is not an [IdempotentMutation]: no idempotency record and no response body is kept,
 * and the published contract shows no `Idempotency-Key` and no shared `409` or `422`; a route
 * declares a `422` of its own when its criteria can be refused. Every rule for a read applies to
 * it, and `ApiVersioningArchitectureTest` accepts it only on a pinned list of handlers. It must
 * never change state, with one explicit exception: a search by identifier on the member register
 * (`POST /api/v1/members/search`) writes one independent audit row (actor, identifier type, hit
 * count; never the value or its index), so that who looked a person up can be answered. A name or
 * number search writes nothing.
 *
 * The idempotency filters act by HTTP method, so such a route still echoes an `Idempotency-Key`
 * header and refuses a malformed one with `400`, with no other effect.
 *
 * Rate-limit rules act by method and path too, so a `POST` read is charged as a command. **Each
 * production route must add an exact-path `POST` rule with a read policy (`tenant-read`, or a
 * tighter one of its own), before the catch-all `POST` rule, in both rate-limit configurations**
 * (`application.yaml` and the defaults in `RateLimitPathProperties`).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class BodyCarriedRead
