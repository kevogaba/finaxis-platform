package com.finaxis.platform.common.web.api

/**
 * Marks a `GET` whose response carries an `ETag`, so that the API document says what a client may
 * rely on: an optional `If-None-Match` request header, an `ETag` on the success response and a
 * bodiless `304` (see [ConditionalRequestOpenApiConfiguration]).
 *
 * **Documentation only, and nothing uses it yet.** No route sets an `ETag` today, so none carries
 * this marker and no `304` is published. A route that starts to send one adds the marker in the
 * same change, and the OpenAPI document follows; a marker on a route that sends no `ETag` is a
 * lie the contract test for that route would catch.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class ConditionalGet

/**
 * Marks a mutation that honours `If-Match`: an `If-Match` request header, a `412` when the
 * resource changed since the `ETag` the client holds and, with [required], a `428` when the header
 * is missing. Documentation only, for the same reason as [ConditionalGet].
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class ConditionalWrite(
    /** Whether a request without `If-Match` is refused with `428` rather than accepted. */
    val required: Boolean = false,
)
