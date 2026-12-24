# OpenAPI error responses and exception handling

Errors are described and produced in one place each, so a controller states only what is its own.

| Concern | Where it lives |
| --- | --- |
| The error body: RFC 9457 `application/problem+json`, the `ApiProblem` schema | `ApiProblem`, `ApiProblemFactory`; one writer for filters (`ApiProblemWriter`) |
| Turning an exception into a problem (validation, not found, conflict, rule refusal, `413`, `415`, `405`, the catch-all `500`) | `ApiExceptionHandler`, the only `@RestControllerAdvice` |
| Turning a Spring Security refusal into a problem (`401`, `403`) | `ApiAuthenticationEntryPoint`, `ApiBearerTokenEntryPoint`, `ApiAccessDeniedHandler` |
| Describing every error in the published document | `OpenApiSharedContractConfiguration`, with the descriptions in `SharedErrorDescriptions` |
| Describing a conditional request (`304`, `412`, `428`), opt-in | `ConditionalRequestOpenApiConfiguration`, `@ConditionalGet`, `@ConditionalWrite` |

The runtime contract has not changed: the same statuses, codes and bodies as before. What changed
is that the document is now derived from the code, not retyped on each route.

## What the document adds, and when

Nothing is attached to every route. A status is added where the route's shape can produce it, and
only when the route has not declared it:

| Status | Added to | Because |
| --- | --- | --- |
| `401`, `403` | every operation | authentication and authorization run in front of every route |
| `429` | every operation | the rate limiter does (and, when it cannot decide, refuses) |
| `500` | every operation | `ApiExceptionHandler`'s catch-all answers any unexpected failure |
| `503` | every operation | the caller cannot be checked while Keycloak's signing keys or the session store are unavailable, or the document store is down (`ServiceUnavailableException`) |
| `400` | every mutation, and any read with request input | validation and parsing |
| `404` | a route with a path parameter | a path parameter names something that may not exist |
| `409`, `422` | every mutation | a conflict with state, a refused business rule |
| `413`, `415` | an operation with a request body | the body-size filter and content negotiation |
| `304`, `412`, `428` | **only** a route marked `@ConditionalGet` or `@ConditionalWrite` | see below |

Not published, on purpose: `504`, because nothing emits one (a limiter that cannot decide answers
`429`); `405` and `406`, which are not facts about one operation; and every `3xx`, because
no route redirects. **A status is added to the customizer in the same change as the code that
emits it**, never in advance, so the document cannot promise what the API does not do.

Every error added or left without content gets `application/problem+json` and the `ApiProblem`
schema, and the shared headers (`X-Request-Id`, and `Retry-After` on a `429` or `503`).

## What a controller declares

A route declares an error only to say **why** it happens there:

```kotlin
@ApiResponses(
    ApiResponse(responseCode = "201", description = "Draft created",
        content = [Content(schema = Schema(implementation = GlAccountResponse::class))]),
    ApiResponse(responseCode = "409", description = "Account code already in use"),
    ApiResponse(responseCode = "422", description = "A currency the account cannot hold"),
)
```

Do **not** write: a `401 Unauthenticated` or `403 Forbidden`; a generic `400 Invalid request` or
`409 Conflicts with the current state` on a mutation; or `content = [Content(... ApiProblem ...)]`
on any error. They add nothing and drift. A `403` that names the permission
(`Missing permission: journal.view`) is route-specific and stays. A `409` on a `GET`, or a `404` on a
route with no path parameter, is declared by the route, since the shared rules add neither.

`ControllerErrorResponseRuleTests` fails the build on each of those, and
`OpenApiErrorResponsesIntegrationTests` checks the published document as a whole: every operation
has a problem `500`, every error is the problem document, `413` and `415` appear exactly where there
is a body, and no `3xx`, `412`, `428` or `504` appears.

## Exception handling

Throw an `ApplicationException` subtype from the application layer (`ResourceNotFoundException`,
`ConflictException`, `ForbiddenOperationException`, `InvalidOperationException`,
`InvalidRequestException`, `RequestTooLargeException`, `ServiceUnavailableException`) with a stable `code` and a safe `detail`;
`ApiExceptionHandler` maps it. Do not add an `@ExceptionHandler` to a controller or a second
`@RestControllerAdvice`: a local handler is a second place for the status table to disagree with the
first, and Spring Security's own refusals are written by its entry points, not by an advice. A new
framework exception that reaches the catch-all as a `500` gets a handler in `ApiExceptionHandler`
and, if it changes what the document may say, a row above.

## Conditional requests (ETag), not yet used

No route sends an `ETag` or reads `If-None-Match` or `If-Match` today. When one starts to, mark it in
the same change:

- a `GET` that sends an `ETag` and answers `304`: `@ConditionalGet`. The document gains the optional
  `If-None-Match` header, an `ETag` header on the success response and a bodiless `304`;
- a mutation that honours `If-Match`: `@ConditionalWrite`, or `@ConditionalWrite(required = true)`
  when a request without it is refused. The document gains `If-Match`, a `412` and, if required, a
  `428`.

The markers document behaviour the route implements; they implement none. Putting one on a route
that sends no `ETag` is a defect, and the route's own contract test is what catches it.

## Proving a refactor changes no contract

When many routes change at once, compare the generated document before and after: fetch
`/v3/api-docs` from a build of the base commit and of the change (a throwaway test or a running
local instance both do), then compare them structurally, ignoring key order. The difference should
be exactly what the change meant to add; a removed description, a changed schema or a lost status is
a defect.

## Production

The document and the Scalar UI are off in the `production` profile unless switched on; see
`docs/security/production-hardening.md`, "Documentation and required secret". They are switches in
the security layer, not springdoc properties, because Spring AOT freezes a property-conditioned bean
when the image is built.
