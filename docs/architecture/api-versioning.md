# API Versioning

All public APIs must use path-based versions from the beginning.

## Canonical Namespace

The first public API namespace is:

```text
/api/v1
```

The implemented route surface spans auth/profile selection, platform tenant administration,
branches, users, memberships, branch assignments, roles, role assignments, permissions, audit
events, business date, and tenant settings. This document does not duplicate that inventory —
[Foundation REST API](../api/foundation-api.md) is the canonical route reference, and keeping a
second list here would only let the two drift apart.

Do not add public endpoints outside `/api/v1`, `/api/v2`, and future explicit versions. Actuator,
OpenAPI docs, Scalar docs, and static docs are operational/documentation endpoints, not public
business APIs.
The one public route outside them is `GET /.well-known/oauth-protected-resource`, the RFC 9728
protected-resource metadata, whose path the standard fixes (see
[Foundation REST API](../api/foundation-api.md), "Protected-Resource Metadata").

## Version Introduction

Introduce `/api/v2` only when response shape, validation, workflow, or compatibility requirements
cannot be safely evolved in `/api/v1`. Document the compatibility window, migration path, and smoke
test changes.

## Spring Framework 7 native versioning

The version is Spring Framework 7's native **path-segment** API versioning, the documented shape:
a `{version}` path prefix below `/api` and a `version` on every mapping. The public URLs are exactly
`/api/v1/...`.

- `ApiPaths.Routes` holds every controller mapping relative to the version (`/tenant`,
  `$TENANT/memberships`); every controller declares
  `@RequestMapping(ApiPaths.Routes.X, version = ApiPaths.VERSION)` (`VERSION` is `v1`).
- `ApiPaths` keeps the absolute constants (`API_V1`, `TENANT`, ...) derived from `Routes`, which
  clients, `Location` headers and tests use, so there is one place to write a path.
- `ApiVersioningConfiguration` prefixes every controller that declares a `version`, and only
  those, with that prefix, so Springdoc's, Boot's and other framework controllers are never
  prefixed.
- The framework matches `{version}` and evaluates the version condition on every request below
  `/api`. An unsupported version is therefore refused by the framework itself
  (`InvalidApiVersionException`), and `ApiExceptionHandler` maps it to `400
  unsupported_api_version`.
- Springdoc 3.2.1 reads the framework's `ApiVersionStrategy` and publishes the concrete
  `/api/v1/...` paths, with no `{version}` and no `version` parameter
  (`OpenApiDocumentIntegrityTests`; Redocly and Spectral lint clean). A stored audit `route` also
  reads `/api/v1/...`: `DeniedAccessAuditor` substitutes the matched version.

Configuration, properties first (`application.yaml`, `spring.mvc.apiversion`):

| Property | Value | Why |
| --- | --- | --- |
| `supported` | `v1` | The one list of versions the API serves; a new version is added here and on its controllers |
| `detect-supported` | `false` | A mapping cannot widen the list by itself |
| `required` | `false` | `true` would refuse every request without a version, `/actuator` and `/scalar` included; the resolver below makes the version mandatory below `/api` instead |

`use.path-segment` is **not** set. It takes only an index and has no predicate for which paths are
versioned. In Spring 7.1 only `RequestMappingHandlerMapping` and `RouterFunctionMapping` receive
the version strategy, and the version is refused once a handler is found, so `/actuator/**` (its
own mapping) and unknown paths would be untouched either way, but `/scalar`, Springdoc's
`/v3/api-docs` and a direct `/error` are `RequestMappingHandlerMapping` handlers and would be
refused as an invalid version. `ApiVersioningConfiguration`, a `WebMvcConfigurer`, therefore
configures `usePathSegment(1) { path below /api }`, the `{version}` prefix below `/api` and a strict parser.
It is a `@Component`; the `@WebMvcTest` slices use `useDefaultFilters = false`, so each imports
it explicitly next to `ApiExceptionHandler`. The inventory entry is in
[Configuration: Properties First](../development/configuration-properties.md).

**The parser is strict on purpose.** The framework's `SemanticApiVersionParser` skips every leading
non-digit, so `v1`, `V1`, `1` and `x1` all read as version 1.0.0. Left as is, an upper-case `V1` or
a bare `1` segment would reach the `v1` handlers under paths that the `v1` rate-limit rules do not
name (they would fall to the `unmatched` bucket and so dodge `tenant-read`, the reports and the
other named budgets). `PrefixedApiVersionParser` accepts only `^v[1-9]\d*$` (no leading zero: `v01`
would also read as 1) and passes the digits to the semantic parser for ordering, so every alias is a
400. The rate-limit rules and the security matchers name the `v1` spelling, and it is the only
spelling the router serves (an anonymous alias is a 401 before routing, like any `/api` path).

Behaviour:

| Request | Result |
| --- | --- |
| `GET /api/v1/tenant` (authenticated) | routed as before |
| `GET /api/v2/tenant`, `/api/vX/tenant`, a `V1`, `1` or `x1` segment | `400 unsupported_api_version`, `application/problem+json`; the version is not echoed |
| a path below `/api` with fewer than two segments, `/api`, a bare resource name | `404 resource_not_found`: no mapping, so no version is evaluated |
| `GET /api/v1/unknown`, `GET /nope`, `/` | `404 resource_not_found`, as before |
| any path below `/api`, anonymous | `401`: authentication runs before routing, whatever the version |
| `/actuator/**`, `/v3/api-docs`, `/scalar`, `/.well-known/oauth-protected-resource`, `/error`, `/` | not versioned, untouched |

A missing version is therefore a 404 (there is nothing to route) or, with a resource after the
unversioned segment (a resource name, then another), a 400, never a 200. `missing_api_version` (400) is
mapped for completeness and is reached only if `required` is ever set to `true`.

Rate limiting: the limiter runs before routing and its rules name `/api/v1/**`, so an unsupported
version matches no rule and is charged to the `unmatched` bucket
([Rate Limiting](rate-limiting.md)), then answered 400. A caller probing versions spends the
small `unmatched` budget; it never consumes a named budget and is not answered 429 while the
bucket holds (`NativeApiVersioningIntegrationTests` asserts the bucket by its `RateLimit-Limit`).

Adding `/api/v2`: add `v2` to `supported`, give each controller whose contract changes a
`version = "v2"` mapping, and add the rate-limit and security rules for the `/api/v2` paths. A
route that does not change must also be served for `v2`, and with one `version` per mapping that
means either a baseline range (`version = "v1+"` serves v1 and everything later until a newer
mapping of the same path takes over) on the unchanged controllers, or a second mapping. Moving the
unchanged controllers to `"v1+"` is the cheaper route, and it is a one-line change per controller.
