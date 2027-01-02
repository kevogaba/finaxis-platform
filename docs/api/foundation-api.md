# Foundation REST API

This guide is the canonical REST contract reference for the implemented foundation API.
It complements the generated OpenAPI document at `/v3/api-docs` and the Scalar UI at
`/scalar`, both public in every profile except `production`, where they are off until
`FINAXIS_API_DOCS_ENABLED=true` (see [Production hardening](../security/production-hardening.md#documentation-and-required-secret)).

## Overview

All public endpoints are versioned under `/api/v1`. Future incompatible contracts must use a
new version path; unversioned public routes are not part of the contract. The one exception is
the OAuth 2.0 protected-resource metadata, `GET /.well-known/oauth-protected-resource`: RFC 9728
fixes its path, so it is intentionally public and unversioned (see
[Protected-Resource Metadata](#protected-resource-metadata)).

Every request authenticates with an OAuth2 bearer JWT issued by Keycloak:

```http
Authorization: Bearer <token>
X-Active-Organisation-Context: <context-token>
```

The `X-Active-Organisation-Context` header is required for active-tenant endpoints unless the
caller already has an established active-organisation session. Browser clients may rely on the
Redis-backed session instead of sending the header; headless clients must send it. The
selection endpoints establish that context and therefore do not require it themselves.

Keycloak authenticates the user. This application owns users, organisations, memberships,
roles, permissions, scopes, tenant context, branch context, and authorization. It never stores
or checks passwords.

## Context Model

Platform routes under `/api/v1/platform/**` require an active membership in the reserved
platform organisation. Tenant routes under `/api/v1/tenant/**`, `/api/v1/branches/**`, and the
role, branch-assignment, membership, permission, and audit resources require an active tenant
context.

Clients establish context in this order:

1. Authenticate with Keycloak and call `GET /api/v1/auth/organisations` to discover selectable
   organisations.
2. Call `POST /api/v1/auth/select-organisation` with the selected `organisation_id`.
3. If the response requires branch selection, call `POST /api/v1/auth/select-branch`.
4. Send subsequent tenant requests with either the browser session or the
   `X-Active-Organisation-Context` token returned by the selection call.

Browser clients use the Redis-backed HTTP session for active organisation state. Headless
clients present the opaque signed context token in `X-Active-Organisation-Context`. The full
transport model is documented in
[active organisation context](../security/active-organisation-context.md).

The selected branch narrows operational authority (effective permissions are resolved for it),
but it does not hide tenant administration: branch lifecycle, branch-assignment and BRANCH-scope
role-assignment endpoints accept any branch of the active tenant, and the application layer
evaluates the permission against the target branch (or tenant scope for reads). A caller without
the permission for that branch gets a `403`; once permitted, a branch lifecycle or branch-assignment
target that does not exist in the active tenant (or belongs to another tenant) is a `404`, never a
`500`. A BRANCH-scope role assignment is the exception: `RoleManagementService.validateScope`
requires the user to hold an active assignment to the target branch and answers `409` when they do
not, including for an unknown or foreign `branch_id`. See
[active organisation context](../security/active-organisation-context.md).

### Selection Exceptions

`POST /api/v1/auth/select-organisation` and `POST /api/v1/auth/select-branch` intentionally have
no `@PreAuthorize` annotation. At selection time the caller has only a bare Keycloak principal,
not a permission-resolved application principal. `AuthSelectionService` enforces
`auth.select_organisation` or `auth.select_branch` against the target membership or branch.

Tenant settings also do not use per-route `@PreAuthorize`. Their authorization is
data-dependent: `TenantSettingsService.authorize()` evaluates each setting key, including
platform-admin-only keys. See
[ADR 0009](../adr/0009-tenant-settings-scope-and-authn-boundary.md).

## Conventions

JSON field names are `snake_case` at the API boundary. Kotlin DTO properties such as
`tenantCode`, `bootstrapStatus`, and `sendApplicationInvite` serialize as `tenant_code`,
`bootstrap_status`, and `send_application_invite`. The published OpenAPI document uses the same
names: `OpenApiWireNamingContractTests` fails if a schema property is not `snake_case`, if a list
endpoint's `items` is not a named schema, or if a request body built from the published
property names is rejected by the codec.

Date and time formats:

| Kind | Format | Example |
| --- | --- | --- |
| Business date | `dd-MM-yyyy`, strict resolver style | `25-07-2026` |
| Time | `HH:mm:ss` | `17:45:00` |
| Datetime | ISO-8601 offset | `2026-07-25T08:00:00Z` |

### Pagination

Every collection endpoint returns `ApiPage<T>`:

```json
{
  "items": [],
  "page": {
    "number": 0,
    "size": 25,
    "total_items": 137,
    "total_pages": 6,
    "has_next": true,
    "has_previous": false
  }
}
```

Collection query parameters always include `page` and `size`. `page` is zero-based and defaults
to `0`. `size` defaults to `25`; valid values are `1` through the configured
`finaxis.pagination.max-page-size` (`100` by default, and never above `100`). Resource-specific
filter, search, and sort parameters are listed with each table below. In the OpenAPI document each
list response is a typed page schema such as `ApiPageRoleSummaryResponse` whose `items` reference
the item schema.

`sort_dir` accepts `ASC` or `DESC`, case-insensitively. `sort_by` values are **camelCase**, unlike
every other wire name, and are published as an enum per endpoint:

| Endpoint | `sort_by` values |
| --- | --- |
| `GET /tenant/roles` | `roleCode`, `roleName`, `status`, `createdAt` |
| `GET /tenant/permissions` | `permissionCode`, `permissionName`, `riskLevel`, `status`, `createdAt` |
| `GET /platform/tenants` | `tenantCode`, `displayName`, `countryCode`, `createdAt` |
| `GET /branches`, `GET /platform/tenants/{tenant_id}/branches` | `branchCode`, `branchName`, `branchType`, `status`, `createdAt` |
| `GET /tenant/memberships` | `createdAt`, `membershipStatus`, `membershipType` |
| `GET /tenant/branch-assignments` | `assignedAt`, `assignmentType`, `status` |
| `GET /tenant/users` | `createdAt`, `username`, `displayName`, `email`, `userStatus`, `membershipStatus` |

On the three lists changed by #190 (`GET /tenant/memberships`, `GET /tenant/branch-assignments`
and `GET /tenant/users`), `sort_dir` alone is ignored and the default order is kept, because these
lists ignored both parameters until now: without `sort_by` the list is newest first. With a
`sort_by`, an absent `sort_dir` sorts descending. On the other lists above, `sort_dir` alone sets
the direction of the default key, `createdAt` (descending when absent). Every sort ends with the
row id, descending, so rows that tie on the sort key keep a stable order across pages. Other list
endpoints do not accept `sort_by`.

**Invalid paging or sort input is a client error, never a 500.** A `page` that is negative or not
an integer, a `size` outside `1` to `max-page-size` (`100` by default) or not an integer, a
`sort_by` that is not one of the values published for the endpoint, and a `sort_dir` other than
`ASC` or `DESC` all answer `400 Bad Request` with the standard problem body and `code`
`invalid_parameter`. When a `page` or `size` parameter is repeated, any one bad value counts. For
`sort_by` and `sort_dir` the problem carries one violation whose `field` is the parameter and whose
`message` names the accepted values without echoing the rejected one; paging problems carry no
violation. Absent parameters take their defaults, and valid requests are unaffected.

**Behaviour change (#190):** the memberships, branch-assignments and tenant-users lists used to
ignore `sort_by` and `sort_dir`, so an unknown `sort_by` on them answered `200`. It now answers
`400 invalid_parameter`, and a bad `sort_dir` answers `400` on them too. A client that sent an
unknown `sort_by` to one of these lists must correct the value.

### List Items And Counts

List items carry the fields a screen needs without a read per row (#189, #191). Every field below
is additive and snake_case. Names and dates are PII-adjacent, so each list keeps the `.view`
permission it already required.

| List | Added to each item |
|------|--------------------|
| `GET /tenant/users`, `/platform/tenants/{id}/users` | `membership_id`, `membership_type`, `created_at` (the account's), `membership_created_at` |
| `GET /tenant/memberships` | `username`, `email`, `display_name`, `primary_branch_name` (`null` with no primary branch), `created_at` |
| `GET /tenant/branch-assignments` | `username`, `display_name`, `branch_name`, `assigned_at` |
| `GET /branches`, `/platform/tenants/{id}/branches` | `parent_branch_id`, `timezone`, `opened_on`, `closed_on` (`dd-MM-yyyy`), `active_user_count` |
| `GET /platform/tenants` | `base_currency_code`, `timezone`, `bootstrap_status` (`null` with no bootstrap record), `active_branch_count`, `active_user_count` |
| `GET /tenant/roles` | `permission_count`, `active_user_count` |

The detail of a tenant user and of a branch assignment carries the same fields as its list item
(`POST /tenant/branch-assignments` answers with the summary shape).

**Counts.** Each count is computed in the same statement (or one grouped statement per page) as the
list, so a list costs the same number of queries at any page size.

- `active_user_count` on a **role** is the distinct users holding it through an `ACTIVE`
  assignment; `permission_count` is the permissions granted to it, whatever their catalogue
  status.
- `active_user_count` on a **branch** is the distinct users with an `ACTIVE` assignment to it.
- `active_branch_count` and `active_user_count` on a **tenant** count its `ACTIVE` branches and
  `ACTIVE` memberships. A suspended member or a draft branch is not counted.
- A count is **`null`**, always present, when the caller could not list the rows it counts, so a
  count never reveals what the list behind it would refuse: a role's `active_user_count` needs
  `role_assignment.view` held tenant-wide; a branch's needs `branch_assignment.view` on that
  branch; a tenant's `active_branch_count` needs `branch.view` and its `active_user_count`
  `user.view`, both tenant-wide (in the platform organisation for a platform caller). A
  `permission_count` needs only the `role.view` the list already requires.

### Makers

Who made an approvable record is on its items, so an approvals screen can show it without reading
the audit log (#156). Each is `{ "id", "display_name" }`, always present, and `null` when there is
no maker to show.

| Resource | Fields | Source |
|----------|--------|--------|
| membership, tenant user | `created_by` | who invited the member |
| branch | `created_by`, `submitted_by` | its creator; the actor of its latest `SUBMIT` |
| tenant | `requested_by`, `submitted_by` | the draft's requester; the submitter of the current submission |
| GL account, manual journal | `created_by`, `submitted_by`, `approved_by` | its creator; the actors of its latest `SUBMIT` and `APPROVE` |
| posted journal | `posted_by`, `prepared_by`, `submitted_by` | who posted it; the creator and latest submitter of the manual journal it came from |

A maker is `null` when the **system** made the record (the bootstrap head office, a system-run
invitation: it has no account), when the record was **never submitted**, or when the caller may
not see them. The last rule protects staff: **a tenant caller sees a maker only if they belong to
that tenant**, so a platform operator who created a branch or invited a member on the tenant's
behalf is shown to platform callers only. A tenant's `requested_by` and `submitted_by` are platform
users, so a tenant caller never sees them. Names come from the account's `display_name`.

### Errors

Errors use RFC 9457 `application/problem+json` with Finaxis extensions:

```json
{
  "type": "urn:finaxis:problem:validation_failed",
  "title": "Bad Request",
  "status": 400,
  "detail": "Request validation failed.",
  "instance": "/api/v1/platform/tenants",
  "code": "validation_failed",
  "request_id": "019f7d3b-3fa4-7f91-a0a4-49b038244bd0",
  "violations": [
    {
      "field": "admin.email",
      "code": "Email",
      "message": "must be a well-formed email address"
    }
  ]
}
```

```json
{
  "type": "urn:finaxis:problem:conflict",
  "title": "Conflict",
  "status": 409,
  "detail": "The requested state change conflicts with the current resource state.",
  "instance": "/api/v1/tenant/business-date/advance",
  "code": "conflict",
  "request_id": "019f7d3d-8f16-7b79-b8e2-c73744af3598"
}
```

```json
{
  "type": "urn:finaxis:problem:rate_limit_exceeded",
  "title": "Too Many Requests",
  "status": 429,
  "detail": "Too many requests. Retry after the reset time.",
  "instance": "/api/v1/auth/select-organisation",
  "code": "rate_limit_exceeded",
  "request_id": "019f7d3e-dc16-745e-a1c1-c81899dcc4ad"
}
```

Application exception mappings:

| Exception                     | HTTP status |
|-------------------------------|-------------|
| `ResourceNotFoundException`   | 404         |
| `ConflictException`           | 409         |
| `ForbiddenOperationException` | 403         |
| `InvalidOperationException`   | 422         |
| `InvalidRequestException`     | 400         |
| `RequestTooLargeException`    | 413         |
| `ServiceUnavailableException` | 503         |

A `503` says that something the request needs is down for now, and `Retry-After` says when to send
it again: `service_unavailable` when the caller could not be checked, `document_store.unavailable`
when a document could not be stored or read. Nothing was changed.

#### A mutation needs its view: the named 403

Every mutation requires its own permission **and every view permission the catalogue pairs with
it** (`required_view_permissions` on `GET /api/v1/tenant/permissions`; for example
`branch.suspend` needs `branch.view`, `user.invite` needs `membership.view` and `user.view`) at the
same scope: the tenant, the target branch, or the platform organisation (ADR 0030). The route
tables below list both codes. The check is central, runs first in the service (after body
validation and the endpoint's `@PreAuthorize` gate, before the platform-organisation 404 or 409,
any existence lookup, the ADR 0028 window and the state check), and writes nothing when it
refuses, so an unknown id answers `403` and not `404` to a caller without the permission. That
holds for role-permission remove too (its permission check is the first thing the service does,
before the grant is read), and for the two revoke routes that take only an assignment id, which
resolve the assignment's scope through an authorised combined lookup (see
[Branch Assignments](#branch-assignments) and [Role Assignments](#role-assignments)). Tenant
settings resolve the setting key and organisation state first; refusals of the target-aware reads
stay unnamed. The OpenAPI `403` response of every such route lists its mutation code and its views.
The refusal is `403 application/problem+json` with `code` `forbidden` and a
`detail` naming the first missing code, the mutation code first and then each view in code order:

```json
{
  "type": "urn:finaxis:problem:forbidden",
  "title": "Forbidden",
  "status": 403,
  "detail": "Missing permission: branch.view.",
  "code": "forbidden",
  "request_id": "..."
}
```

Nothing is changed: no state, transition log, audit success row, outbox row or idempotency row is
written, so a retry re-evaluates. A direct `DENY` of a view blocks the mutations that need it. The
unnamed `403` of a `@PreAuthorize` gate (the mutation code absent from the caller's selected
context) and a resource-level refusal that carries a resource reference stay generic. An
idempotent replay still returns the stored response of the caller's own completed write after the
gate only. A custom role that holds a mutation without its view gets this `403` until the view is
added to it (see the operator report shipped with the role-composition change).

Problem codes are lower snake case (dots for a module namespace). Client-visible change: five
codes that were upper case are now `idempotency_key_reused`, `invalid_idempotency_key`,
`idempotency_request_in_progress`, `invalid_query_encoding` and `request_body_too_large`.

Framework-level errors include `unsupported_api_version` (400: the path below `/api` names a
version the API does not serve, such as `/api/v2/...` or `/api/vX/...`, or a segment that is no version at all; Spring's
native path-segment API versioning, see [API Versioning](../architecture/api-versioning.md)),
`authentication_required`, `access_denied`,
`invalid_active_tenant_context`, `rate_limit_exceeded`, `rate_limiter_unavailable` (only when
`fail-open` is `false`; the default is `true`, `FINAXIS_RATE_LIMIT_FAIL_OPEN`, so a Redis outage
admits the request), and `request_rejected` (400: Spring Security's firewall refused the
request, for example a header value carrying CR, LF or a C1 control, or an unnormalised path such
as one with `;` or `//`). Its body names nothing from the request: `instance` is the fixed
`about:blank`, never the request path (which may be the refused value), and `request_id` is the
resolved request id. A path is refused before the security headers are written, so this response
sets its own: `X-Content-Type-Options: nosniff`, `Cache-Control: no-store`, `X-Frame-Options:
DENY`, the referrer policy, `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`
and, when enabled, HSTS. It also applies the configured CORS policy, which `CorsFilter` never got
to: an allowed `Origin` gets its `Access-Control-*` headers, any other origin none. The firewall
checks a header value only when it is read, so a value the access log reads last (`Referer`,
`User-Agent`) is refused after the response was written: a committed response is then left as
written, with a message-free `WARN` naming the request id in place of the access-log line, and an
uncommitted one has its body discarded before the problem is written. Bean Validation failures
return 400 with up to 100 violations.

A refusal of one entry of a member's `identifiers`, `related_parties`, `employments` or
`signatories` set also carries one violation naming its zero-based position in the request, such as
`{"field": "related_parties[1]", "code": "member.guardian_required", ...}`. It holds no name or
value. A rule of a whole set, such as the nominees' total, carries none.

`code` is always a stable machine value and never a sentence; the human text is in `detail`.
Two `403` codes name a route that was called from the wrong organisation context:

- `platform_context_required` (403): a platform route (`/api/v1/platform/**`) was called with no
  context or with a tenant context. Idempotent platform mutations answer it too: the idempotency
  scope check runs before the controller and refuses with the same code and detail.
- `tenant_context_required` (403): a tenant route (roles, permissions, users, memberships,
  branches, settings, audit, business date, ...) was called with no active tenant context, or with
  the reserved platform organisation as context (`detail`: `This route is restricted to
  non-platform tenant context.`; it used to say `Branch operations ...` on every such route).

Both codes are returned only where the request reaches the context check: the idempotency scope
check or the controller. Method security runs first, so a request that lacks the route's
`@PreAuthorize` authority is refused before either, with the generic `forbidden` (detail `You are
not permitted to perform this action.`). A request with no active-organisation context carries no
permission authority, so on a gated tenant mutation (`POST /api/v1/branches`, for example) it gets
`forbidden`, not `tenant_context_required`; the ungated tenant mutations (`POST
/api/v1/auth/select-branch`, `PUT` and `DELETE /api/v1/tenant/settings/{key}`) and a platform
context that holds the route's code do reach the check and get the context code.

Before this change both put the sentence in `code` (for example `Active tenant context is
required for this route.`); clients that matched on it must match the codes above. Statuses and
the `forbidden` code with its `Missing permission: <code>.` detail are unchanged.

A bearer token the resource server rejects (malformed, expired, bad signature) answers `401` with
the same `application/problem+json` body (`code` `authentication_required`) and `X-Request-Id`
header as a missing token, plus the RFC 6750 `WWW-Authenticate: Bearer ...` challenge. It used to
carry only the challenge, with an empty body and no request id.

Both `401`s carry an RFC 6750 challenge with the `resource_metadata` URL
(`<origin>/.well-known/oauth-protected-resource`). `<origin>` is the scheme, host and port the
request arrived with; `X-Forwarded-Proto`/`-Host`/`-Port` change it only when the direct peer is
a listed trusted proxy, and `Forwarded` and `X-Forwarded-Prefix` never do (#256,
`docs/security/production-hardening.md`, "Forwarded headers"):

- no token: `WWW-Authenticate: Bearer resource_metadata="..."`, with **no** `error` (RFC 6750
  section 3: a request without credentials is not told why). It used to carry no challenge.
- rejected token: `error="invalid_token"` and a fixed
  `error_description="The access token is invalid or has expired."`. The decoder's own message
  (expiry instants, failing claims) is never sent; it used to be echoed verbatim.

The advertised URL serves the [protected-resource metadata](#protected-resource-metadata). Its
location follows the request's origin; the document's own `resource` is configured (falling back
to the request's origin only when it is not set).

A challenge with a status other than `401` (an RFC 6750 `invalid_request`, `400`, such as two
tokens in one request) gets the body `code` `invalid_request`, `detail` `Malformed request.`.
It is unreachable while the resolver reads tokens from the `Authorization` header only, as it does.

### The U+0000 character

No request text may hold U+0000. A JSON body with it in any property name or string value answers
`400` `invalid_json`, and a query with `%00` answers `400` `invalid_parameter`; neither echoes the
value, and nothing is written, no idempotency record included. The escaped text `\\u0000` in JSON
and `%2500` in a query are ordinary text. A path or header carrying the character is refused too.

### Idempotency

Every mutation endpoint, meaning every `POST`, `PUT`, `PATCH`, and `DELETE`, accepts an optional
UUID request header:

```http
Idempotency-Key: 018f7d3f-4e8e-7bf1-b0a8-9ac8087f2299
```

If the header is omitted, the server generates a UUID and echoes it back in the
`Idempotency-Key` response header. Reusing the same key, request fingerprint, and scope within
the durable window returns the original response and sets:

```http
Idempotency-Replayed: true
```

A mutation body may hold at most 1 MiB
(`finaxis.api.idempotency.max-request-body-bytes`); a larger one is `413`
`request_body_too_large`. The request fingerprint covers the body as canonical JSON, so field
order does not matter. A route that takes raw bytes declares a `RawBodyRoute` bean with its own
limit (at most 10 MiB), and its fingerprint covers the content type and the SHA-256 of the bytes;
no other route's limit changes. The application does not start unless exactly one mapping declares
that pattern and no other mutation mapping or raw route of the method shares a path with it. No route
does so yet.

Scopes are server-owned:

| Scope                    | Used by                                              |
|--------------------------|------------------------------------------------------|
| `PLATFORM`               | Platform mutations under `/api/v1/platform/**`       |
| `TENANT`                 | Tenant mutations after active organisation selection |
| `ORGANISATION_SELECTION` | `POST /api/v1/auth/select-organisation`              |

The key's record is written in the same transaction as the mutation's effects, so a failed
mutation leaves no record and the same key can be retried. A route whose work must run at
`SERIALIZABLE` (the accounting posting, reversal, manual-journal approval and reconciliation routes
of #52) declares `@IdempotentMutation(transaction = SERIALIZABLE)`: the module's
`IdempotencyTransactionBoundary` opens that transaction and retries a serialization failure by
re-running the whole attempt, key acquisition included. To the client this is invisible except that
two overlapping requests with one key both answer with the one stored response; exhausted retries
answer `409 accounting.posting_retries_exhausted`, whose detail says only that the request lost a
serialization race on every attempt (it names no controller or method, #388).

Ordinary mutations use `EXACT_RESPONSE` replay. Organisation and branch selection use
`REISSUE_CONTEXT_TOKEN`, because context tokens are sensitive and time-bound. Durable replay
stores only safe selection state, revalidates it, restores the browser session, and issues a
fresh valid context token for the same selection.

Before a response is stored it is checked for credential-like field names (`key`, `token`,
`secret`, `session`, and so on, matched per word, so `api_key` is rejected). The one exemption is
the `key` field of a response that is exactly the tenant-setting shape (`key`, `value`,
`value_type`, `sensitive`, `platform_admin_only`) returned by `PUT /api/v1/tenant/settings/{key}`,
where it names the setting rather than carrying a credential.

The request fingerprint is an HMAC-SHA256 under the deployment's
`finaxis.api.idempotency.fingerprint-secret` (ADR 0062 P11). A retry whose first request ran under
another key, or before the release that introduced the key, is a mismatch: `409
idempotency_key_reused`, until the record expires. Read the resource before sending the mutation
again under a new key.

A `POST` marked `@BodyCarriedRead` is a search whose criteria travel in the body. It is a read: it
keeps no record and no response, takes no `Idempotency-Key` and publishes no `409`. The one such
route is `POST /api/v1/members/search`. A read changes no state, with one explicit exception: a
search by identifier writes an audit row. The servlet filters act by method, so it still echoes an `Idempotency-Key` header and
refuses a malformed one with `400 invalid_idempotency_key`, with no other effect.

### Rate Limiting And Correlation

Every response includes:

```http
RateLimit-Limit: 100
RateLimit-Remaining: 99
RateLimit-Reset: 1721905200
X-Request-Id: 019f7d42-8db9-7ef7-9f5e-53211981bb54
```

429 responses also include `Retry-After`. Named policies distinguish platform reads and writes,
tenant reads and writes, and the dedicated `AUTH_SELECTION` policy for organisation and branch
selection. Full policy detail is in [rate limiting](../architecture/rate-limiting.md).

`RateLimit-Reset` is a Unix time in seconds (an integer), not a date. A `405` carries the `Allow`
header naming the methods the route supports (RFC 9110 section 15.5.6).

The OpenAPI document states, on every operation, the shared parts of this contract: the
`X-Request-Id` and `X-Correlation-Id` request headers, `Idempotency-Key` on every mutation, the
`401`, `403` and `429` any call may meet (and, where they apply, `400`, `404`, `409` and `422`) as
`application/problem+json`, and the response headers above. Dates are published as the
`dd-MM-yyyy` pattern, never `format: date`. See `docs/development/openapi-lint.md`.

`X-Request-Id` may be supplied by the client or generated by the server. A client value is
accepted only if it is 8 to 64 characters of `[A-Za-z0-9._-]`; any other value (spaces, quotes,
CR/LF, non-ASCII, too short or too long) is replaced by a generated UUIDv7, so the application
never echoes, logs, puts in the MDC or stores a rejected value (an error monitor such as Sentry
may still attach the raw request headers to an event it records, and a trace exporter records
the firewall's exception message, which holds a refused value, on the request's span). The one
id chosen
is echoed on success and error responses, used as the problem body's `request_id`, and carried in
the request context that audit events and posting requests record. A value carrying CR or LF does
not reach the application: the HTTP parser ends or refuses the header line there, and inside the
container Spring Security's firewall refuses the request with a `400` `request_rejected` problem
whose `request_id` (and `X-Request-Id` header) is a generated one.

`X-Correlation-Id` is optional and is never echoed in a response (the audit read API returns the
recorded `correlation_id`). It takes the same shape as `X-Request-Id`
(8 to 64 characters of `[A-Za-z0-9._-]`, #252) and, when accepted, is the `correlation_id` that
the MDC, audit events and posting requests record for an authenticated request.
When it is absent or any other value, the request id is used instead, and a rejected value is
never logged, put in the MDC, stored or echoed. The header is read only for an authenticated
request with an active organisation context: there a value carrying CR or LF is refused by the
firewall with the same `400` `request_rejected` problem, and on any other request it is never
read, so it is ignored.

## Endpoint Reference

The `Shape` column uses `page` for an `ApiPage<T>` collection, `item` for a single resource, and
`mutation` for state-changing operations.

### Protected-Resource Metadata

`GET /.well-known/oauth-protected-resource` (#253) is the RFC 9728 document the `401`
challenge's `resource_metadata` points at. It is **intentionally public and unversioned**, the
only route outside `/api/vN`: the standard fixes the path, and a client reads it before it has a
token. It is not in the OpenAPI document, since Spring Security's own filter serves it (ahead of
bearer authentication, the active-organisation filter and the rate limiter, though after the
security-header and CORS filters), not a controller.
A bearer token or context header sent with it is ignored. Only `GET` is served.

| Method | Path | Auth | Shape |
| --- | --- | --- | --- |
| `GET` | `/.well-known/oauth-protected-resource` | none | item |

`200`, `Content-Type: application/json`, exactly these members:

```json
{
  "resource": "https://api.finaxis.example",
  "authorization_servers": ["https://id.finaxis.example/realms/finaxis"],
  "bearer_methods_supported": ["header"]
}
```

- `resource`: `finaxis.security.protected-resource.resource`
  (`FINAXIS_PROTECTED_RESOURCE_URL`), the canonical origin (plus the request's path for a
  path-suffixed request, see below), lower-cased without a trailing `/` or
  the scheme's default port (`:443`, `:80`), so it reads like the challenge's URL. When it is set,
  **nothing in the request changes it**: no `Host`, `X-Forwarded-*` or `Forwarded` header, from a
  trusted proxy or not. When it is not set (production has no default; startup logs one `WARN`),
  `resource` falls back to Spring's value: the origin the request arrived with, as believed
  through the trusted-proxy list (#256). A set but invalid value fails startup.
- `authorization_servers`: the Keycloak issuer the JWT decoder trusts
  (`spring.security.oauth2.resourceserver.jwt.issuer-uri`); omitted if none is configured.
- `bearer_methods_supported`: `header` only; tokens in a query parameter or form body are not
  read.
- Absent on purpose: `tls_client_certificate_bound_access_tokens` (Spring's default claims `true`;
  the application does not bind tokens to client certificates) and `scopes_supported` (access is
  decided by application permission codes, not OAuth scopes).

RFC 9728 section 3.3 requires `resource` to be identical to the resource identifier the client
derived the metadata URL from, and a client to reject a mismatch. Spring also answers path-suffixed
requests (`/.well-known/oauth-protected-resource/<path>`), so `resource` keeps the request's path
after the well-known segment:

- `GET /.well-known/oauth-protected-resource` names the origin (`https://api.finaxis.example`);
- `GET /.well-known/oauth-protected-resource/api/v1/auth/me` names
  `https://api.finaxis.example/api/v1/auth/me`.

When the property is set, only that path comes from the request: scheme, host and port are always
the configured ones. A path that is not already normalised (dot segments) or does not parse is not
reflected: the document then names the bare origin, which such a client rejects. Unset, Spring's
request-derived value is used as is. The `401` challenge advertises the root URL, whose `resource`
is the origin; a client that called `https://api.finaxis.example/api/v1/...` and compares
literally would refuse it, so clients following the challenge are expected to match `resource` as
the origin of the API URLs they call (the RFC's section 5.1 example, Spring's own root default, and
what MCP-style clients do).

### Auth And Profile

Base path: `/api/v1/auth`.

| Method | Path                   | Summary                                           | Permission                    | Shape    |
|--------|------------------------|---------------------------------------------------|-------------------------------|----------|
| GET    | `/me`                  | Current user profile and effective access         | `iam.profile.read`            | item     |
| GET    | `/organisations`       | List available organisations                      | `auth.select_organisation`    | page     |
| GET    | `/branches`            | List available branches for selected organisation | `auth.select_branch`          | page     |
| POST   | `/select-organisation` | Select organisation                               | `auth.select_organisation`    | mutation |
| POST   | `/select-branch`       | Select or clear the active branch                 | service: `auth.select_branch` | mutation |

Every active membership holds the three codes in this table without a role, and a direct `DENY` does
not remove them ([ADR 0065](../adr/0065-built-in-sign-in-permissions.md)).

Available organisation discovery is context-free and requires only the bearer JWT:

```http
GET /api/v1/auth/organisations?page=0&size=25
Authorization: Bearer <token>
```

The response includes only active organisations where the authenticated user has an active
membership:

```json
{
  "items": [
    {
      "organisation_id": "11111111-1111-7111-8111-111111111111",
      "membership_id": "22222222-2222-7222-8222-222222222222",
      "tenant_code": "acme-corp",
      "display_name": "Acme Financial Services",
      "organisation_status": "ACTIVE",
      "membership_status": "ACTIVE"
    }
  ],
  "page": {
    "number": 0,
    "size": 25,
    "total_items": 1,
    "total_pages": 1,
    "has_next": false,
    "has_previous": false
  }
}
```

After selecting an organisation, clients can discover assigned active branches before calling
the branch-selection mutation:

```http
GET /api/v1/auth/branches?page=0&size=25
Authorization: Bearer <token>
X-Active-Organisation-Context: <context-token>
```

This endpoint requires the active organisation context and `auth.select_branch` permission. Its
paginated items contain `branch_id`, `branch_code`, `branch_name`, and `branch_status`. Each
branch is listed (and counted in `page.total_items`) once, however many ACTIVE assignment rows
(`HOME`, `OPERATE`, ...) the user holds on it, and only while the branch itself is `ACTIVE`.

Selection request and response:

```json
{
  "organisation_id": "11111111-1111-7111-8111-111111111111"
}
```

```json
{
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "membership_id": "22222222-2222-7222-8222-222222222222",
  "context_token": "opaque-signed-context-token",
  "context_header": "X-Active-Organisation-Context",
  "branch_id": null,
  "requires_branch_selection": true,
  "assigned_branch_ids": [
    "33333333-3333-7333-8333-333333333333"
  ]
}
```

`assigned_branch_ids` holds each ACTIVE assigned branch once. A user with exactly one distinct
ACTIVE branch is auto-selected (`branch_id` set, `requires_branch_selection` false) even when
that branch is held through several assignment rows, and a suspended or closed branch is not a
choice: with one ACTIVE and one SUSPENDED branch the ACTIVE one is auto-selected. With two or
more distinct ACTIVE branches `branch_id` is `null` and `requires_branch_selection` is true.

`POST /select-branch` takes an optional `branch_id`. A UUID selects that assigned branch. Omitting
it (`{}`) or sending `null` clears the selection (a blank or malformed `branch_id` is a `400`, it
never clears) and returns an institution-level context for any
user, including a single-branch user auto-selected by `select-organisation`:

```json
{
  "branch_id": "33333333-3333-7333-8333-333333333333"
}
```

```json
{
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "membership_id": "22222222-2222-7222-8222-222222222222",
  "branch_id": "33333333-3333-7333-8333-333333333333",
  "context_token": "opaque-signed-context-token",
  "context_header": "X-Active-Organisation-Context"
}
```

Clearing response (`{}` or `{"branch_id": null}`):

```json
{
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "membership_id": "22222222-2222-7222-8222-222222222222",
  "branch_id": null,
  "context_token": "opaque-signed-context-token",
  "context_header": "X-Active-Organisation-Context"
}
```

The response echoes the selected `branch_id`; after a clear the property is present with an
explicit `"branch_id": null` (like the `select-organisation` response above), never omitted.

Profile response example:

```json
{
  "user_id": "44444444-4444-7444-8444-444444444444",
  "keycloak_subject": "local.admin",
  "email": "admin@finaxis.test",
  "full_name": "Local Administrator",
  "organisation": {
    "id": "11111111-1111-7111-8111-111111111111",
    "code": "acme-corp",
    "name": "Acme Financial Services",
    "status": "ACTIVE",
    "country_code": "KE"
  },
  "membership": {
    "id": "22222222-2222-7222-8222-222222222222",
    "status": "ACTIVE"
  },
  "selected_branch": null,
  "branches": [
    {
      "id": "33333333-3333-7333-8333-333333333333",
      "code": "HQ",
      "name": "Head Office",
      "status": "ACTIVE"
    }
  ],
  "roles": [
    {
      "id": "55555555-5555-7555-8555-555555555555",
      "code": "TENANT_ADMIN",
      "name": "Tenant Administrator",
      "status": "ACTIVE"
    }
  ],
  "permissions": [
    "iam.profile.read"
  ],
  "permission_scopes": [
    {
      "code": "branch.suspend",
      "scope": "BRANCH",
      "branch_ids": ["33333333-3333-7333-8333-333333333333"]
    },
    {
      "code": "iam.profile.read",
      "scope": "TENANT"
    }
  ]
}
```

`organisation.country_code` is the ISO 3166-1 alpha-2 country the institution is registered in. A
telephone number stated without a `+` is read as one of that country.

`branches` and `roles` list each entry once and only while it is current: a branch appears only
while it is `ACTIVE` (a `SUSPENDED` or `CLOSED` branch is omitted, as it is from the selection
lists), and a role only while it is `ACTIVE` (a `DISABLED` or `ARCHIVED` role is omitted), however
many assignment rows (several branch assignment types, or the same role at tenant and branch
scope) connect them to the membership. `permissions` is unchanged: it is the effective set
the runtime authorises with, which already counts only ACTIVE roles and permissions.

`permission_scopes` (issue #175) says **where** each permission is held, which the flat list cannot:
`permissions` is narrowed to the selected branch (tenant-wide grants plus that branch's), so a
caller pinned to one branch never sees a grant that exists only on another. Each entry is
`{code, scope, branch_ids?}`:

- `scope: "TENANT"`: held across the tenant (a tenant-scope role assignment, or a direct `ALLOW`
  override, which is always tenant-wide). `branch_ids` is absent.
- `scope: "BRANCH"`: held only on the branches in `branch_ids` (ascending), through branch-scope
  role assignments. `branch_ids` is present only for this scope.

A code held both tenant-wide and on a branch is reported once, as `TENANT`. Only `ACTIVE` branches
count, the rule of #242: a grant held only on a suspended or closed branch is absent, and a
branch drops out of `branch_ids` as it leaves `ACTIVE`. A direct `DENY` override removes the code
altogether, as it does from `permissions`. The three sign-in codes (`auth.select_organisation`,
`auth.select_branch`, `iam.profile.read`) are always present, as `TENANT`. A membership that is not `ACTIVE` reports none. The
list is sorted by `code`, covers every `ACTIVE` branch whatever branch is selected, and is read
fresh on each request (never from the effective-permission cache). It is informational, like the
rest of the profile: authorisation still happens on the server per request and never trusts it.

### Branches

Base path: `/api/v1/branches`. List filters: `q`, `status`, `type`, `sort_by`, `sort_dir`,
`page`, `size`.

| Method | Path                      | Summary                              | Permission          | Shape    |
|--------|---------------------------|--------------------------------------|---------------------|----------|
| GET    | `/`                       | Search branches in the active tenant | `branch.view`       | page     |
| POST   | `/`                       | Create branch draft                  | `branch.create` + `branch.view` | mutation |
| GET    | `/{branch_id}`            | Get branch                           | `branch.view`       | item     |
| PATCH  | `/{branch_id}`            | Update branch                        | `branch.update` + `branch.view` | mutation |
| POST   | `/{branch_id}/submit`     | Submit branch draft                  | `branch.create` + `branch.view` | mutation |
| POST   | `/{branch_id}/activate`   | Approve and activate branch          | `branch.approve` + `branch.view` | mutation |
| POST   | `/{branch_id}/return`     | Return or withdraw a pending branch  | `branch.approve` (checker) or `branch.create` (maker) + `branch.view` | mutation |
| POST   | `/{branch_id}/suspend`    | Suspend branch                       | `branch.suspend` + `branch.view` | mutation |
| POST   | `/{branch_id}/reactivate` | Reactivate branch                    | `branch.reactivate` + `branch.view` | mutation |
| POST   | `/{branch_id}/close`      | Close branch                         | `branch.close` + `branch.view` | mutation |
| POST   | `/{branch_id}/discard`    | Discard a draft branch               | `branch.create` + `branch.view` | mutation |

#### Reading branches (target-aware, ADR 0030)

`GET /branches` and `GET /branches/{branch_id}` are authorised **at the branch they concern**, not
against the branch the caller is pinned to. The check is a **tenant-wide `branch.view` grant or a
`branch.view` grant on that branch** (a role assigned at `BRANCH` scope on it); the endpoint
carries no coarse `@PreAuthorize` gate, so the application-layer check is the only authorisation
and a caller with no grant at all still gets `403`.

- `GET /branches/{branch_id}`: a tenant-wide holder gets `404` for an unknown id. A branch-scoped
  holder gets `403` for a branch it holds nothing on and for an unknown id alike, so the response
  never reveals whether a branch exists (identical to the mutation routes). No grant: `403`.
- `GET /branches`: returns every branch the caller holds `branch.view` on (all of them for a
  tenant-wide grant). The restriction is part of the query, so `page.total_items`, `total_pages`
  and every page are exact for what the caller may see. No grant: `403`. Sort, filter and the
  `400` paging validation are unchanged.
- The selected branch keeps its meaning for what the caller *does*; it does not narrow what these
  reads see. A caller pinned to branch A whose only `branch.view` is scoped to branch B lists and
  gets B, and sees nothing of A unless granted.
- A grant scoped to a branch counts only while that branch is `ACTIVE` (issue #242). A
  branch-scoped holder no longer sees a `SUSPENDED`, `CLOSED` (or otherwise non-`ACTIVE`) branch:
  it is absent from `GET /branches` and `GET /branches/{branch_id}` answers `403`, as for any
  branch the caller holds nothing on; it is visible again once reactivated. A tenant-wide holder
  sees every branch whatever its status. The mutation routes apply the same target-branch check,
  so a branch-scoped holder cannot act on such a branch either (a reactivate is `403`
  `Missing permission: branch.view.`), while one that suspends or closes its `ACTIVE` branch still
  gets the branch back in the response.
- Platform routes (`/platform/tenants/{tenant_id}/branches`) are unchanged: the platform
  `branch.view` is checked in the platform organisation.

Create branch request and detail response:

```json
{
  "branch_code": "HEAD-OFFICE",
  "branch_name": "Head Office Branch",
  "branch_type": "HEAD_OFFICE",
  "parent_branch_id": null,
  "timezone": "Africa/Nairobi",
  "address": {
    "city": "Nairobi",
    "line_1": "Kenyatta Avenue"
  }
}
```

```json
{
  "id": "33333333-3333-7333-8333-333333333333",
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "branch_code": "HEAD-OFFICE",
  "branch_name": "Head Office Branch",
  "branch_type": "HEAD_OFFICE",
  "parent_branch_id": null,
  "status": "ACTIVE",
  "timezone": "Africa/Nairobi",
  "address": {
    "city": "Nairobi",
    "line_1": "Kenyatta Avenue"
  },
  "opened_on": "25-07-2026",
  "closed_on": null,
  "status_reason": null,
  "created_at": "2026-07-25T08:00:00Z",
  "updated_at": "2026-07-25T08:10:00Z"
}
```

`timezone` is **optional on create** (#276), on the tenant route and on
`POST /platform/tenants/{tenant_id}/branches`. Named, it must be an IANA region id spelled exactly
as the JDK lists it (`Africa/Nairobi`, `UTC`, `Etc/GMT-3`): an unknown id or a raw offset
(`+03:00`, `UTC+3`) is `422 invalid_operation` with the detail `timezone must be an IANA time-zone
id, for example Africa/Nairobi.`, and a blank one is `400 validation_failed`; nothing is written
either way. Absent, the branch takes the tenant's `default_timezone` setting, or else the
organisation's own `timezone`, and the detail response shows the zone stored. Before #276 create
required the field but did not check it. See
[tenant settings](../operations/tenant-settings.md#the-default-time-zone).

`address` is a free-form map of string values: the detail response (tenant and platform `GET
/branches/{branch_id}`, and every lifecycle response that returns the detail) echoes exactly the
keys and values that were stored on create. A stored value that cannot be read back as such a map
is answered as `{}` rather than failing the read.

#### Update branch

`PATCH /api/v1/branches/{branch_id}` changes a branch's name, parent, timezone or address in place
and answers `200` with the branch detail above, so the response carries the stored address and the
`opened_on`/`closed_on` dates.

```json
{
  "branch_name": "Riverside Branch",
  "parent_branch_id": "33333333-3333-7333-8333-333333333333",
  "timezone": "Africa/Kampala",
  "address": { "city": "Kampala", "line_1": "3 Lake Road" }
}
```

- **Partial update.** Every field is optional and an absent field is unchanged. At least one must
  be present: `{}` is `400 validation_failed` and a missing body is `400 invalid_json`. A
  supplied `address` **replaces** the stored map as a whole; it is not merged key by key.
- **Clearing the parent.** `parent_branch_id` is the one field with a "none" value: an explicit
  JSON `null` detaches the branch from its parent, while leaving the key out keeps the parent. For
  the other fields `null` is the same as absent.
- **Not updatable.** `branch_code` and `branch_type` are fixed once created; sending either is
  `400 invalid_json` (unknown field), as is any other unknown field. Status changes only through
  the lifecycle routes.
- **State gate.** Only a `DRAFT` or `ACTIVE` branch can be updated (`409 conflict` otherwise:
  `PENDING_APPROVAL`, `SUSPENDED`, `CLOSED`, `ARCHIVED`). `DRAFT` is allowed so a draft returned
  for changes (ADR 0029) can be amended by its maker. The update does not change the status and
  is not an FSM transition.
- **Validation.** `branch_name` is 2-100 characters and not blank (`400 validation_failed`);
  `timezone` must be an IANA region id, as on create (`422 invalid_operation`; a raw offset is
  refused since #276). `parent_branch_id` must be a
  branch of the same organisation (`404 resource_not_found` otherwise, as on create), must not be
  the branch itself, and must not be a descendant of it (`422 invalid_operation`), and must not be
  `CLOSED` or `ARCHIVED` (`409 conflict`: closing refuses a branch with active children, so this
  is the same business rule, reported the way a closure guard reports it). The check applies to a
  `DRAFT` branch too; create itself only requires that the parent exists. Moving a branch
  serialises with other parent changes in the tenant, so two concurrent moves cannot together
  form a cycle.
- **Permission.** `branch.update` (#203), a dedicated code: `branch.create` alone is `403`, so a
  maker-only role cannot edit a live branch with no checker. Migration `V19` seeds it and copies it
  to every role that held `branch.create` at the time, so existing callers keep access; revoke
  `branch.update` to take it away. It is checked in the application service against the **target
  branch** whatever branch the caller has selected, then a missing or foreign branch is `404`
  (after the permission, so a caller without it learns nothing about which ids exist), then the
  state is checked (`409`).
- **Audit and idempotency.** Writes a `branch.update` audit row whose metadata lists the changed
  field **names** (`changedFields`, for example `branch_name,address`) and never their values.
  Accepts an optional `Idempotency-Key`; a replay returns the stored response and applies the
  update once. The row version is incremented by each update, and a status change that commits
  first makes the update `409` rather than overwriting it.

The response is the branch detail produced by the same gated read as `GET /branches/{branch_id}`
at the branch the update was checked against (so a branch-scoped editor sees the branch it
edited).

The platform route has no equivalent: a platform administrator creates, submits and activates a
tenant's branch but does not edit it.

#### Approving a branch (`activate`)

`POST /branches/{branch_id}/activate` (tenant) and
`POST /platform/tenants/{tenant_id}/branches/{branch_id}/activate` (platform checker) share one
maker-checker rule. The order is: the permission (403), the branch (404), on the platform route
the window (409), the maker-checker rule (403), then the tenant state (409) and the branch state
(409):

- `403 lifecycle.approver_is_branch_maker` ("The approver cannot be the branch's creator or
  submitter.") when the approver **created** the branch, and, on the platform route, when it
  **submitted** it. A tenant submitter is not refused (ADR 0028). Before #156 this was the generic
  `forbidden`, which a missing permission also answers.
- `403 lifecycle.approver_is_branch_modifier` when the approver **amended** the branch, on either
  route: anyone with a successful `branch.update` audit event on it, however many amends came
  later (the row's `updated_by` is not used: a checker's return and every submit stamp it, so at
  approval time it is always the submitter). The checker who only *returned* the draft amended
  nothing and may approve its resubmission. An amender whose edit was later overwritten is still
  refused, so a tiny tenant may need a third person or the platform checker.
- `409 lifecycle.platform_checker_closed`, `409 conflict` (tenant not `ACTIVE`, branch not
  `PENDING_APPROVAL`) as before.

Each of the two maker-checker refusals writes a `DENIED`, `HIGH` audit row (action
`branch.activate`, resource the branch, `branch_id` the target branch rather than the caller's
pinned one, reason the response code: `lifecycle.approver_is_branch_maker` or
`lifecycle.approver_is_branch_modifier`) in
its own transaction, so the request's rollback does not take it (#251, as the tenant decisions
do). A refusal earlier in the order (permission, 404, window) writes none. Until #251 these
refusals left no audit row. An audit search on `action=branch.activate` therefore also returns
refused attempts; add `outcome=SUCCESS` for activations only.

`opened_on` and `closed_on` are business dates (`dd-MM-yyyy`) taken from the tenant's current
business date, never the wall clock, and are `null` until they apply:

- `opened_on` is set when the branch first becomes `ACTIVE`, including the head office that tenant
  approval activates. A suspend and reactivate does not move it.
- `closed_on` is set when the branch is `CLOSED`. `CLOSED` only moves on to `ARCHIVED`, so it is
  never cleared. A discarded draft (below) has a `closed_on` and no `opened_on`.

Branches that predate this behaviour were backfilled once, best-effort, by migration `V18`: where
a date was still `null`, it is the day of the branch's earliest transition into `ACTIVE` (or
`CLOSED`) in the organisation's timezone. Those dates are approximate (the day the transition was
recorded, not the business date at that moment), and a branch with no such transition on record
keeps `null`. Dates stamped by the application are exact.

#### Return or withdraw a pending branch

`POST /api/v1/branches/{branch_id}/return` sends a branch that is `PENDING_APPROVAL` back to
`DRAFT` ([ADR 0029](../adr/0029-approval-model-per-resource-extensions.md), issue #180) and answers
`200` with the branch detail (`status` `DRAFT`, `status_reason` the reason). The body is required:

```json
{ "reason": "Branch name has a typo." }
```

`reason` is 3 to 500 characters and not blank. A missing or unreadable body, or an absent or `null`
`reason`, is `400 invalid_json`; a blank or out-of-range `reason` is `400 validation_failed`.
There is no `422`. Validation runs when the body is bound, before any permission or existence
check.

One route serves two intents, told apart by **who the caller is** relative to the branch, never by
a flag in the request:

| Intent | Caller | Permission | Audit rows |
|--------|--------|------------|------------|
| **Withdraw** | the branch's creator, or the actor of its latest `SUBMIT` | `branch.create` | `branch.return_for_changes` (FSM) and `branch.withdraw`, both with the reason |
| **Return for changes** | anyone else | `branch.approve` | `branch.return_for_changes` (FSM) |

- **No new permission code.** A creator who also holds `branch.approve` is still a maker for this
  branch, so is classified as withdrawing and needs `branch.create`. A creator or submitter who has
  since lost `branch.create` cannot withdraw, but a non-maker holding `branch.approve` can still
  return the branch.
- **Maker-checker.** Returning is the one decision a maker may take on their own branch: it hands
  the branch back to them and can never activate anything. The creator rule (and, on the platform
  route, the submitter rule) keeps applying to every later `ACTIVATE`; a branch the creator drafted
  cannot be activated by the creator however many times it loops. Anyone who amended the
  draft is barred too (`403 lifecycle.approver_is_branch_modifier`); the checker who returned it
  is not, unless they also amended it.
- **Check order.** The permission asked depends on the caller, so the caller is classified first
  (reading `created_by` and the latest submitter, scoped to the path organisation; a branch absent
  from it has neither, so it classifies as a return and a missing branch looks the same as another
  tenant's). Then: the permission for that intent against the **target branch** (`403`, before any
  existence signal); the branch (`404`); the organisation state (`409`); the branch state (`409`).
- **State.** Only `PENDING_APPROVAL` can be returned; `DRAFT`, `ACTIVE`, `SUSPENDED`, `CLOSED` and
  `ARCHIVED` answer `409 conflict` and change nothing. The branch keeps its code, its parent and
  its `created_by`, and **the code stays taken** (`uq_branch_organisation_code` ignores status), so
  a withdrawn branch is amended, not recreated.
- **Organisation state.** The tenant must be `ACTIVE` or `PROVISIONING`, as for creating or
  platform-submitting a branch (`409`, or `404` for no such organisation); a `SUSPENDED` or
  `DEPROVISIONING` tenant is frozen. Permission resolution already refuses a tenant caller whose
  organisation is not `ACTIVE` (`403`), so the `409` is the platform route's in practice.
- **Amend and resubmit.** A returned branch is a `DRAFT`: `PATCH /api/v1/branches/{branch_id}`
  (see [Update branch](#update-branch)) amends it, for a caller holding `branch.update`, and
  `POST .../submit` resubmits it. `submit` is unchanged, so the submitter of the new request is
  whoever resubmits.
- **Events.** None.
- **Response and idempotency.** The caller needs `branch.view` at the target branch in addition to
  `branch.approve` or `branch.create` (the named 403 above); a role holding only the mutation code
  is refused before anything changes. The route
  accepts an optional `Idempotency-Key`; a replay returns the stored response and returns the
  branch once.

The platform route is `POST /api/v1/platform/tenants/{tenant_id}/branches/{branch_id}/return`
(see [Platform Tenant Branches](#platform-tenant-branches)).

#### Discard a draft branch

`POST /api/v1/branches/{branch_id}/discard` abandons a branch that is a `DRAFT`
([ADR 0036](../adr/0036-discard-a-draft-branch.md), issue #222): it moves to `CLOSED` through its
own `DISCARD` transition and answers `200` with the branch detail (`status` `CLOSED`,
`status_reason` the reason, `closed_on` the tenant's business date, `opened_on` `null`). The body
is required, as for `return` and `close`:

```json
{ "reason": "Created against the wrong organisation." }
```

`reason` is 3 to 500 characters and not blank. A missing or unreadable body, or an absent or `null`
`reason`, is `400 invalid_json`; a blank or out-of-range `reason` is `400 validation_failed`.
Validation runs when the body is bound, before any permission or existence check.

- **Permission: `branch.create`, plus its view `branch.view`**, both against the **target branch**
  (`403` naming the first missing code, before any existence signal), as for submit and withdraw.
  No new code and no migration. A grant scoped to a branch counts only while that branch is
  `ACTIVE`, so a draft is discarded by a tenant-wide holder.
- **Check order.** Permission (`403`); the branch in the path organisation (`404`); the organisation
  state, which must be `ACTIVE` or `PROVISIONING` (`409`; permission resolution already refuses a
  tenant caller whose organisation is not `ACTIVE` with `403`); the head office (`409
  lifecycle.head_office_branch_protected`: the bootstrap seeds it as a draft and tenant approval
  activates it); then the branch state and the closure guard (`409`).
- **State.** Only `DRAFT` can be discarded; `PENDING_APPROVAL` (withdraw it first), `ACTIVE`,
  `SUSPENDED`, `CLOSED` and `ARCHIVED` answer `409 conflict` and change nothing. A draft with an
  `ACTIVE` child branch, or an active assignment, is `409` with a message that says to close or
  re-parent the child (or reassign) "before discarding this branch".
- **The code stays taken.** The discarded branch keeps its `branch_code` and
  `uq_branch_organisation_code` ignores status, so creating a branch with that code is `409
  conflict`, as it is for any closed branch. It is not freed, and there is no hard delete.
- **Audit and log.** One FSM row, action `branch.discard`, with the reason and the actor, and one
  `branch_transition_log` row named `DISCARD` (`DRAFT` to `CLOSED`), which tells a branch that never
  opened from one that was closed. No service row repeats it (ADR 0031).
- **Events.** None, as for every branch transition.
- **Response and idempotency.** The route accepts an optional `Idempotency-Key`; a replay returns
  the stored response and discards the branch once. A fresh key against the now-closed branch is
  `409`. A discarded branch can still be archived like any closed one.

There is no platform route for discard.

### Platform Tenant Administration

Base path: `/api/v1/platform/tenants`. List filters: `q`, `status`, `country`,
`created_from`, `created_to`, `include_platform`, `sort_by`, `sort_dir`, `page`, `size`.

`GET /` leaves the reserved `PLATFORM` organisation out, and `total_items` with it, so a client sees
only tenants and no short page (#160). `include_platform=true` lists it; reading it by id
(`GET /{tenant_id}`) is unaffected. A tenant caller's own search never lists it.

| Method | Path                           | Summary             | Permission                   | Shape         |
|--------|--------------------------------|---------------------|------------------------------|---------------|
| POST   | `/`                            | Create tenant draft | `tenant.create` + `tenant.view` | mutation      |
| GET    | `/`                            | Search tenants      | `tenant.view`                | page          |
| GET    | `/{tenant_id}`                 | Get tenant          | `tenant.view`                | item          |
| PATCH  | `/{tenant_id}`                 | Amend tenant draft  | `tenant.update_draft` + `tenant.view` | mutation      |
| POST   | `/{tenant_id}/submit`          | Submit tenant draft | `tenant.submit_for_approval` + `tenant.view` | mutation      |
| POST   | `/{tenant_id}/approve`         | Approve tenant      | `tenant.approve` + `tenant.view` | mutation, 202 |
| POST   | `/{tenant_id}/reject`          | Reject tenant draft | `tenant.reject` + `tenant.view` | mutation      |
| POST   | `/{tenant_id}/return`          | Return to draft     | `tenant.reject` + `tenant.view` | mutation      |
| POST   | `/{tenant_id}/suspend`         | Suspend tenant      | `tenant.suspend` + `tenant.view` | mutation      |
| POST   | `/{tenant_id}/reactivate`      | Reactivate tenant   | `tenant.reactivate` + `tenant.view` | mutation      |
| POST   | `/{tenant_id}/deprovision`     | Deprovision tenant  | `tenant.deprovision` + `tenant.view` | mutation      |
| POST   | `/{tenant_id}/bootstrap/retry` | Retry bootstrap     | `tenant.bootstrap_retry` + `tenant.view` | mutation      |

Every route here authorises in `OrganisationProvisioningService`, inside the mutation
transaction and before any existence signal: the mutation code with `tenant.view` in the platform
organisation (a named `403`, `Missing permission: tenant.view.`), then the platform-organisation
refusal below, then the tenant (`404`) and the state (the ADR 0028 window does not apply to tenant
decisions). The `@PreAuthorize` gate stays the coarse one. Every `{tenant_id}` mutation answers
with the same gated detail `GET /{tenant_id}` returns, `bootstrap_status` and
`bootstrap_failure_code` included, read at `tenant.view`; create answers its own draft result.

Every `{tenant_id}` mutation above (`PATCH`, `submit`, `approve`, `reject`, `return`, `suspend`,
`reactivate`, `deprovision`, `bootstrap/retry`) answers
**`409` `lifecycle.platform_organisation_protected`** when `{tenant_id}` is the reserved platform
organisation (`00000000-0000-0000-0000-000000000000`), with the detail "The platform organisation
cannot be suspended, deprovisioned or otherwise changed through the tenant lifecycle.", and changes
nothing; the refused attempt is recorded as a `DENIED` audit event. It follows the permission
check (`403`) and precedes any existence or state check; the platform branch and user routes
under a tenant still answer `404` for it. See
[the platform organisation is never a tenant](../security/authorization-model.md#the-platform-organisation-is-never-a-tenant).

`POST /` (create draft) and `PATCH /{tenant_id}` (amend draft) answer **`409 conflict`** with the
detail "A tenant with that tenant code already exists." when `tenant_code` is held by another
organisation, and change nothing: no new row on create, the draft untouched on amend (an amend that
keeps the draft's own code is not a clash). The lookup is a courtesy; two concurrent requests that
both pass it get the same `409` from the database's unique index on the loser (#211; both were a
`500`).

`suspend`, `reactivate` and `deprovision` on a tenant id that does not exist are
`404 resource_not_found` (#207); `suspend` used to be a `500`, the other two a `409`. The permission
check runs first, so a caller without the route's permission gets `403` for any id, known or not,
and the reserved platform organisation id still answers `409` as above.

`POST /{tenant_id}/approve` takes an optional decision remark, see
[Decision remarks](#decision-remarks). `POST /{tenant_id}/return` takes a required reason, see
[Return tenant for changes](#return-tenant-for-changes).

**Who may decide a pending tenant (#221).** `approve`, `reject` and `return` are checker
decisions, and the tenant mirrors the branch rule
([Approving a branch](#approving-a-branch-activate)). After the permission, the platform
organisation refusal and the tenant lock, each refuses, before any state check and changing
nothing:

- `403 lifecycle.approver_is_tenant_maker` ("The checker cannot be the tenant's requester or
  submitter.") when the caller **requested** the draft or **submitted** the current submission,
  on all three routes;
- `403 lifecycle.approver_is_tenant_modifier` ("The checker cannot be someone who amended the
  tenant.") on `approve` and `reject` when the caller **amended** the draft: anyone with a
  successful `organisation.amend_draft` audit event on the tenant, however many returns, amends
  and resubmissions came later. A checker who only *returned* the tenant amended nothing and may
  decide its resubmission; an amender may still `return` it, as a branch amender may, since
  returning approves nothing.

Each refusal writes a `DENIED`, `HIGH` audit row (action `organisation.approve`,
`organisation.reject` or `organisation.return_for_changes`, reason the code) in its own
transaction, so the request's rollback does not take it. Until #221 a maker was refused with the
generic `403 forbidden`, and `reject` had no maker or amender rule at all.

`base_currency_code` is the tenant's functional currency for every future journal line, so create
and amend validate it against the ledger's own currency authority and not only against its shape:
beyond the `^[A-Z]{3}$` pattern the request body enforces as a `400`, it must be an ISO 4217 code
the JDK knows **and** must have a minor unit, which refuses `XXX` and the metals `XAU`, `XAG`,
`XPD` and `XPT`. A rejection is `422` with code `accounting.currency_invalid` - deliberately
accounting's own code, so provisioning and a posting refuse the same string identically.

A posting refuses these codes too, but not always under the same code: an unknown code such as
`ZZZ` fails as `accounting.currency_invalid`, while `XXX` and the metals are known to the JDK and
instead fail per-amount as `accounting.amount_precision_exceeded`, because no amount can be
expressed at a minor unit they do not have. Refusing them at provisioning is what stops a tenant
reaching that state at all.

`initial_settings` is the same tenant-setting surface as `PUT /api/v1/tenant/settings/{key}`, and
answers to the same catalogue: each key must be one the catalogue defines, each value must satisfy
that key's type rule, and each value is stored in the catalogue's canonical form under its declared
`value_type`, except a `base_currency` entry, which is checked and not stored (below). An unknown
key or an invalid value is `422`, with the key's own error code - so
`{"base_currency": "XAU"}` is refused here with `accounting.currency_invalid`, the code a posting
gives the same string. A `base_currency` entry must also equal `base_currency_code` once
canonicalised (`" kes "` matches `KES`); a different currency is `422 invalid_operation`, because
the draft's own column is the one the ledger reads and no second currency can be chosen. An equal
entry is accepted and not stored, because the column carries it. This is a
create input only: an amend refuses a non-empty `initial_settings` with `422 invalid_operation`
(see [Amend](#amend-tenant-draft)), and tenant settings after creation go through
`PUT /api/v1/tenant/settings/{key}`, where `base_currency` is a read-only mirror and is refused.

`legal_name` and `registration_number` have **presence semantics** on the amend route
(`PATCH /{tenant_id}`): an absent key leaves the stored value unchanged, an explicit JSON `null`
clears it, and a string sets it. `legal_name` is at most 100 characters and `registration_number`
at most 50; a longer value is `400 validation_failed` and changes nothing. Create takes them as
before. An amend that omits both keeps a tenant's legal identity, so a maker who corrects only the
display name does not erase it.

<a id="amend-tenant-draft"></a>

**Amend (`PATCH /{tenant_id}`).** An amend does not need an administrator. Its request is the
tenant's draft fields, and the rules for the optional parts are:

- `admin` is **optional**. Absent (or an explicit `null`) leaves the stored administrator draft
  (email, username, display name, phone and the invite flag) exactly as it is. When sent, it is a
  **full replace** of that draft, and `send_application_invite` must be stated: omitting it inside
  `admin` is `400 validation_failed`, so an omitted flag can never reset a stored `true` to `false`.
- `initial_settings` is refused with `422 invalid_operation` when it holds any key. An empty `{}` is
  accepted and changes nothing.
- `business_date` is applied when it holds a value (#271): it sets the date the tenant opens on,
  creating the row when the draft has none. Absent or an explicit `null` changes nothing. A draft
  that never names a date has **none** until approval, which derives it from the timezone the tenant
  then has, so a timezone amended on the draft needs no business date. A date named on create or
  amend is kept as stated. Drafts created before this change were seeded a derived date at create;
  amend them with `business_date` if their timezone changed.
- `regulatory_pack_code` (#512, ADR 0060 W2) names the regulatory pack the tenant is bound to. It is
  optional on create and amend, and the tenant detail echoes it. It is the pack in force on the
  tenant's business date. Otherwise, while the tenant is still `DRAFT`, `PENDING_APPROVAL` or
  `PROVISIONING`, it is the pending binding's pack (a draft may carry a business date, and its
  pending pack shows either way). Any other tenant (`ACTIVE`, `SUSPENDED`, `REJECTED`) shows `null`
  until a binding is in force, so an unapproved pack of an active tenant is not shown. A pending
  change of a bound tenant is not shown. Any `tenant.view` holder sees
  the code on `GET /api/v1/tenant` (low sensitivity; the owner may tighten this). Refusals, all
  `4xx` and fixed text:
  - `regulatory.market_not_deployed` (422): the `country_code` is not in
    `finaxis.deployment.markets`. Checked on create and amend whether or not a pack is named.
  - `regulatory.binding_pack_not_found` (422), `regulatory.binding_pack_retired` (422) and
    `regulatory.binding_market_mismatch` (422): the named pack is unknown, retired, or of another
    market than `country_code`.
  - `regulatory.binding_pack_change_not_requester` (403): an amend names a different pack while a
    binding is pending, and the amender is not the pending binding's requester.
  - `regulatory.binding_pending_exists` (409): a concurrent request raced this one.
  - `regulatory.binding_required` (409) on `POST .../submit` and `POST .../approve`: the tenant has
    no pending binding (a tenant submitted before #512 needs a pack amended in; see
    `docs/operations/tenant-provisioning.md`, "Regulatory pack").

  A market or pack that is refused on amend writes nothing. Pack changes after approval are not
  routed yet (#513).

A refused amend writes nothing: the draft, its administrator and its settings stay as they were.
Amend without `admin`:

```json
{
  "tenant_code": "acme-corp",
  "display_name": "Acme Financial Services (renamed)",
  "country_code": "KE",
  "base_currency_code": "KES",
  "timezone": "Africa/Nairobi",
  "regulatory_pack_code": "KE-SASRA-NWDT"
}
```

On create and amend, `timezone` follows the same rule as a branch's (#276): an IANA region id
spelled exactly as the JDK lists it. An unknown id or a raw offset (`+03:00`, `UTC+3`) is
`422 invalid_operation`; `Etc/GMT-3` names a fixed offset. A draft stored with an offset before
#276 keeps it until it is amended.

Tenant draft request and response:

```json
{
  "tenant_code": "acme-corp",
  "display_name": "Acme Financial Services",
  "legal_name": "Acme Financial Services Limited",
  "registration_number": "REG-123456",
  "country_code": "KE",
  "base_currency_code": "KES",
  "timezone": "Africa/Nairobi",
  "regulatory_pack_code": "KE-SASRA-NWDT",
  "admin": {
    "email": "admin@acme.test",
    "username": "admin",
    "display_name": "Initial Administrator",
    "phone_e164": "+254700000000",
    "send_application_invite": true
  },
  "initial_settings": {
    "base_currency": "KES"
  },
  "business_date": "25-07-2026"
}
```

```json
{
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "status": "DRAFT"
}
```

Tenant detail response:

```json
{
  "id": "11111111-1111-7111-8111-111111111111",
  "tenant_code": "acme-corp",
  "display_name": "Acme Financial Services",
  "legal_name": "Acme Financial Services Limited",
  "registration_number": "REG-123456",
  "country_code": "KE",
  "base_currency_code": "KES",
  "timezone": "Africa/Nairobi",
  "regulatory_pack_code": "KE-SASRA-NWDT",
  "status": "ACTIVE",
  "status_reason": "KYC pack reviewed.",
  "bootstrap_status": "COMPLETED",
  "bootstrap_failure_code": null,
  "created_at": "2026-07-25T08:00:00Z",
  "updated_at": "2026-07-25T08:20:00Z",
  "admin": null
}
```

`admin` is the initial administrator as drafted (`email`, `username`, `display_name`, `phone_e164`,
`send_application_invite`: the fields `PATCH` takes), so an amend form can be pre-filled (#271). It
is personal data and is **always present, `null` unless all of these hold**: the route is a platform
route (never `GET /api/v1/tenant`), the tenant is a `DRAFT`, and the caller holds
`tenant.update_draft` in the platform organisation. A viewer with `tenant.view` alone, a tenant
caller, and any detail of a submitted, active or later tenant see `null`, and no permission is named.

`status_reason` is the reason recorded by the tenant's **last transition**, so a maker can read why
a tenant was returned to draft. It is **always present** and nullable: `null` when the last
transition recorded none, never omitted. An amend keeps it and the next transition (the
resubmission) replaces it, while the transition log and the audit trail keep the history. Every
route that answers a `TenantDetailResponse` carries it: the platform tenant detail, the tenant
detail that each platform mutation other than create returns, and the tenant's own
`GET /api/v1/tenant`, so the maker of a returned tenant and the tenant itself read the same value.
Its OpenAPI schema is a required, nullable string.

`legal_name` and `registration_number` are exposed on the same detail responses (the platform
tenant detail and `GET /api/v1/tenant`) as additive, nullable strings. Like `status_reason` they are
**always present**: `null` when no value is recorded, never omitted. The administrator's email and
phone are not exposed on any tenant response.

#### Return tenant for changes

`POST /api/v1/platform/tenants/{tenant_id}/return` sends a tenant that is `PENDING_APPROVAL` back
to `DRAFT` ([ADR 0029](../adr/0029-approval-model-per-resource-extensions.md), issue #181) and
answers `200` with the tenant detail (`status` `DRAFT`, `status_reason` the reason). The body is
required:

```json
{ "reason": "Registration number has a typo." }
```

`reason` is 3 to 500 characters and not blank. A missing or unreadable body, or an absent or `null`
`reason`, is `400 invalid_json`; a blank or out-of-range `reason` is `400 validation_failed`. There
is no `422`. Validation runs when the body is bound, before any permission or existence check.

- **Permission.** `tenant.reject`, the existing permission for the checker's non-approving
  decision, together with `tenant.view`, checked in the platform organisation by the application
  service. No new code.
- **Checker only.** The caller must be neither the tenant's requester nor the actor of its current
  submission (the rule `approve` and `reject` apply, `403 lifecycle.approver_is_tenant_maker`), and
  not the system actor. An amender may return a tenant. A maker cannot withdraw a tenant through
  this route: a tenant has no maker-side withdraw, a maker amends a `DRAFT` only, and since #221 a
  maker can no longer reject their own submission either.
- **Check order.** The permission (`403`, before any existence signal); the platform organisation
  (`409` `lifecycle.platform_organisation_protected`, before any lock or read); the tenant (`404`
  for an unknown id); the maker-checker rule (`403 lifecycle.approver_is_tenant_maker`); the state
  (`409`).
- **State.** Only `PENDING_APPROVAL` can be returned; any other state, including `REJECTED`, answers
  `409 conflict` and changes nothing. `reject` is unchanged and stays terminal, and the tenant
  code of a rejected tenant stays reserved (#172, ADR 0037): `reject` is the deliberate "start
  over" and `return` the recoverable path, so a rejected tenant's name is reused only under a new
  code.
- **Bootstrap record.** The initial-administrator record becomes a draft again, as `reject` leaves
  it: status `DRAFT`, `submitted_by`/`submitted_at` and `approved_by`/`approved_at` cleared,
  `requested_by` and the administrator block untouched, in the same transaction.
- **Amend and resubmit.** A returned tenant is a `DRAFT`: `PATCH /{tenant_id}` amends it, and
  replaces the administrator block when `admin` is sent (optional on amend, see
  [Amend](#amend-tenant-draft)), and `POST /{tenant_id}/submit` resubmits it; `submit` is
  unchanged, so the submitter of the new request is whoever resubmits. The maker-checker rule and
  the `lifecycle.approver_is_initial_administrator` refusal are read from the record at approval,
  so they hold across the loop: the requester and the new submitter cannot approve, and if the
  amended administrator is the account of whoever approves, that approval is refused. Anyone who
  amended the draft in any loop can neither approve nor reject it
  (`403 lifecycle.approver_is_tenant_modifier`, #221). The checker who only returned a tenant is
  not a maker and may approve a later resubmission; so may the earlier submitter, who is not the
  submitter of the current request (an accepted consequence of reading the rule from the record at
  approval). A returned tenant cannot be
  approved until it is resubmitted (`409`). Approve, return, reject, submit and amend each lock the
  tenant row before they read the record or the state, so a decision racing another is judged
  against whatever the other committed (ADR 0029, "Locking rule").
- **System actor.** The system actor is refused with `422 invalid_operation`; this is effectively
  unreachable, because the permission check runs first and a sentinel actor holds no platform grant.
- **Events.** None.
- **Audit.** The FSM writes `organisation.return_for_changes` with the reason.
- **Response and idempotency.** The caller needs `tenant.view` in the platform organisation in
  addition to `tenant.reject` (the named 403 above); a role holding only `tenant.reject` is refused
  before anything changes. The route accepts an optional
  `Idempotency-Key`; a replay returns the stored response and returns the tenant once.

### Platform Tenant Branches

Base path: `/api/v1/platform/tenants/{tenant_id}/branches`. List filters: `q`, `status`,
`type`, `sort_by`, `sort_dir`, `page`, `size`.

| Method | Path                    | Summary                                            | Permission        | Shape    |
|--------|-------------------------|----------------------------------------------------|-------------------|----------|
| GET    | `/`                     | Search branches for a platform-selected tenant     | `branch.view`     | page     |
| POST   | `/`                     | Create branch draft for a platform-selected tenant | `branch.create` + `branch.view` | mutation |
| GET    | `/{branch_id}`          | Get tenant branch                                  | `branch.view`     | item     |
| POST   | `/{branch_id}/submit`   | Submit a tenant branch draft for approval          | `branch.create` + `branch.view` | mutation |
| POST   | `/{branch_id}/activate` | Activate a tenant branch as platform checker       | `branch.approve` + `branch.view` | mutation |
| POST   | `/{branch_id}/return`   | Return a pending tenant branch to draft, or withdraw it | `branch.approve` (checker) or `branch.create` (maker) + `branch.view` | mutation |

The create request and branch responses use the same fields as tenant-facing branches. Every
permission above is checked in the **platform** organisation only: no tenant membership or tenant
role is needed, and a draft can be created while the tenant is `PROVISIONING` or `ACTIVE`
(404 for no such tenant, 409 for any other state). Submit and activate return the branch and
require the path tenant to own `branch_id` (404 otherwise; the platform organisation is never a
valid `tenant_id`). The optional body of submit and activate is validated (`reason` at most 500
characters, otherwise 400 `validation_failed`). The caller needs the mutation permission **and
`branch.view`**, both in the platform organisation (the named 403 above). Submit needs an `ACTIVE`
or `PROVISIONING` tenant (409 otherwise); activation needs an `ACTIVE` tenant and a platform actor
that neither created, submitted nor amended the
branch (403; `lifecycle.approver_is_branch_modifier` for an amender; each refusal is audited
`DENIED` as on the tenant route, see [Approving a branch](#approving-a-branch-activate)).
Submit and activate are also bounded: **409 `lifecycle.platform_checker_closed`** once the tenant
has an `ACTIVE` branch that the system actor did not create (the bootstrap head office does not
count). See
[Platform checker while a tenant has no approvers of its own](#platform-checker-while-a-tenant-has-no-approvers-of-its-own).

`return` takes the required `{"reason": "..."}` body and behaves as the tenant route
([Return or withdraw a pending branch](#return-or-withdraw-a-pending-branch)), with the permission
checked **in the platform organisation**: a platform actor who is neither the creator nor the
latest submitter **returns as the audited platform checker** (`branch.approve`) and is bounded
exactly like activation (**409 `lifecycle.platform_checker_closed`** once the tenant has its own
`ACTIVE` branch); one who is the creator or latest submitter **withdraws** (`branch.create`), which
is not bounded, because taking back one's own request grants nothing. A platform withdrawal writes
`branch.withdraw` with no `checkerScope`; only a return as a checker writes
`branch.return_for_changes_as_platform_checker` with `checkerScope = PLATFORM`. The check order is
the permission, then `404` for the platform organisation as `tenant_id`, then `404` for a branch
outside the path tenant, then (checker only) the window, then the tenant state (`ACTIVE` or
`PROVISIONING`, else `409`), then the branch state (`409`).

Platform branch submit, activate and return answer with the branch detail produced by the same
gated read as `GET /platform/tenants/{tenant_id}/branches/{branch_id}` (`branch.view` in the
platform organisation, bound to the path tenant), so there is no permission-free read-back.

### Platform Tenant Memberships

Base path: `/api/v1/platform/tenants/{tenant_id}/memberships`.

| Method | Path                        | Summary                                         | Permission     | Shape    |
|--------|-----------------------------|-------------------------------------------------|----------------|----------|
| POST   | `/{membership_id}/activate` | Approve a tenant membership as platform checker | `user.approve` + `membership.view` | mutation |

Takes an optional decision remark body (see [Decision remarks](#decision-remarks)) and returns the
membership as `GET /api/v1/tenant/memberships/{membership_id}` does, read back through the same
gated query (`membership.view` in the platform organisation, bound to the path tenant): **200**
when the membership became `ACTIVE`, **202** while Keycloak provisioning is queued.
The permission is checked in the platform organisation, together with `membership.view` in the
same organisation (the named 403 above): `user.approve` alone is refused. `404` when the
membership is not in the path tenant, `409` when the tenant is not `ACTIVE`, the membership is not
pending approval, the
user has no active branch or role assignment yet or the user account is not in a state that allows
provisioning or activation (the same prerequisites as the tenant route, see
[Memberships](#memberships)), or the tenant already has an `ACTIVE` membership the system actor did
not create (the bootstrap administrator does not count; code
`lifecycle.platform_checker_closed`), and
`403` when the platform actor invited the membership (`lifecycle.approver_is_membership_maker`) or
is the invited user (`lifecycle.approver_is_membership_beneficiary`): the checker is neither the
maker nor the beneficiary.

### Platform Tenant Users

Base path: `/api/v1/platform/tenants/{tenant_id}/users`. List filters: `q`, `user_status`,
`membership_status`, `page`, `size`.

| Method | Path         | Summary                                    | Permission  | Shape |
|--------|--------------|--------------------------------------------|-------------|-------|
| GET    | `/`          | Search users in a platform-selected tenant | `user.view` | page  |
| GET    | `/{user_id}` | Get user in a platform-selected tenant     | `user.view` | item  |

User response:

```json
{
  "id": "44444444-4444-7444-8444-444444444444",
  "username": "admin",
  "email": "admin@acme.test",
  "display_name": "Initial Administrator",
  "user_status": "ACTIVE",
  "membership_status": "ACTIVE"
}
```

### Platform Global Users

Base path: `/api/v1/platform/users`. List filters: `q`, `user_status`, `organisation_id`,
`sort_by`, `sort_dir`, `page`, `size`.

| Method | Path                    | Summary                        | Permission        | Shape    |
|--------|-------------------------|--------------------------------|-------------------|----------|
| GET    | `/`                     | Search user accounts, all organisations | `user.view` (platform) | page |
| GET    | `/{user_id}`            | Get a user account and its memberships  | `user.view` (platform) | item |
| PATCH  | `/{user_id}`            | Edit display name and phone    | `user.update` + `user.view` | mutation |
| POST   | `/{user_id}/suspend`    | Suspend global user account    | `user.suspend` + `user.view` | mutation |
| POST   | `/{user_id}/reactivate` | Reactivate global user account | `user.activate` + `user.view` | mutation |
| POST   | `/{user_id}/deactivate` | Deactivate global user account | `user.deactivate` + `user.view` | mutation |

**Self-access guard (#341, ADR 0043).** Suspending or deactivating the caller's **own** account is
`403 lifecycle.self_account_change`. The check runs after the permission check and before any
write: the account is unchanged, no assignment is revoked, and the attempt is one `DENIED`, `HIGH`
audit row under `user_account.suspend` or `user_account.start_deactivation` in the platform log.

**Profile edit (#161).** `PATCH /api/v1/platform/users/{user_id}` takes `display_name` (2 to 100
characters after trimming; the trimmed value is stored) and `phone_e164` (E.164); a `DEACTIVATED`
or `ARCHIVED` account is not edited (`422`); an absent key leaves the field as it is, a phone is replaced
and never cleared, and at least one field is required (`422`). It needs `user.update` and `user.view`
in the platform organisation (`user.update` without `user.view` is `403` naming `user.view`), is
idempotent, answers the directory detail, and is audited as `user.update` naming the changed fields
and never their values. The directory detail returns the platform-only `phone_e164` and
`last_login_at` (both always present, nullable; no tenant route returns them). An invitation for an
email that already has an account keeps ignoring the phone, username and display name it carries:
the account's profile is edited here, not by inviting (ADR 0033).

**Directory reads (#160).** `GET /` pages user accounts across every organisation, newest first by
default (`sort_by`: `createdAt`, `username`, `displayName`, `email`, `userStatus`; `sort_dir` applies
only with a `sort_by`). `q` matches username, email or display name; `organisation_id` narrows to
accounts holding a membership there, in any status. Each item is `id`, `username`, `email`,
`display_name`, `user_status`, `created_at` and `membership_count` (every membership, any
organisation and status); the page costs a constant number of statements. `GET /{user_id}` adds
`memberships` (`membership_id`, `organisation_id`, `tenant_code`, `organisation_name`,
`membership_status`, `membership_type`, `created_at`), newest first and capped at 100, while
`membership_count` stays the full count. Both need `user.view` in the platform organisation, checked
first in the service (403 before `sort_by` is judged or any row is read, and never 404 for an
unknown id; a malformed `page` or `size` is `400` for any authenticated caller, as on every list,
because the pagination interceptor runs first); an unknown account
is `404`. Email is personal data, so the code is the same one that gates the per-tenant user reads.
Rate limiting is the platform read policy, by path prefix.

Lifecycle request and response:

```json
{
  "reason": "Compromised account review."
}
```

```json
{
  "user_id": "44444444-4444-7444-8444-444444444444",
  "status": "SUSPENDED"
}
```

`suspend` and `deactivate` require the `reason` (3 to 500 characters). The `reactivate` body is
**optional**, like the other reactivate routes: an absent body, `{}` and a valid `reason` all
succeed, and a `reason` over 500 characters is `400 validation_failed` (#207; a body-less call
used to be `400 invalid_json`).

An unknown `user_id` is `404 resource_not_found` on all three routes (#207; it used to be a
`500`). The permission check runs first, inside the application service. A caller whose token
lacks the route's permission is refused by the endpoint's `@PreAuthorize` gate with the unnamed
`403`; a caller who holds the route's permission but not `user.view` in the platform organisation
gets `403` naming it (`Missing permission: user.view.`) for any id, known or not, and nothing is
written. The `status` in the response is read back from the user account through the same gated
query (`user.view`, platform organisation), so it is the stored status, and it needs no platform
membership of the target.

### Tenant Data Keys (Platform)

The platform administers each tenant's data key (#505, ADR 0060 W6): it lists the versions, rotates
the key, destroys a retired version and re-wraps live keys under the current key-encryption key.
No route returns key material. A version is named by its number, its status and its
`kek_reference` (for example `config:local1`), never by its wrapped or plaintext bytes, and a
mutation answers only numbers and counts. Every route is in the platform organisation, and a
tenant-context caller is refused `403 platform_context_required`.

| Method and path | Permission | Body | Answer |
| --- | --- | --- | --- |
| `GET /api/v1/platform/tenants/{tenant_id}/data-keys?page&size` | `tenant_data_key.view` | none | `200` page of versions, newest first |
| `POST /api/v1/platform/tenants/{tenant_id}/data-keys/rotate` | `tenant_data_key.rotate` | `{reason}` | `200` `{version, previous_version}` |
| `POST /api/v1/platform/tenants/{tenant_id}/data-keys/{version_number}/destroy` | `tenant_data_key.rotate` | `{reason}` | `204` |
| `POST /api/v1/platform/data-keys/kek-rewrap` | `tenant_data_key.rotate` | `{reason}` | `200` `{rewrapped, remaining}` |

`tenant_data_key.rotate` is `CRITICAL` and requires `tenant_data_key.view`. Both are held by
`PLATFORM_SUPER_ADMIN` only. Each mutation takes an optional `Idempotency-Key`. The `reason` is
required, not blank and at most 500 characters, and is recorded in the audit row.

A version item carries `version`, `status` (`ACTIVE`, `DECRYPT_ONLY` or `DESTROYED`), `algorithm`,
`kek_reference`, `activated_at`, `retired_at`, `destroyed_at` and `ciphertext_count`, the number of
stored ciphertexts still encrypted under that version, summed over every registered source.

Rotation retires the active version to `DECRYPT_ONLY`, creates the next version and queues a re-key
of the tenant's ciphertext to it. Destruction is refused while a version is not `DECRYPT_ONLY` and
while any ciphertext remains under it, so it waits for the re-key. A tenant with no active key
cannot rotate. The KEK re-wrap moves at most `finaxis.security.data-keys.rewrap-batch-size` live
keys per call, so the operator repeats it until `remaining` is `0`.

Error codes on these routes:

| Status | Code | When |
| --- | --- | --- |
| `400` | `validation_failed` | The reason is missing, blank or over 500 characters |
| `400` | `invalid_parameter` | The page or size is outside its bounds |
| `403` | `forbidden` | The route's authority is missing, or the caller lacks the mutation's permission or its view: `Missing permission: tenant_data_key.rotate.` or `Missing permission: tenant_data_key.view.` |
| `403` | `platform_context_required` | A tenant-context caller |
| `404` | `resource_not_found` | The tenant does not exist (list and rotate) |
| `404` | `data_keys.version_not_found` | The tenant holds no such version. Destroy on an unknown tenant answers this too, since its version lock returns no rows |
| `409` | `lifecycle.platform_organisation_protected` | The reserved platform organisation is the target |
| `409` | `data_keys.no_active_key` | The tenant has no active key to rotate |
| `409` | `data_keys.tenant_not_eligible` | The tenant's status holds no live data |
| `409` | `data_keys.version_not_retired` | The version to destroy is not `DECRYPT_ONLY` |
| `409` | `data_keys.ciphertext_remains` | Ciphertext is still encrypted under the version |
| `409` | `data_keys.unavailable` | A key cannot be wrapped or unwrapped under the configured key-encryption keys (a configuration fault: an operator must act), or a write raced a rotation (transient: retry the request), or a stored envelope cannot be read: it does not authenticate, names a destroyed version, or is malformed (a data fault: an operator must investigate). The detail names no key, tenant or reference, and the failure is logged at `ERROR` by class name. |

### Failed Background Jobs (Platform)

The jobs whose retries have ended, across all tenants, and the way to run them again once the cause
is mended ([ADR 0063](../adr/0063-in-process-outbox-dispatch-and-failure-model.md), decision 13).
See the [runbook](../operations/background-jobs.md#running-failed-jobs-again).

| Method and path | Permission | Body | Answer |
| --- | --- | --- | --- |
| `GET /api/v1/platform/failed-jobs?page&size` | `background_job.view` | none | `200` page, latest failure first |
| `POST /api/v1/platform/failed-jobs/{job_id}/rerun` | `background_job.rerun` | `{reason}` | `202` |
| `POST /api/v1/platform/failed-jobs/rerun` | `background_job.rerun` | `{kind, reason}` | `200` `{requeued, more}` |

An item carries `id`, `kind`, `failure` (a failure code or an exception's class name, never its
message), `failed_at` and `failures`, the number of attempts that failed. It carries none of the
job's data.

The second route queues at most 1,000 jobs of the kind, the latest failure first; call it again
while `more` is `true`. An unknown `kind` queues nothing. A job that is waiting, running or finished
answers `409`, and an unknown one `404`. `background_job.rerun` requires `background_job.view`, and
only `PLATFORM_SUPER_ADMIN` holds them. The `reason` is required, at most 500 characters, and is
recorded in the audit rows.

### Business Calendar (#507)

The business calendar (#507, [ADR 0060](../adr/0060-regulatory-packs-and-market-policy.md) D13,
Q7, Q8) holds the market's public holidays, kept by the platform, and the tenant's and its
branches' closures, which a second person approves. Dates are `dd-MM-yyyy`; a query date is parsed
strictly, so an ISO date is a `400`. Every date is a calendar date: no clock or zone is read, and a
branch's own time zone is ignored. Dates fall in years 1 to 9999.

Every list is a bounded page (`page` zero-based, default `0`; `size` default `25`, 1 to 100),
ordered by date ascending and then by id. `from` and `to` are inclusive. A `to` before `from` is a
`400` `invalid_parameter`.

**Platform market holidays.** Base path: `/api/v1/platform/market-holidays`. Platform routes are in
the platform organisation; a tenant-context caller is refused `403 platform_context_required`.

| Method and path | Permission | Body | Answer |
| --- | --- | --- | --- |
| `GET /api/v1/platform/market-holidays?market_code&from&to&status&page&size` | `business_calendar.view` | none | `200` page |
| `GET /api/v1/platform/market-holidays/{holiday_id}` | `business_calendar.view` | none | `200` |
| `POST /api/v1/platform/market-holidays` | `market_holiday.manage` | `{market_code, holiday_date, name, source_citation}` | `201` |
| `PATCH /api/v1/platform/market-holidays/{holiday_id}` | `market_holiday.manage` | `{name}` | `200` |
| `POST /api/v1/platform/market-holidays/{holiday_id}/cancel` | `market_holiday.manage` | none | `200` |

A holiday is `ACTIVE` or `CANCELLED` and is never deleted. Its `source_citation` is the instrument
or gazette notice that makes the day a holiday. The change is a single-step write, with no second
person (Q7). A market is an ISO 3166-1 alpha-2 country code. A holiday can be created, or cancelled,
only for a date after the later of tomorrow in UTC and the greatest current business date of a
tenant in that market, so no past day changes. A rename is allowed at any date while the holiday is
`ACTIVE`, and a rename to the name it already has writes nothing. Cancelling a holiday that is not
`ACTIVE` is a `409`.

**Tenant business calendar.** Base path: `/api/v1/tenant/business-calendar`.

| Method and path | Permission | Body | Answer |
| --- | --- | --- | --- |
| `GET /api/v1/tenant/business-calendar/holidays?from&to&page&size` | `business_calendar.view` in any branch scope | none | `200` page of `ACTIVE` holidays of the tenant's market |
| `GET /api/v1/tenant/business-calendar/closures?branch_id&status&from&to&page&size` | `business_calendar.view`, target-aware | none | `200` page |
| `GET /api/v1/tenant/business-calendar/closures/{closure_id}` | `business_calendar.view`, target-aware | none | `200` |
| `POST /api/v1/tenant/business-calendar/closures` | `business_calendar.propose` on the branch, or tenant-wide | `{branch_id?, closure_date, reason}` | `201` |
| `POST /api/v1/tenant/business-calendar/closures/{closure_id}/approve` | `business_calendar.approve` | none | `200` |
| `POST /api/v1/tenant/business-calendar/closures/{closure_id}/reject` | `business_calendar.approve` | `{reason}` | `200` |
| `POST /api/v1/tenant/business-calendar/closures/{closure_id}/withdraw` | `business_calendar.propose` | none | `200` |
| `POST /api/v1/tenant/business-calendar/closures/{closure_id}/cancel` | `business_calendar.approve` | `{reason}` | `200` |

`status` is `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` or `CANCELLED`; any other value is a
`400` `invalid_parameter`. A `branch_id` omitted from a proposal closes the whole tenant. Each
mutation takes an optional `Idempotency-Key`, and a reason is required, not blank and at most 500
code points. A holiday's `name` is 1 to 200 code points and its `source_citation` 1 to 500. The
holidays a tenant sees are the `ACTIVE` holidays of its market only. A branch-scoped holder sees
its branches' closures and every tenant-wide closure, because a tenant-wide closure closes its
branches too.

A closure is proposed by one person and decided by another. Its edges:

- **Propose** (`PENDING`): the date must be after the tenant's current business date. A pending
  closure for the same scope and date, or an approved one, is refused.
- **Approve** (`APPROVED`) and **reject** (`REJECTED`): by a `business_calendar.approve` holder who
  did not propose the closure. Approval re-checks the date against the business date, which
  locks the business date while it does, so a day already reached never changes.
- **Withdraw** (`WITHDRAWN`): by the proposer only, from `PENDING`.
- **Cancel** (`CANCELLED`): an approver who did not propose the closure cancels an `APPROVED`
  closure before its date, with a reason (Q8).

An unknown closure, or one the caller may not see, is an unnamed `403 forbidden`. A `404` is
answered only to a caller holding the permission tenant-wide. A caller who holds the permission
nowhere is refused naming it (`Missing permission: business_calendar.approve.`). A refused
second-person act is recorded `DENIED` in the audit log.

Text bounds count Unicode code points, the unit the services and PostgreSQL use. The request DTOs
carry no `@Size` on these fields, so an over-long reason, name or citation is refused by the
service with a `422` (see the table below), and 200 emoji are a valid name. Blank text is still
`400 validation_failed`, from the DTO's `@NotBlank`.

Error codes on these routes (the detail never echoes a date, a name or a reason):

| Status | Code | When |
| --- | --- | --- |
| `400` | `validation_failed` | A blank reason, name or citation, or a missing required field |
| `400` | `invalid_parameter` | A malformed date, a year outside 1 to 9999, a `to` before `from`, an unknown `status`, or a page or size out of bounds |
| `403` | `forbidden` | The permission is missing, or the closure is not visible to the caller |
| `403` | `platform_context_required` | A tenant-context caller on a platform route |
| `404` | `resource_not_found` | A holiday, a closure, or a branch outside the tenant, for a caller who may see it |
| `409` | `lifecycle.business_calendar_no_business_day` | No business day within 370 days of the date (see below) |
| `409` | `lifecycle.business_calendar_business_date_missing` | The tenant has no business date to act from |
| `409` | `lifecycle.business_calendar_closure_pending_exists` | A pending closure already exists for the scope and date |
| `409` | `lifecycle.business_calendar_closure_already_approved` | An approved closure already exists for the scope and date |
| `409` | `lifecycle.business_calendar_closure_not_pending` | A decision on a closure that is not `PENDING` |
| `409` | `lifecycle.business_calendar_closure_not_approved` | A cancel of a closure that is not `APPROVED` |
| `409` | `lifecycle.market_holiday_exists` | An `ACTIVE` holiday already exists for the market and date |
| `409` | `lifecycle.market_holiday_not_active` | A rename or cancel of a holiday that is not `ACTIVE` |
| `403` | `lifecycle.business_calendar_closure_self_decision` | The proposer approves, rejects or cancels their own closure |
| `403` | `lifecycle.business_calendar_closure_not_proposer` | Another person withdraws a closure |
| `422` | `lifecycle.business_calendar_closure_date_not_future` | The closure date is not after the business date |
| `422` | `lifecycle.business_calendar_reason_required` | A reason is blank (the service's backstop to `400`) |
| `422` | `lifecycle.business_calendar_reason_too_long` | A reason is over 500 code points |
| `422` | `lifecycle.business_calendar_date_out_of_range` | A body date outside years 1 to 9999 |
| `422` | `lifecycle.market_holiday_market_invalid` | The market is not an ISO 3166-1 alpha-2 country code |
| `422` | `lifecycle.market_holiday_text_invalid` | A name or citation is blank or over its limit |
| `422` | `lifecycle.market_holiday_date_not_future` | A holiday's date is not after the market's reached date |

**Business date rules.** The business-day answers are for application code (the port
`BusinessCalendar`, which has no web route). A tenant's weekend is the `weekend_days` of the
regulatory pack bound to it on its business date, and its market is that pack's market. A tenant
with no binding keeps Saturday and Sunday in its country, as does a bound tenant whose version in
force omits `weekend_days`. Every version 1 omits it, so until 2027-01-01 a bound tenant gets
Saturday and Sunday; from 2027-01-01 version 2 of each seeded pack holds Saturday and Sunday as its
`weekend_days` (ADR 0060 Q16). The weekend is resolved on the tenant's business date, so a change
that starts later applies when the business date reaches it. `nextBusinessDay` and
`previousBusinessDay` are strictly after and before the date, and a caller who wants "on or after"
asks `isBusinessDay` first. A search reads at most 370 days either way, so a run of non-business
days longer than that is the `409` `lifecycle.business_calendar_no_business_day` above.

### Maker-checker switch requests (ADR 0066)

Base path: `/api/v1/tenant/maker-checker-switch-requests`. A maker-checker switch declared under
ADR 0066 is a tenant setting that is turned off only here. It is turned on with
`PUT /api/v1/tenant/settings/{key}` `{"value":"true"}` or `DELETE`, at once; `PUT` with `false`
is `409 lifecycle.maker_checker_switch_needs_approval`. The three older switches
(`..._user_invites`, `..._branch_creation`, `..._period_close`) are included (#550). Period close
is off by default, so for it the refusals are `PUT` `false` and `DELETE` while it is on, and a
tenant draft may store either value; a draft storing `false` for the other two is refused with the
same code.

| Method and path | Permission | Body | Answer |
| --- | --- | --- | --- |
| `GET ?status&page&size` | `settings.view` | none | `200` page, newest first |
| `GET /{switch_request_id}` | `settings.view` | none | `200` |
| `POST` | `maker_checker_switch.disable` | `{setting, reason}` | `201`, `PENDING` |
| `POST /{switch_request_id}/approve` | `maker_checker_switch.disable` | none | `200`, `APPROVED`; the switch is off |
| `POST /{switch_request_id}/reject` | `maker_checker_switch.disable` | `{reason}` | `200`, `REJECTED` |
| `POST /{switch_request_id}/withdraw` | `maker_checker_switch.disable`, the requester only | none | `200`, `WITHDRAWN` |

`GET /api/v1/tenant/maker-checker-switches` answers `{"switches": [{setting,
second_person_required}]}`: every switch, stored or not, and whether the decision behind it needs a
second person now. Every active member may read it (`iam.profile.read`, no `settings.view`), so an
officer learns before they act whether they may decide on what they asked for.

A request answers `id`, `setting` (the setting's key), `status`, `request_reason`, `requested_by`, `requested_at`,
`decided_by`, `decided_at` and `decision_reason`, and on a read `people` (`[{id, display_name}]`: who
asked and who decided). Errors, all prefixed `lifecycle.`:
`not_a_maker_checker_switch` (422); `maker_checker_switch_already_off`,
`maker_checker_switch_request_pending`, `maker_checker_switch_request_not_pending` and
`maker_checker_switch_request_stale` (409: the requester no longer holds the permission);
`maker_checker_switch_self_decision` and `maker_checker_switch_not_requester` (403). Another
tenant's id is `404`.

### Authority Limits (#508)

**Tenant authority limits.** Base path: `/api/v1/tenant/authority-limits`. A limit caps the amount
a role or a user may approve (`JOURNAL_APPROVE`), reverse (`JOURNAL_REVERSE`), let move between
tills (`CASH_TRANSFER`, #570), take from a member in cash (`TELLER_RECEIPT`) or pay in cash
(`TELLER_PAYOUT`, #578), in the tenant's functional currency (ADR 0060 D10, W5, Q11).
Opt-in: with no approved limit in force, nothing changes.

| Method and path | Permission | Body | Answer |
| --- | --- | --- | --- |
| `GET /api/v1/tenant/authority-limits?subject_type&role_id&user_id&operation_class&status&page&size` | `authority_limit.view`, tenant-wide | none | `200` page, newest first |
| `GET /api/v1/tenant/authority-limits/{limit_id}` | `authority_limit.view` | none | `200`, any status |
| `POST /api/v1/tenant/authority-limits` | `authority_limit.propose` (and `user.assign_self` for the self rule) | `{subject_type, role_id?, user_id?, operation_class, currency_code, max_amount, effective_from, effective_to?}` | `201`, `PENDING` |
| `POST /api/v1/tenant/authority-limits/{limit_id}/approve` | `authority_limit.approve` (and `user.assign_self` for the self rule) | none | `200`, `APPROVED` |
| `POST /api/v1/tenant/authority-limits/{limit_id}/reject` | `authority_limit.approve` | `{reason}` | `200`, `REJECTED` |
| `POST /api/v1/tenant/authority-limits/{limit_id}/withdraw` | `authority_limit.propose`, the proposer only | none | `200`, `WITHDRAWN` |

The wire names are snake_case. `subject_type` is `ROLE` or `USER` (a `USER` limit replaces the role
limits of its user). `operation_class` is `JOURNAL_APPROVE`, `JOURNAL_REVERSE`, `CASH_TRANSFER`,
`TELLER_RECEIPT` or `TELLER_PAYOUT`.
`status` is `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` or `SUPERSEDED`. A `status`,
`subject_type` or `operation_class` outside its set is a `400` `invalid_parameter`. `max_amount` is a decimal string
of up to seventeen integer digits and six decimals, and it is returned at the stored scale, so `100`
comes back as `"100.000000"`. Dates are `dd-MM-yyyy`. A proposal's window starts on or after the
tenant's business date, and `effective_to`, when given, is not before `effective_from`. Each
mutation takes an optional `Idempotency-Key`. A refused act commits no idempotency record, so the
same key succeeds once the cause is removed.

A limit is proposed by one person and decided by another. Its edges:

- **Propose** (`PENDING`): `authority_limit.propose`. A `ROLE` limit names a role of the tenant
  that is not `ARCHIVED`; a `DISABLED` role is allowed. A `USER` limit names a user with a
  membership in the tenant that is not `REVOKED`. The currency must be the functional one.
- **Approve** (`APPROVED`): `authority_limit.approve`, by a person other than the proposer. The
  approval supersedes the latest-starting approved limit of the same subject, class and currency
  whose window reaches the new limit's start: that limit ends the day before, and is `SUPERSEDED`.
  The new limit must start strictly after the start of the limit it supersedes. Approval re-checks
  the start against the business date (read under a lock), so a day already reached never changes.
- **Reject** (`REJECTED`): `authority_limit.approve`, by a person other than the proposer, with a
  reason of 1 to 500 characters that is not only whitespace.
- **Withdraw** (`WITHDRAWN`): by the proposer only, from `PENDING`.

**The self rule (ADR 0060 Q12).** A proposal or an approval whose subject is the caller, or a role
the caller holds `ACTIVE` at any scope, also needs `user.assign_self` tenant-wide. Without it the
caller gets the named `403` (`Missing permission: user.assign_self.`), recorded `DENIED`. Reject and
withdraw take no self rule. Only the seeded administrators hold `authority_limit.*`; no other
bundle does, `ACCOUNTING_APPROVER` included.

An unknown limit id, or one of another tenant, is a `404` `resource_not_found`. A refused
second-person act (a self decision or a withdrawal by anyone but the proposer) is recorded `DENIED`
in the audit log.

Error codes on these routes (the detail never echoes an amount, a date, a currency or a reason):

| Status | Code | When |
| --- | --- | --- |
| `400` | `validation_failed` | A missing required field, a malformed amount or currency, or a blank reason |
| `400` | `invalid_parameter` | An unknown filter value, or a page or size out of bounds |
| `403` | `forbidden` | The permission is missing, named in the detail (including `user.assign_self` for the self rule) |
| `403` | `iam.authority_limit_platform_organisation` | The `PLATFORM` organisation holds no tenant limits |
| `403` | `iam.authority_limit_self_decision` | The proposer approves or rejects their own limit |
| `403` | `iam.authority_limit_not_proposer` | Another person withdraws a limit |
| `404` | `resource_not_found` | An unknown limit id, or an unknown role on a `ROLE` proposal |
| `409` | `iam.authority_limit_role_archived` | The role of a `ROLE` limit is `ARCHIVED` |
| `409` | `iam.authority_limit_pending_exists` | A `PENDING` limit already exists for the subject, class and currency |
| `409` | `iam.authority_limit_not_pending` | A decision or a withdrawal on a limit that is not `PENDING` |
| `409` | `iam.authority_limit_business_date_missing` | The tenant has no business date to judge a start against |
| `422` | `iam.authority_limit_subject_invalid` | The subject does not name exactly the id its type requires |
| `422` | `iam.authority_limit_user_not_member` | A `USER` limit names a user with no membership of the tenant that is not revoked |
| `422` | `iam.authority_limit_currency_not_functional` | The currency is not the tenant's functional one |
| `422` | `iam.authority_limit_amount_invalid` | A negative amount, or one with more than six decimals or seventeen integer digits |
| `422` | `iam.authority_limit_window_invalid` | `effective_to` is before `effective_from`, or a date is outside years 1 to 9999 |
| `422` | `iam.authority_limit_effective_from_past` | The start is before the business date |
| `422` | `iam.authority_limit_starts_before_predecessor` | The start is not after the start of the limit it supersedes |
| `422` | `iam.authority_limit_reason_required` | A rejection with no reason (the service's backstop to `400`) |
| `422` | `iam.authority_limit_reason_too_long` | A reason of more than 500 characters |

**Accounting refusal.** A manual-journal approval or a journal reversal over the actor's limit is
refused `403` `accounting.authority_limit_exceeded` on those accounting routes (see
[Accounting](#accounting)), with the detail "The amount is above your authority limit for this act."

### Members (#532)

**The SACCO member register** (ADR 0062). Base path: `/api/v1/members`. This slice captures,
amends and reads a `DRAFT` member, searches the register and runs the application (submit, check,
approve, return, reject, withdraw, admit; #543).

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/members` | `member.capture` at the home branch | `201` `{id, status, row_version}` |
| `PUT /api/v1/members/{member_id}` | `member.capture`; the author only | `200` `{id, status, row_version}` |
| `GET /api/v1/members?branch_id&status&member_type&captured_by_me&include_erased&page&size` | `member.view`, tenant-wide or per branch | `200` page, by name then id |
| `GET /api/v1/members/{member_id}` | `member.view`, tenant-wide or at the home branch | `200`, with `person` and `addresses` |
| `PUT /api/v1/members/{member_id}/identifiers` | `member.capture`; the author only | `200` `{id, status, row_version}` |
| `GET /api/v1/members/{member_id}/identifiers` | `member.view`, tenant-wide or at the home branch | `200` `{member_id, row_version, masked, identifiers}` |
| `POST /api/v1/members/search` | `member.view`, tenant-wide or per branch | `200` page, by name then id |
| `POST /api/v1/members/{member_id}/identifiers/{identifier_id}/verifications` | `member_identity.verify`; not the captor or a submitter (unless `require_maker_checker_for_identity_verification` is off), nor an importer | `201` `{id, status, row_version}` |
| `GET /api/v1/members/{member_id}/identifiers/{identifier_id}/verifications?page&size` | `member.view`, tenant-wide or at the home branch | `200` page, newest first |
| `PUT /api/v1/members/{member_id}/related-parties` | `member.capture`; the author only | `200` `{id, status, row_version}` |
| `GET /api/v1/members/{member_id}/related-parties` | `member.view`, tenant-wide or at the home branch | `200` `{member_id, row_version, masked, related_parties}` |
| `PUT /api/v1/members/{member_id}/employments` | `member.capture`; the author only | `200` `{id, status, row_version}` |
| `GET /api/v1/members/{member_id}/employments` | `member.view`, tenant-wide or at the home branch | `200` `{member_id, row_version, masked, employments}` |
| `PUT /api/v1/members/{member_id}/signatories` | `member.capture`; the author only | `200` `{id, status, row_version}` |
| `GET /api/v1/members/{member_id}/signatories` | `member.view`, tenant-wide or at the home branch | `200`, the mandate and signatories |
| `GET /api/v1/members/{member_id}/mandates` | `member.view`, tenant-wide or at the home branch | `200` page, whom the member signs for |
| `GET /api/v1/members/{member_id}/standing` | `member.view`, tenant-wide or at the home branch | `200`, the standing |
| `POST /api/v1/members/{member_id}/documents/{document_type}?row_version&expires_on` | `member.capture`; the author only | `201` `{id, status, row_version, document_id}` |
| `PATCH /api/v1/members/{member_id}/documents/{document_id}` | `member.capture`; the author only | `200`, the same |
| `POST /api/v1/members/{member_id}/documents/{document_id}/remove` | `member.capture`; the author only | `200`, the same |
| `GET /api/v1/members/{member_id}/documents` | `member.view`, tenant-wide or at the home branch | `200` `{member_id, row_version, documents}` |
| `GET /api/v1/members/{member_id}/documents/{document_id}/content` | `member.view`; also `member_document.view` unless photo or signature, or the author of a draft | `200`, the file |
| `GET /api/v1/members/{member_id}/kyc-reviews?page&size` | `member.view`, tenant-wide or at the home branch | `200` page, newest first |
| `GET /api/v1/members/{member_id}/kyc-reviews/readiness` | `member.view`, tenant-wide or at the home branch | `200` `{requirements, blocked_by}` of the open review; `404` when none is open |
| `GET /api/v1/kyc-reviews?status&due_before&overdue&page&size` | `member.view`, tenant-wide or at the home branch | `200` page, earliest due first |
| `POST .../kyc-reviews/{review_id}/submit`, `/withdraw` | `member.capture` at the home branch | `200` `{id, member_id, status, row_version}` |
| `POST .../kyc-reviews/{review_id}/approve`, `/return` | `member_change.approve` at the home branch; not the submitter unless `require_maker_checker_for_kyc_reviews` is off | `200`, the same |
| `POST /api/v1/members/{member_id}/status-requests` | `member_status.change` at the home branch | `201` `{id, member_id, status, row_version}` |
| `GET /api/v1/members/{member_id}/status-requests?page&size` | `member.view`, tenant-wide or at the home branch | `200` page, newest first |
| `GET /api/v1/member-status-requests?status&kind&page&size` | `member.view`, tenant-wide or at the home branch | `200` page, oldest first |
| `POST .../status-requests/{request_id}/approve`, `/reject` | `member_status.approve`; not the requester | `200` `{id, member_id, status, row_version}` |
| `POST .../status-requests/{request_id}/withdraw` | `member_status.change`; the requester only | `200`, the same |
| `POST /api/v1/members/{member_id}/exits` | `member_status.change` at the home branch | `201` `{id, member_id, status, row_version}` |
| `GET /api/v1/members/{member_id}/exits?page&size` | `member.view`, tenant-wide or at the home branch | `200` page, newest first, with `days_remaining`, `missing_evidence` and the newest 10 `dropped_cancellations` |
| `GET /api/v1/member-exits?status&kind&withdrawal_pending&page&size` | `member.view`, tenant-wide or at the home branch | `200` page, earliest effective date first |
| `POST .../exits/{exit_id}/resolution` | `member_status.change` at the home branch | `200` `{id, member_id, status, row_version}` |
| `POST .../exits/{exit_id}/documents/{document_type}?row_version` | `member_status.change` at the home branch | `201` `{…, document_id}`; the body is the file |
| `POST .../exits/{exit_id}/withdraw` | `member_status.change` at the home branch | `200`; still `REQUESTED` when it waits for a second person |
| `POST .../exits/{exit_id}/withdrawal/approve`, `/reject` | `member_exit.approve`; not the asker while the switch is on | `200`; a rejection needs a `reason` |
| `POST .../exits/{exit_id}/withdrawal/cancel` | `member_status.change`; the asker only | `200` |
| `POST .../exits/{exit_id}/complete` | `member_exit.approve` at the home branch; not a maker while the switch is on | `200`; `409` `member.exit_notice_not_ended`, `member.exit_withdrawal_pending`, `member.status_request_pending`, `member.change_pending`, `member.exit_evidence_missing` or `member.exit_not_cleared` |
| `GET /api/v1/members/{member_id}/acknowledgements?page&size` | `member.view`, tenant-wide or at the home branch | `200` page, newest first |
| `GET /api/v1/members/{member_id}/guarantor-eligibility` | `member.view`, tenant-wide or at the home branch | `200` `{member_id, eligible, reasons}` |
| `GET /api/v1/member-acknowledgements?page&size` | `member.view`, tenant-wide or at the home branch | `200` page of signed forms waiting, oldest first |
| `POST .../acknowledgements/{acknowledgement_id}/signed-form?row_version` | `member.capture` at the home branch | `200` `{id, member_id, status, awaiting_confirmation, row_version}`; the body is the file |
| `POST .../acknowledgements/{acknowledgement_id}/signed-form/confirm`, `/return` | `member.approve` at the home branch | `200`, the same |
| `POST .../acknowledgements/{acknowledgement_id}/decline`, `/cancel` | `member.capture` at the home branch | `200`, the same |
| `POST .../acknowledgements/{acknowledgement_id}/resend` | `member.capture` at the home branch | `200`, the same; a new code is texted |
| `POST .../acknowledgements/{acknowledgement_id}/confirm` | `member.capture` at the home branch | `200`, the same |
| `POST /api/v1/member-imports` | `member.import`, tenant-wide; the body is the CSV | `201` `{id, status, row_version}` |
| `GET /api/v1/member-imports?status&page&size`, `/template` | `member.import` or `member.import_approve`, tenant-wide | `200` page, newest first; the layout |
| `GET /api/v1/member-imports/{import_id}`, `/report` | the same | `200` counts; the findings as CSV |
| `POST /api/v1/member-imports/{import_id}/withdraw` | `member.import`; the uploader only | `200` `{id, status, row_version}` |
| `POST /api/v1/member-imports/{import_id}/reject` | `member.import_approve`; not the uploader | `200`, the same |
| `POST /api/v1/members/{member_id}/changes` | `member.capture` at the home branch, and the new one | `201` `{id, member_id, status, row_version}` |
| `GET /api/v1/members/{member_id}/changes?page&size` | `member.view`, tenant-wide or at the home branch | `200` page, newest first |
| `GET /api/v1/members/{member_id}/changes/{change_id}` | `member.view`, tenant-wide or at the home branch | `200`, old and new values |
| `GET /api/v1/member-changes?status&page&size` | `member.view`, tenant-wide or at the home branch | `200` page, oldest first |
| `POST .../changes/{change_id}/documents/{document_type}?row_version&expires_on` | `member.capture`; the proposer only | `201` `{…, document_id}` |
| `POST .../changes/{change_id}/documents/{document_id}/remove` | `member.capture`; the proposer only | `200`, the same |
| `GET .../changes/{change_id}/documents/{document_id}/content` | as a member's document | `200`, the file |
| `POST .../changes/{change_id}/withdraw` | `member.capture`; the proposer only | `200` `{id, member_id, status, row_version}` |
| `POST .../changes/{change_id}/reject` | `member_change.approve`; not the proposer unless `require_maker_checker_for_member_changes` is off | `200` the same |
| `POST .../changes/{change_id}/approve` | `member_change.approve`; not the proposer unless `require_maker_checker_for_member_changes` is off | `200` the same |
| `GET /api/v1/members/capture-options` | `member.capture`, tenant-wide or at a branch | `200` `{member_types, languages, default_language, blocked_by}` |
| `GET /api/v1/members/{member_id}/readiness` | `member.capture`, tenant-wide or at the home branch | `200` `{member_id, row_version, requirements, warnings, blocked_by}` |
| `GET /api/v1/members/{member_id}/transitions?page&size` | `member.view`, tenant-wide or at the home branch | `200` page, newest first |
| `POST /api/v1/members/{member_id}/submit` | `member.capture`; the author only | `200` `{id, status, row_version}` |
| `POST /api/v1/members/{member_id}/complete-verification` | `member_identity.verify`; not the captor or a submitter unless `require_maker_checker_for_identity_verification` is off | `200` the same |
| `POST /api/v1/members/{member_id}/return` | `member.approve`; not the captor or a submitter unless `require_maker_checker_for_member_applications` is off | `200` the same |
| `POST /api/v1/members/{member_id}/reject` | `member.approve`; not the captor or a submitter unless `require_maker_checker_for_member_applications` is off | `200` the same |
| `POST /api/v1/members/{member_id}/approve` | `member.approve`; not the captor or a submitter unless `require_maker_checker_for_member_applications` is off | `200` the same |
| `POST /api/v1/members/{member_id}/admit` | `member.approve`; not the captor or a submitter unless `require_maker_checker_for_member_applications` is off | `200` the same |
| `POST /api/v1/members/{member_id}/withdraw` | the author with `member.capture`, anyone else with `member.approve` | `200` the same |
| `GET /api/v1/members/{member_id}/admission-fee` | `member.view`, tenant-wide or at the home branch | `200`, the entrance fee |

The member's exit list also shows `clearance` (live while `REQUESTED`, as settled afterwards),
`ready_to_complete` and, for a completed death, `nominees_to_call`.
Shares answer the clearance as `shares` (#561): `shares_not_transferred`, `share_request_pending`
and `share_opening_pending` each hold the exit.

**Confirming with a code** (#548b). A request texts the member a six-digit code when it is made,
if the deployment has an SMS provider and the member a phone number. Staff type it in:
`confirm` takes `{"row_version", "code"}`. A code lasts 15 minutes and takes 5 tries, every try
counted; `resend` (`{"row_version"}`) ends it and texts another, up to 5 codes a request. `resend`
moves `row_version`; sending a code and a wrong try do not. Both check eligibility again, and both
are refused while a signed form waits. Each request in a list carries `sms_available`: `false`
means no code can reach the member, so a signed form is the only way. **No SMS provider is built
yet (#800), so in production, where `FINAXIS_SMS_PROVIDER` is `NONE`, only signed forms work.**
Refusals: `409` `member.acknowledgement_sms_unavailable`, `_code_limit`, `_no_code`,
`_code_expired`, `_code_exhausted`; `422` `member.acknowledgement_code_wrong`. `confirm` has its
own rate limit, `member-acknowledgement-code`.

**Approving a change** (#545) takes `{"row_version", "confirmations"}`; `row_version` is the
change's, and each confirmation is `{"identifier_type", "value"}`. It applies the whole change in one
transaction or nothing. The approver types again, once each, every `NATIONAL_ID`, `PASSPORT`,
`TAX_ID`, `REGISTRATION_NUMBER` and `PHONE` the change writes, read from the document or the new
phone (`422` `member.confirmation_required`, `member.confirmation_not_expected`,
`member.confirmation_mismatch`; a mismatch is audited with the type only). A typed official number
is recorded as a `MANUAL` verification by the approver. The files of the change must be in date and
include: an `ID_SCAN` for a new national ID or passport, a `REGISTRATION_CERTIFICATE` for a new
registration number, a `MANDATE` for new signatories or a new rule, and a `SIGNED_FORM` for a change
of nominee, beneficiary or phone (`422` `member.document_required`, `member.document_expired`). The
member that results must meet the submission rules of the sections changed (age, address, identity
and tax numbers, next of kin, nominees 100.00, signatories). Proposed files become current. Only
the documents the proposer named with `replaces` are superseded (and kept), plus the current photo
or signature when a new one is attached; every other current file stays, so an expired scan nobody
named still ends KYC currency. Refusals: `409`
`member.change_stale` (the change was written since it was read, the member no longer holds its
old values, or a named document is no longer current: withdraw it and propose again),
`member.document_limit_reached` (the member would hold more than five current files of a type),
`member.change_not_pending`,
`member.change_not_allowed`, `member.erased`, `member.identifier_duplicate` (naming nobody) and
`member.payroll_number_duplicate`; `403` `member.change_checker_is_proposer` (switch on),
`member.verifier_is_maker` (the proposer approves a new number with the identity-verification
switch on, or an importer approves one). It shares the
`member-verification` rate limit. When the phone number is replaced or removed, the old number is
sent an SMS unless the tenant stores `member_contact_change_notice_enabled` as `false`.

**Reading a change** names the ids in `values` beside them. `home_branch` carries
`old_branch_code`, `old_branch_name`, `new_branch_code` and `new_branch_name`; each employment
carries `employer_code` and `employer_name`; each signatory in `signatories.old.signatories` and
`.new.signatories` carries `member_number` and `display_name`. As in the signatories read, a
signatory, or a branch, outside the branches the caller may view has `null` code and name (the id
is still given). These fields are `null` in the data-subject export.

**Capture** takes `member_type`, `home_branch_id`, `preferred_language`, `person` or `name`, and
`addresses`. The by-laws in force must list the type (`422` `member.member_type_not_allowed`); with
none in force only an `INDIVIDUAL` is captured (`409` `member.bylaw_version_missing` for the rest).
An `INDIVIDUAL` states `person`; a `JOINT`, `GROUP` or `CORPORATE` member states `name` (at most
200 characters) instead (`422` `member.details_not_for_type`). `person` holds
`first_name` and `last_name` (required), and `middle_name`, `date_of_birth` (`dd-MM-yyyy`, not in
the future), `place_of_birth`, `occupation`, `gender` (`FEMALE`, `MALE`, `OTHER`, `UNDISCLOSED`),
`marital_status` (`SINGLE`, `MARRIED`, `DIVORCED`, `WIDOWED`, `SEPARATED`, `UNDISCLOSED`) and
`nationality` (two capitals). `addresses` holds at most one `PHYSICAL` and one `POSTAL`, each with
`line1` and `country_code` (required), `line2`, `locality`, `region` and `postal_code`. An optional
text field is omitted, not blank. `preferred_language` defaults to `en`; a supplied one must be in
the tenant's regulatory pack's supported languages. `display_name` is derived from the names
(`first middle last`, at most 200 characters). No member number is allocated.

**Amend** replaces the draft: the same body without `member_type` (it cannot change), plus
`row_version`. An omitted optional value is cleared and an omitted language is `en`. Only the person
who captured the member may amend it, and only while `DRAFT`. Moving the home branch needs
`member.capture` at both branches.

**The application** (#543). Each act takes `{"row_version"}`; return, reject and withdraw also take
`reason` (1-500 characters), kept on the member (`status_reason`) and never in a log or message.
All are idempotent. The states are `DRAFT` (submit) `SUBMITTED` (complete-verification)
`UNDER_REVIEW` (approve, reject) `APPROVED`; return goes from `SUBMITTED` or `UNDER_REVIEW` back to
`DRAFT`, withdraw from `DRAFT` or `APPROVED`. A joint member has no identity number of its own, so
complete-verification is a step of its own for every type.

`submit` checks, in this order, and refuses with the first unmet one (`422` unless noted): the home
branch is active (`member.home_branch_not_active`); the by-laws admit the type
(`member.member_type_not_allowed`); signatories (`member.mandate_rule_missing`,
`member.signatory_not_active`, `member.signatories_insufficient`); a group or company's identifiers
(`member.entity_identifiers_missing`); an individual's date of birth, adulthood (18 on the business
date), physical address, gender, marital status and occupation
(`member.date_of_birth_required`, `member.under_age`, `member.address_required`,
`member.gender_required`, `member.marital_status_required`, `member.occupation_required`); an
accepted identity number and, where the pack requires, a tax number
(`member.identity_identifier_required`, `member.tax_identifier_required`); nothing held has expired
(`member.identifier_expired`); the pack's documents (`member.document_required`,
`member.document_expired`); with an entrance fee above zero, a proof of payment with its reference
(`member.payment_proof_required`, `member.payment_reference_required`); a next of kin and
nominees totalling 100.00 (`member.next_of_kin_required`, `member.allocation_incomplete`); and
`PROCESSING` consent (`member.consent_required`). `409`: `member.stale`, `member.not_draft`,
`member.business_date_missing`, `regulatory.*` (no binding, or the pack states no value), a by-law
refusal, and `member.identifier_duplicate`, which names the identifier type, no other member and no
value, and is audited.

A refusal about one document or identifier type carries it as the `field` of the problem's one
violation (`member.identifier_duplicate` included).

`approve` re-checks only that the identity numbers are verified, nothing has expired and the home
branch is active (`member.identifier_not_verified`, the two expiry codes). Other refusals:
`403` `member.verifier_is_maker` (verification) or `member.checker_is_maker` (return, reject,
approve), while the decision's maker-checker switch is on; `409` `member.not_submitted`,
`member.not_returnable`, `member.not_under_review`,
`member.not_withdrawable`, and `422` `member.reason_required` for a reason that shows nothing.
Return releases the identity numbers and marks them unverified; reject and withdraw release them and
end the employments (freeing the payroll numbers) and the signatories. The author withdraws
with `member.capture`; an author who no longer holds it needs `member.approve`.

**Admission.** `admit` moves `APPROVED` to `ACTIVE`, takes `{"row_version"}` and gives the member
their number; read the member for `member_number` and `admitted_on` (`dd-MM-yyyy`, the business
date). Whoever approved may admit; the captor and the submitters may not
(`403 member.checker_is_maker`, audited) unless the applications switch is off; a repeat by the
admitter answers as the first did whatever the switch now says. It checks again, in this order: the business date
(`409 member.business_date_missing`), the home branch (`422 member.home_branch_not_active`),
`PROCESSING` consent (`422 member.consent_required`), the by-laws in force and that they admit the
type (`409 member.bylaw_version_missing`, `422 member.member_type_not_allowed`), and for a joint,
group or company member that enough signatories can still sign
(`422 member.signatories_insufficient`). It does not check identity numbers or documents again.

The entrance fee is the one of the by-laws the application was **last submitted** under, not of the
day of admission. A fee above zero is posted with the admission, in one transaction, by the
tenant's `MEMBER_ENTRANCE_FEE` posting rule
([runbook](../operations/entrance-fee-posting.md)). Then the caller must be working in the member's
home branch (`409 member.admission_branch_not_selected`), the current proof of payment must have a
payment reference (`409 member.payment_reference_missing`) and the fee must be in the functional
currency (`409 member.admission_fee_currency`). A missing rule, role, account or open period answers
accounting's own `accounting.*` code, and `409 accounting.posting_retries_exhausted` means try
again. A refused or rolled back admission takes no number. A repeat by the same approver from the
same `row_version` answers as the first did and posts nothing. `409` also answers
`member.not_approved` and `member.stale`.

**Entrance fee.** `admission-fee` answers
`{state, amount, currency_code, bylaw_version_number, payment_reference_recorded, problems,
warnings, other_members_with_reference, journal}`. `state` is `NONE`, `DUE`, `POSTED` (with
`journal` `{id, reference}`; opening it needs `journal.view`) or `UNKNOWN` (no by-laws or business
date to read it from; `problems` says which). `amount` is a decimal string. It is that of the
by-laws the application was submitted under, or of those in force while it is a draft. `problems`
holds only what the member register can see (`member.admission_fee_currency`,
`member.payment_reference_missing`, `member.admission_branch_not_selected`); a missing posting rule
shows at admission. `warnings` holds `PAYMENT_REFERENCE_ALREADY_USED` when
`other_members_with_reference` other members' proofs of payment hold the same reference; neither
the reference nor the members are named.

`transitions` shows the reason of **every** return, rejection and withdrawal, each entry its own.
The transition log holds no free text: a reason is kept beside it, and erasure clears it, after
which the entry has none. An act from before `V90` has a reason only if it was the latest one.

`readiness` answers every unmet requirement of a `DRAFT` (else `409` `member.not_draft`) as
`{code, section, item}`, `item` naming a document or identifier type, never a value; `warnings` are
`NO_PHONE` and `SIGNATORY_NOT_COUNTING`; `blocked_by` holds the codes of sources with no value, so
an empty list with any of them does not mean ready. A duplicate identity number is found only by
`submit`. `capture-options` answers the member types the by-laws admit (an individual only when none
is in force), `en` and the pack's languages, and the default language. `transitions` answers
`{id, transition, from_status, to_status, occurred_at, actor_id, reason}`, with `reason` on each
return, rejection and withdrawal and `null` on every other act.

A member's read adds `created_by`, `submitted_by`, `submitted_at`, `decided_by` (who last
returned, rejected or approved it since submission), `status_reason` (of a returned draft, a
rejected or withdrawn application) and `admitted_on`; the list rows add `submitted_at`, and a list
filtered to `SUBMITTED`, `UNDER_REVIEW` or `APPROVED` is ordered oldest submission first.

**List filters and the home branch.** `member_type` keeps one kind of member, and
`captured_by_me=true` only the members the caller captured (`false`, the default, filters nothing).
`POST /members/search` takes the same `member_type` beside its one criterion. Every row has
`created_at`, and the rows and the record have `home_branch_code` and `home_branch_name`, which
need no `branch.view`.

**An erased member.** Every row and the record have `erased_at`, set once the member's personal data
was erased (the name then reads `[erased]`). The list leaves such a member out unless
`include_erased=true`; the search by member number still finds them, and their record still opens.

**Who may complete an exit.** An open exit's `maker_ids` are whoever recorded it, stated its
resolution or added its evidence. While `require_maker_checker_for_member_exit_completion` is on
(see `GET /api/v1/tenant/maker-checker-switches`), none of them may complete it.

**What waits on a member, and where they came from.** The record holds `pending_change_id`,
`pending_status_request_id` and `open_exit_id` (each `null` when nothing waits), and
`import_batch_id`, the import that brought the member in, `null` for an applicant.

**People.** A member record that names staff by a bare id (`created_by`, `submitted_by`,
`decided_by`, `proposed_by`, `requested_by`, `recorded_by`, `confirmed_by`, `completed_by`,
`verified_by`, a transition's `actor_id`) also carries `people`: `[{"id", "display_name"}]`, each
person once, on every read, in a list or alone. It needs the record's own view and not `user.view`,
and holds no email address. Someone who is not a member of the tenant (the system, or platform
staff) is left out, and `people` is `null` on the answer of a write. It is on the member, their
history, changes, KYC reviews, identity checks, status requests, exits (with their dropped
cancellations), acknowledgements and consents, and on by-laws, employers, imports and data-subject
requests.

**Signatories** (#541). The `PUT` body is `row_version`, `mandate_rule` (`ANY_ONE`, `ANY_TWO`,
`ALL`) and `signatories`, the whole set of a `DRAFT` joint, group or company member (at most 50),
each `member_id` (an individual member of the tenant) and `role` (at most 60 characters). Refusals:
`422` `member.signatories_not_allowed`, `member.signatory_repeated`,
`member.signatory_not_eligible`, `member.text_blank` (a `role`, or an entity's `name` at capture
and amendment, of white space only; both are stored trimmed). A draft may hold too few; submission
and admission refuse it. The
`GET` answers `mandate_rule`, `required_signatories`, `counted_signatories`, `mandate_satisfied`
and each signatory's `status` and `counts_towards_mandate` (true when `ACTIVE` or `DORMANT`). A
signatory of a branch the caller cannot view has no `member_number` or `display_name`.

**Standing** (#546). `status` is `NOT_ADMITTED`, `ACTIVE`, `DORMANT`, `SUSPENDED`, `EXITING` or
`EXITED`. `restrictions` holds `NOT_ACTIVE` (every status but `ACTIVE`), `DORMANT`, `SUSPENDED`,
`EXITING`, `KYC_EXPIRED`, `SIGNATORIES_INSUFFICIENT`, `SHARE_BUILDUP_OVERDUE` (behind with
compulsory shares, #560) and `BOSA_CONTRIBUTION_OVERDUE` (behind with monthly deposits, #598); the
last two only inform. `kyc_current` is false, with
`KYC_EXPIRED`, from the day after (on the business date) a current identity number or identity,
registration or mandate document expires, from the day after an open KYC review is due, and while
there is no business date. `kyc_due_on` (`dd-MM-yyyy`) is the open review's date, null while no
review is scheduled. `mandate` is null for an individual, else
`mandate_rule`, `required_signatories`, `counted_signatories` and `mandate_satisfied`.

**Member status changes** (#547). Suspending, lifting a suspension and reactivating are each
requested with a `reason` and the member's `row_version` (`kind` `SUSPEND`, `LIFT` or
`REACTIVATE`) and applied when a second person approves (the requester may, with the tenant's
switch `require_maker_checker_for_member_status` off); an act on a request sends the request's
`row_version`. Refusals: `member.status_request_not_allowed`, `member.status_request_pending`,
`member.status_request_not_pending`, `member.status_request_stale` (409),
`member.status_checker_is_requester`, `member.status_request_not_requester` (403),
`member.reason_required` (422).

**Legacy import** (#549). Upload a UTF-8 CSV of at most 5 MiB and 2,000 members, then read the
import until it leaves `VALIDATING`: `PENDING` waits for a decision, `INVALID` has errors and its
file is destroyed. The report names lines, columns and codes only. A `MEMBER` line may end with
`exit_reason` (`VOLUNTARY`, `DECEASED` for an individual, `EXPELLED`), on an `EXITED` row only; a
blank means not stated, and a member imported as `DECEASED` is never sent a message. `/approve` takes
`row_version` and applies the file after the answer, all of it or nothing: read the import until it
is `APPLIED` (`applied_at`) or `FAILED` (`failure_code`, with a new report). `/reject` takes a
`reason` (1-500). With the tenant's switch `require_maker_checker_for_member_import` off the
uploader may approve or reject their own. The uploader may `/withdraw` until it is applied. Refusals: `member.import_already_open`, `member.import_not_open`,
`member.import_stale`, `member.import_not_validated` (409), `member.import_not_author`,
`member.import_checker_is_author` (403).

**KYC reviews** (#546). The pack's `kyc_refresh_months` sets the dates; with none there is no
review. `row_version` in a review act is the review's; `/return` also takes a `reason` (1-500).
Submit and approve need an active, dormant or suspended member with no pending change and the
identifiers and documents the pack requires, none expired (`409` or `422`). The submitter may
withdraw and never approves or returns. The work list holds open reviews only (`status` is `DUE` or
`PENDING_APPROVAL`), with `member_number`, `display_name` and `overdue`; `due_before`
(`dd-MM-yyyy`) is exclusive and `overdue` needs a business date. A member a legacy import brought
in is approved only once each current identity number a document proves is verified
(`422` `member.identifier_not_verified`, naming the type); see "Identity verification".
`GET .../kyc-reviews/readiness` says what the open review still needs: `requirements`, and in
`blocked_by` the codes of what else stops it (`member.change_pending`,
`member.identifier_not_verified`, for an imported member's approval only, or a value the pack
lacks).

**Documents** (#543). The upload's body is the file itself, a JPEG, PNG or PDF of at most 5 MiB
named by `Content-Type`; `document_type` is `PHOTO`, `SIGNATURE`, `ID_SCAN`, `PROOF_OF_PAYMENT`,
`REGISTRATION_CERTIFICATE`, `MANDATE` or `ADMISSION_PERMISSION` (the permission that lets a group or
company join, required where the pack's `entity_required_documents` names it). A new photo or
signature replaces the current one; the others hold up to five. A file replaced or removed in a draft is destroyed. `row_version` is the
member's and moves with every change. `PATCH` takes `row_version`, `expires_on` (`dd-MM-yyyy`) and
`payment_reference` (a proof of payment only, at most 100 characters); an omitted value is cleared.
Remove takes `row_version`. The list holds `id`, `document_type`, `payment_reference`, `expires_on`,
`uploaded_at`, `uploaded_by` (with `people`), `content_type` and `size_bytes` of the current
documents; `payment_reference` is null unless the caller captured the member or holds
`member_document.view` at the home branch, and `payment_reference_withheld` is true when one is
recorded and not shown. `may_open` says whether the caller may open the file now: a photo or
signature, a holder of the code, or the author while the member is a `DRAFT`. The file is sent as an
attachment with `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`, is rate-limited by
`member-document-content`, and each opening of a type other than photo and signature is audited.
Refusals: `413` `request_body_too_large`, `422` `document_store.type_not_allowed`,
`document_store.content_mismatch`, `document_store.empty`, `member.document_type_not_allowed`,
`member.payment_reference_not_allowed`, `member.payment_reference_invalid`,
`member.document_expiry_invalid`; `409` `member.document_limit_reached`, `member.stale`,
`member.not_draft`.

**Changes to admitted members** (#545). The proposal takes `row_version` (the member's) and any of
`home_branch_id`, `identity` (`person` or `name`), `addresses`, `preferred_language`, `identifiers`,
`related_parties`, `employments`, `signatories` (`mandate_rule`, `signatories`) and `documents:
true`. Each section stated replaces what the member holds; an omitted one is left alone.
`kept_identifier_ids`, `kept_related_party_ids` and `kept_employment_ids` name entries, by the `id`
their read gives, that stay as they are, so a masked value is never typed again: an entry neither
kept nor stated is removed, naming one states the section, and a refusal counts the kept entries
after the stated ones (`422` `member.kept_entry_unknown`, `member.too_many_entries`).
`amended_related_parties` (`related_party_id`, `party`) changes current related parties in place: a
contact, a guardian's contact or an identification number left out stays as held, and stays masked
to the proposer. `amended_employments` (`employment_id`, `employment`, `remove_payroll_number`) does
the same for current employments: a payroll number left out stays as held while the employer is the
same, and `remove_payroll_number: true` takes it off. The member
must be `ACTIVE`, `DORMANT`, `SUSPENDED` or `EXITING`, and nothing on them moves until a second
person approves (#545c). Every later act takes the change's `row_version`. The detail holds `values`
(per section `old`, `new`, `changed_fields`; null once the member is erased), `documents` and
`decision_reason`. Identifier values, payroll numbers and related parties' contacts and
identification numbers are masked, except that the proposer of a pending change sees the changed
entries of `new` whole. `readiness` says what a pending change still needs, by the rules its
approval runs: `requirements` (`code`, `section`, `item`, as for a draft) and `blocked_by`, the
codes of what else stops it (`member.change_stale`, a value the pack lacks, a language it no longer
offers, an employer that takes no new employments, more documents of a type than a member may
hold). It does not foresee a number another member holds. `GET /api/v1/members/{member_id}`
carries `pending_change_id`.
Refusals: `409` `member.change_not_allowed`, `member.change_pending`, `member.change_not_pending`,
`member.stale`, `member.change_documents_not_declared`, `member.document_limit_reached`; `403`
`member.change_not_proposer`, `member.change_checker_is_proposer` (while the member-changes switch
is on); `422` `member.change_empty`, `member.change_too_large`, `member.document_type_not_allowed`,
`member.reason_required`, `member.document_replacement_invalid`.

**Replacing a document.** `POST .../changes/{change_id}/documents/{document_type}` takes an
optional, repeatable query parameter `replaces` (at most five ids,
`?row_version=0&replaces=<id>&replaces=<id>`): the member's current documents of the same type,
read from `GET /api/v1/members/{member_id}/documents`, that the file supersedes when the change is
approved. A current document nobody names stays current, except a photo or signature. An id that is
not a current document of this member and type is `422` `member.document_replacement_invalid`; an
upload after which approval would leave more than five current files of the type is `409`
`member.document_limit_reached`, so a member already at five names one. Removing the proposed file
forgets what it named. In the change detail, each entry of `documents` has `replaces`: `id`,
`document_type`, `expires_on` and `uploaded_at` of each named document that is still current, and
for a photo or signature the current one it will supersede.

A proposal has its own rate-limit policy, `member-change-proposal` (30 a minute per user), because
its answer tells whether a stated value equals the one held: by `changed_fields` on the detail, or
by `member.change_empty`. That slows, but does not stop, guessing a value the caller sees masked.
`member.change_empty` is answered only after every stated section passed its rules and the whole
change its size bound (`member.change_too_large`), and each one
writes a `DENIED` `member.change_propose` audit row with the member and the section names, never a
value.

**Identifiers** (#537). The `PUT` body is `row_version` and `identifiers`, the whole set of a
`DRAFT` member (at most six): `identifier_type` (`NATIONAL_ID`, `PASSPORT`, `TAX_ID`,
`REGISTRATION_NUMBER`, `PHONE`, `EMAIL`), `value` and, for a national ID or passport only,
`expires_on` (`dd-MM-yyyy`). One left out is removed. One per type; an individual holds no
registration number. Values are kept normalised: a phone number in E.164 (without a `+` it is read
in the organisation's country), a document number upper-cased without spaces or hyphens, an email
in lower case. Only the general shape is checked. The `PUT` does not compare values with other
members'; a duplicate is refused at submission (#543). The `GET` returns each current identifier
with `id`, `identifier_type`, `value`, `verification_status` and `expires_on`; it is the only answer
that holds identifier values. Only the person who captured a `DRAFT` member gets them whole. For
anyone else, and after `DRAFT`, `masked` is `true`: the last four characters show (fewer for a
short value, so that at least half is hidden), and an email keeps its first character and domain.

**Next of kin, nominees and beneficiaries** (#539). The `PUT` body is `row_version` and
`related_parties`, the whole set of a `DRAFT` member (at most 20): `relation_kind` (`NEXT_OF_KIN`,
`NOMINEE`, `BENEFICIARY`), `full_name`, `relationship`, and optionally `contact`,
`allocation_percent` (a decimal string, nominees only), `date_of_birth` (`dd-MM-yyyy`),
`guardian_name` with `guardian_contact`, and `identification_type` (`NATIONAL_ID`, `PASSPORT`,
`BIRTH_CERTIFICATE`) with `identification_number`. A party left out is removed. A nominee needs a
contact, a share and a date of birth, and a guardian when under 18 on the business date. Shares may
total less than 100.00 while drafted, never more; submission (#543) asks for exactly 100.00 when
any nominee exists, and a next of kin. The `GET` returns each current party with its `id`; only the
person who captured a `DRAFT` member gets `contact`, `guardian_contact` and
`identification_number` whole, otherwise `masked` is `true` and at most the last four characters
show.

**Search** (#537). `POST /api/v1/members/search` is a read sent as a `POST`, so that no criterion
is in a URL: it takes no `Idempotency-Key` and has its own rate-limit policy,
`member-search` (30 a minute per user). That slows, but does not stop, guessing a masked identifier
by searching for its candidates. A search by `identifier` writes one `member.identifier_search`
audit row (who, the identifier type and the hit count; never the value), even when nothing matches;
a name or number search writes nothing.
The body holds exactly one of `member_number` (whole, case as stored), `name` (any part of the
display name, at least 3 characters after trimming, case ignored; `%` and `_` are literal) or
`identifier` (`identifier_type` and the whole `value`, normalised as a stored one is), with
`page` (default 0) and `size` (default 25, at most 100). The answer is the list's page: no
identifier, date of birth, person or address. Every status is searched, and a branch-scoped caller
finds only its branches' members. An identifier is compared by its blind index, so no stored value
is opened; a tenant that has stored none answers an empty page. A name search has no trigram index:
it reads every member name of the tenant.

**Identity verification** (#538, ADR 0062 D8). The `POST` checks one current identifier of a
`SUBMITTED` member, or of an imported member (#549) who is `ACTIVE`, `DORMANT` or `SUSPENDED` and
whose number is not yet `VERIFIED` (a `FAILED` one may be checked again): `row_version`, `outcome` (`VERIFIED`, `NOT_VERIFIED`), `document_seen`
(`NATIONAL_ID_CARD`, `PASSPORT`, `REGISTRATION_CERTIFICATE`, `TAX_CERTIFICATE`) and, to verify,
`document_number`, typed from the document. It is normalised as a stored identifier is and compared
by blind index; a mismatch is refused and audited, and `NOT_VERIFIED` can still be recorded (no
number is needed, and a `document_number` sent with it is ignored). The document must prove the
identifier, for either outcome: a `NATIONAL_ID` takes a `NATIONAL_ID_CARD`, a `PASSPORT` a
`PASSPORT`, a `TAX_ID` a `TAX_CERTIFICATE` and a `REGISTRATION_NUMBER` a
`REGISTRATION_CERTIFICATE`. A phone number or email address is not verified. Whoever captured or
submitted the application cannot verify it (unless `require_maker_checker_for_identity_verification`
is off; then the check is audited `HIGH` as a self-approval), and whoever uploaded or approved a legacy file cannot
verify the members it brought in (unless the tenant's switch
`require_maker_checker_for_member_import_verification` is off; then the check is audited `HIGH` as
a self-approval). Approving a member change that adds such a number to an imported member is
refused to them in the same way (`403` `member.verifier_is_maker`). The `POST` has its own rate-limit policy,
`member-verification` (30 a minute per user). The identifier's `verification_status` becomes `VERIFIED` or
`FAILED` and the member's `row_version` moves. The server chooses the source: the one the tenant's
pack names, or `MANUAL` with `fallback_reason` `SOURCE_NOT_CONFIGURED` while no adapter for it
exists; with no binding or no such pack value, plain `MANUAL`. The `GET` returns `id`, `source`,
`outcome`, `document_seen`, `external_reference`, `fallback_reason`, `verified_by` and
`verified_at`, never an identifier value.

**Employments** (#540). The `PUT` body is `row_version` and `employments`, the whole set of a
`DRAFT` member (at most 20): `employer_id`, `payroll_number` (optional; upper-cased without spaces;
`A-Z`, `0-9`, `/`, `.`, `-`; 1-40), `from_date` and `to_date` (`dd-MM-yyyy`, inclusive; no
`to_date` means current). One left out is removed. Periods of one employer may not overlap. An
employer that is not `ACTIVE` takes no new employment; an existing one may be kept or closed.
Payroll numbers are encrypted, returned by this `GET` only, and masked for anyone but a draft's
author. No two current employments of one employer may hold the same payroll number on the same
day, a future end date included. The `GET` gives each employment its `employer_code` and
`employer_name` as approved, so a holder of `member.view` needs no `employer.view` to read them.

| Status | Code | When |
| --- | --- | --- |
| `403` | `member.not_author` | Another person replaces them; audited `DENIED` |
| `400` | `validation_failed` | A missing field, a null element or an over-long value |
| `409` | `member.payroll_number_duplicate` | An employment holds it on those days; audited `DENIED` |
| `422` | `member.employment_period_invalid` | An end before the start, or a year outside 1 to 9999 |
| `422` | `member.employment_periods_overlap` | Two periods of one employer overlap |
| `422` | `member.employment_employer_unavailable` | The employer is unknown or not `ACTIVE` |
| `422` | `member.payroll_number_invalid` | Not the shape of a payroll number |
| `422` | `member.employment_not_allowed` | The member is not an individual |

**Whom a member signs for** (#541). `GET /api/v1/members/{member_id}/mandates?page&size` returns a
page of the members that currently record this one as a signatory: `member_id`, `member_type`,
`status`, `member_number`, `display_name`, `mandate_rule` and `role`, by name. It needs
`member.view` at the named member's home branch or tenant-wide, with the usual single refusal for
an unknown or invisible id, and lists and counts only members of branches the caller can view.

**Personal data** (ADR 0062 P11). A mutation returns no personal data, since the idempotency store
keeps responses. The date of birth is encrypted at rest under the tenant's data key and appears in
the detail only. The list has no name filter, because access logs record query strings; search by
name in the body instead.

A branch-scoped caller gets the same `403` for an unknown id and a member of another branch; only a
tenant-wide holder gets a `404`. On the list, a `branch_id` outside the caller's branches (unknown
ones included) is a `403` too.

| Status | Code | When |
| --- | --- | --- |
| `400` | `validation_failed` | A missing or malformed field, or a future date of birth |
| `400` | `invalid_parameter` | An unknown `status` filter, a page or size out of bounds, a search without exactly one criterion, or a name under 3 characters |
| `403` | `forbidden` | The permission is missing (named), or the member is not visible |
| `403` | `member.not_author` | Another person amends a draft; audited `DENIED` |
| `403` | `member.verifier_is_maker` | The captor, a submitter (identity switch on) or an importer verifies, or an importer approves a change that adds a number; audited `DENIED` |
| `409` | `member.not_submitted` | A verification of a member that is not `SUBMITTED` (not imported) |
| `409` | `member.verification_not_open` | An imported member who is leaving or has left |
| `409` | `member.identifier_already_verified` | An imported member's number is already `VERIFIED` |
| `422` | `member.identifier_not_verifiable` | A verification of a phone number or email address |
| `422` | `member.document_not_matching` | A verification whose `document_seen` does not prove the identifier |
| `422` | `member.document_number_required` | `VERIFIED` without `document_number` |
| `422` | `member.identifier_mismatch` | The number typed is not the recorded one; audited `DENIED` |
| `404` | `resource_not_found` | An unknown member, for a tenant-wide holder |
| `409` | `member.not_draft` | The member has left `DRAFT` |
| `409` | `member.stale` | `row_version` is not the current one |
| `409` | `member.business_date_missing` | No business date for a language other than `en`, or for a nominee without a guardian |
| `409` | `data_keys.unavailable` | A date of birth cannot be sealed or opened: no usable data key |
| `409` | `regulatory.binding_missing` | A language other than `en`, and no regulatory binding in force |
| `409` | `regulatory.pack_version_missing` | A language other than `en`, and no pack version in force |
| `422` | `member.member_type_not_supported` | A type other than `INDIVIDUAL` |
| `422` | `member.home_branch_not_active` | The home branch is not an active branch of the tenant |
| `422` | `member.language_not_supported` | A language the pack does not support |
| `422` | `member.duplicate_address_type` | Two addresses of one type |
| `422` | `member.display_name_too_long` | The names together exceed 200 characters |
| `422` | `member.identifier_invalid` | A value without the shape of its type |
| `422` | `member.identifier_type_repeated` | Two identifiers of one type |
| `422` | `member.identifier_type_not_allowed` | A type this kind of member does not hold |
| `422` | `member.identifier_expiry_not_allowed` | An expiry date on a type that does not expire |
| `422` | `member.nominee_incomplete` | A nominee without a contact, share or date of birth |
| `422` | `member.allocation_not_allowed` | A share for someone who is not a nominee |
| `422` | `member.allocation_invalid` | A share outside 0.01-100.00 or with more than two decimals |
| `422` | `member.allocation_exceeded` | The nominees' shares total more than 100.00 |
| `422` | `member.guardian_required` | A nominee under 18 without a guardian |
| `422` | `member.guardian_incomplete` | A guardian's name or contact without the other |
| `422` | `member.identification_incomplete` | An identification type or number without the other |
| `422` | `member.identification_invalid` | A number without the shape of its document |
| `422` | `member.related_party_contact_invalid` | A contact of digits alone that is not a valid phone number |
| `409` | `member.admission_branch_not_selected` | A fee is due and the caller is not working in the home branch |
| `409` | `member.admission_fee_currency` | The entrance fee is not in the functional currency |
| `409` | `member.payment_reference_missing` | A fee is due and the proof of payment has no reference |

**Consents and data-subject requests** (#542). All dates are `dd-MM-yyyy`.

| Route | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/members/{member_id}/consents` | `member_consent.record`, home branch | `201` `{id}` |
| `GET /api/v1/members/{member_id}/consents` | `member.view`, home branch | `200`, current and history |
| `POST /api/v1/data-subject-requests` | `data_subject_request.manage` | `201` mutation answer |
| `GET /api/v1/data-subject-requests?status&overdue&member_id&page&size` | `data_subject_request.view` | `200`, a page |
| `GET /api/v1/data-subject-requests/response-period` | `data_subject_request.manage` | `200` `{response_days}` |
| `GET /api/v1/data-subject-requests/{request_id}` | `data_subject_request.view` | `200` |
| `GET /api/v1/data-subject-requests/expired-records` | `data_subject_request.view` | `200`, a page |
| `GET /api/v1/data-subject-requests/{request_id}/export` | `data_subject_request.manage` | `200` |
| `POST /api/v1/data-subject-requests/{request_id}/complete` | `data_subject_request.manage` | `200` |
| `POST /api/v1/data-subject-requests/{request_id}/refuse` | `data_subject_request.manage` | `200` |
| `POST .../{request_id}/approve-erasure` | `data_subject_request.approve` | `200` |

A mutation answers `{id, status, row_version}`; the request permissions are tenant-wide. A consent
body is `purpose`, optional `channel` (`MARKETING` only), `granted`, `method` and
`wording_version`. A request body is `member_id`, `kind` (`ACCESS`, `RECTIFICATION`, `ERASURE`,
`OBJECTION`), optional `received_on` (default the business date) and `due_on`, which is required
when no pack states a response period and refused when it differs from the pack's;
`response-period` says which (`response_days`, `null` where none is stated). Each request and each
expired record has the member's `member_number` (`null` before admission) and `display_name`, which
need no `member.view`. The consents read has `current_wordings`, the wording version in use per
purpose, from the tenant settings `member_consent_wording_processing`, `..._marketing` and
`..._credit_bureau`; a purpose whose setting is unset is absent, and nothing refuses another
version. `complete`
takes `outcome_code` and never completes an erasure; `refuse` takes `reason`, which is not kept
for an erased member.

`approve-erasure` takes `confirmation`: the member number, or the display name of an applicant
without one, read from the `subject` (`member_number`, `display_name`, `status`) that `GET
/{request_id}` shows for an erasure. A mismatch is `422` `member.erasure_confirmation_mismatch`.
Approval also closes the member's other open requests.

The export answers one **open** access request (else `409` `data_subject_request.not_open`) with
everything held, ended and replaced records carrying `ended_at`; `documents` holds each file's
metadata, not the file. `signatory_changes` holds what changes proposed for other members say of
this member as their signatory: `member_id` (the other member), `status`, `proposed_at`,
`decided_at`, `old_role` and `new_role` (null on a side that does not name them), and nothing else
of the change. The member's identifiers are in
full; related parties' contacts and identification numbers are masked. It is a JSON attachment
(`data-export-<request_id>.json`), audited each time, and limited by `member-data-export` (5 a
minute per user). Refusals of erasure are
`409` `member.erasure_current_member`,
`member.erasure_application_in_progress`, `member.erasure_retention_not_configured`,
`member.erasure_retention_not_elapsed` and `member.erasure_already_erased`; the recorder approving
is `403` `data_subject_request.approver_is_requester`. A change to an erased member is `409`
`member.erased`.


### Employers (#540)

**The tenant's employer register** (ADR 0062 P15). Base path: `/api/v1/tenant/employers`. Every
registration, change, deactivation and reactivation is proposed by one person and approved or
rejected by another, unless its proposer withdraws it first; one proposal waits at a time. `code`
never changes; several employers may share a `check_off_code`. Codes are stored canonical (NFKC,
upper case, no spaces; `A-Z`, `0-9`, `/`, `.`, `-`; 1-40). The view held at any one branch is enough
to list and read.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/employers?status&pending&q&page&size` | `employer.view` | `200` page, by code |
| `GET /api/v1/tenant/employers/capture-options?q&page&size` | `member.capture`, tenant-wide or at any branch | `200` page of `ACTIVE` employers, by code: `{id, code, name}` |
| `GET /api/v1/tenant/employers/{employer_id}` | `employer.view` | `200` the employer |
| `POST /api/v1/tenant/employers` `{code, name, check_off_code}` | `employer.manage` | `201` `PENDING_APPROVAL` |
| `PUT .../{employer_id}` `{row_version, name, check_off_code}` | `employer.manage` | `200` |
| `POST .../{employer_id}/deactivate`, `/reactivate` `{row_version}` | `employer.manage` | `200` |
| `POST .../{employer_id}/approve` `{row_version}` | `employer.approve`; not the proposer unless `require_maker_checker_for_employers` is off | `200` |
| `POST .../{employer_id}/reject` `{row_version, reason}` | `employer.approve`; not the proposer unless `require_maker_checker_for_employers` is off | `200` |
| `POST .../{employer_id}/withdraw` `{row_version}` | `employer.manage`; the proposer only | `200` |

`pending=true` lists every employer with a registration, change, deactivation or reactivation
waiting, whatever its status (`pending=false` the others). `q` matches part of the name or code in
any case (at most 200 characters; blank means no filter); `%` and `_` are ordinary characters. All
filters combine, and the order stays by code.

A withdrawn change, deactivation or reactivation leaves the employer as it was. A withdrawn
registration becomes `WITHDRAWN` and frees its code, as a `REJECTED` one does.
`proposal_withdrawn` is `true` when the last proposal ended this way; `decided_by` is then the
proposer.

| Status | Code | When |
| --- | --- | --- |
| `403` | `member.employer_self_decision` | The proposer decides while the switch is on; audited `DENIED` |
| `403` | `member.employer_not_proposer` | Another person withdraws; audited `DENIED` |
| `404` | `resource_not_found` | No such employer in the tenant |
| `409` | `member.employer_code_taken` | A live employer holds the code |
| `409` | `member.employer_change_pending` | A proposal already waits |
| `409` | `member.employer_not_changeable` | The status does not allow the proposal |
| `409` | `member.employer_not_pending` | Nothing waits |
| `409` | `member.employer_stale` | `row_version` is not the current one |
| `422` | `member.employer_unchanged` | A change stating the approved values |
| `400` | `validation_failed` | A missing, empty or over-long field |
| `422` | `member.employer_value_invalid` | Characters not allowed, a value blank once trimmed, or a `q` over 200 |
| `422` | `member.employer_reason_required`, `_too_long` | A missing, blank or over-long reason |

### By-laws (#534)

**The tenant's versioned by-laws** (ADR 0062 D6, P13). Base path: `/api/v1/tenant/bylaws`. A version
is proposed whole by one person and approved or rejected by another; an approval supersedes the
approved version the day before the new one starts.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/bylaws?status&page&size` | `bylaw.view` | `200` page, highest number first |
| `GET /api/v1/tenant/bylaws/{bylaw_version_id}` | `bylaw.view` | `200` the version |
| `POST /api/v1/tenant/bylaws` | `bylaw.propose` | `201` the `PENDING` version |
| `POST .../{bylaw_version_id}/approve` | `bylaw.approve`; not the proposer unless `require_maker_checker_for_bylaws` is off | `200` |
| `POST .../{bylaw_version_id}/reject` `{reason}` | `bylaw.approve`; not the proposer unless `require_maker_checker_for_bylaws` is off | `200` |
| `POST .../{bylaw_version_id}/withdraw` | `bylaw.propose`; the proposer only | `200` |

A version is returned with `parameters` as an object by parameter name. A proposal is
`{effective_from, parameters: [{parameter_key, value}]}` with `effective_from` in
`dd-MM-yyyy`, from the business date to one year after it, and after the approved version's start.
These keys
are stated: `entrance_fee` (`{"amount": "500", "currency": "KES"}`, the amount a decimal string,
zero allowed, in the functional currency), `exit_notice_days` (0 to 365), `dormancy_months` (1 to
120), `allowed_member_types` (a non-empty list of distinct member types) and
`minimum_share_capital` (money, as `entrance_fee`; ADR 0064). Only the last may be left out, and a
compulsory share product is then refused with `member.bylaw_parameter_missing`. One version may be
`PENDING`. A proposal whose start has passed can no longer be approved: withdraw it and propose
again. The values are checked again at approval.

Two optional keys say where a member's money goes when the officer states no split (#569, ADR 0067
M5). `payment_allocation_priority` is a list of each of `FEE`, `LOAN`, `SHARES` and `DEPOSIT` once,
in the order they are paid; without it that is the order. `excess_money_route` is `SAVINGS` or
`PAYABLE`, for what is left once nothing is due; without it, and while no product keeps savings, the
society holds the money for the member. A third, `cheque_bounce_fee` (#580), is what a member owes
when their cheque bounces; without it, or at zero, they owe nothing. A fourth,
`minimum_monthly_deposit` (money; #589, ADR 0068 N4), is the least a member pays into their
non-withdrawable deposits each month.

Three more say how those deposits earn their yearly interest (#593, ADR 0068 N6).
`deposit_interest_basis` is `YEAR_END_BALANCE` or `WEIGHTED_AVERAGE` (the mean of the month ends);
without it no yearly interest can be declared. `deposit_interest_source` is `EXPENSE`, a cost of
the year it was earned in, or `SURPLUS`, a share of what the year left over; without it, `EXPENSE`.
`deposit_interest_default_route` is `DEPOSITS`, `SAVINGS`, `CASH` or `PAYABLE`, for an account that
names no route; without it, `DEPOSITS`. The by-laws in force on the year's last day decide the first
two.

Two ask for notice of a large withdrawal of savings (#595), and are stated together
(`422` `member.bylaw_parameter_required`): `withdrawal_notice_above` (money, the most that is paid at
once) and `withdrawal_notice_days` (1 to 90).

Four are what a member needs before a loan (ADR 0069 N5), each on its own: `loan_deposit_multiple`
and `loan_minimum_net_pay_percent` (decimal strings above 0 and up to 100, at most 6 decimals),
`loan_minimum_membership_months` (1 to 120) and `loan_minimum_share_capital` (money). The terms of a
loan product may be stricter, never looser.

A value may be stricter than the tenant's market allows, never looser: `exit_notice_days` may not
pass the pack's `max_exit_notice_days`, nor `dormancy_months` fall below its `min_dormancy_months`,
on the version's start date. The reads list each value the law has since overtaken in
`legal_limit_breaches` (`[{parameter, stated, legal_limit, limit_kind}]`, `limit_kind` being
`MAXIMUM` or `MINIMUM`). `parameters` keeps what the society adopted, and the platform applies the
legal limit until it is amended. The list is empty in a mutation's answer and for a version that
no longer applies.

| Status | Code | When |
| --- | --- | --- |
| `403` | `forbidden` | The permission is missing (named) |
| `403` | `member.bylaw_self_decision` | The proposer approves or rejects while the switch is on; audited `DENIED` |
| `403` | `member.bylaw_not_proposer` | Another person withdraws; audited `DENIED` |
| `404` | `resource_not_found` | No version has this id in the tenant |
| `409` | `member.bylaw_pending_exists` | A version already awaits a decision |
| `409` | `member.bylaw_version_conflict` | Two proposals took one version number |
| `409` | `member.bylaw_not_pending` | The version is not `PENDING` |
| `409` | `member.business_date_missing` | The tenant has no business date |
| `422` | `member.bylaw_parameter_unknown`, `_duplicate`, `_required` | The set of keys is wrong |
| `422` | `member.bylaw_value_invalid` | A value its key does not admit |
| `422` | `member.bylaw_beyond_legal_limit` | A value looser than the law; the detail states the limit |
| `422` | `member.bylaw_currency_not_functional` | A fee in another currency |
| `422` | `member.bylaw_date_invalid` | A year outside 1 to 9999 |
| `422` | `member.bylaw_effective_from_past` | A start before the business date |
| `422` | `member.bylaw_effective_from_too_far` | A start more than one year ahead |
| `422` | `member.bylaw_starts_before_predecessor` | A start not after the approved version's |
| `422` | `member.bylaw_reason_required`, `_too_long` | A rejection's reason (1 to 500 characters) |

A module reads the by-laws through `SocietyPolicy` (`member::policy`) by date: the version whose
window holds the date, or `409 member.bylaw_version_missing` (`member.bylaw_parameter_missing` for
a value it does not state). A value looser than the law is answered as the legal limit on that date.

### Notification Templates (#536)

**The messages a tenant sends to its members** (ADR 0062 D13, W7). Base path:
`/api/v1/tenant/notification-templates`. The platform seeds English and Kiswahili defaults; a
tenant sets its own text for an event, channel and language.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET ...?event_code&channel&language&page&size` | `notification_template.view` | `200` page |
| `PUT .../{event_code}/{channel}/{language}` | `notification_template.manage` | `200` |

The list holds the tenant's own templates first, then the platform defaults (`scope` is `TENANT`
or `PLATFORM`), and each names its event's `placeholders` and `required_placeholders`. A `PUT` body
is `{subject, body, active}` and an optional `row_version`, that of the tenant's own template as
read: `409` `notification.template_stale` when it has moved or the tenant has none. `subject` is one
line of at most 200 characters, for `EMAIL` only; `body` is at most 480 characters for `SMS` and
4000 for `EMAIL`.
Text holds only the event's `{placeholder}` names: `member_name` and `society_name` for every
event; `member_number` from admission on; `due_date` for `member.kyc.due`; `code` for
`member.acknowledgement.requested`, which requires it and is SMS only. An inactive template is
ignored, so the platform default is sent. A message takes the member's language, then the pack's
default, then English; with no pack binding the default is English, and only `en` can be set.
An existing template can be switched off even when the pack no longer supports its language.
Repeating the current content changes and records nothing.

### Payment file profiles (#568)

**How a statement, payout or check-off file is laid out** (ADR 0067 M9). A profile never changes: a
new layout is a new profile, and the old one is retired. Every mutation of this section and the next
is an idempotent tenant mutation in the default transaction, checked tenant-wide.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/payment-file-profiles?kind&status&page&size` | `settlement_account.view` | `200` page, by code |
| `GET /api/v1/tenant/payment-file-profiles/{file_profile_id}` | `settlement_account.view` | `200` |
| `POST /api/v1/tenant/payment-file-profiles` `{code, name, kind, format, layout}` | `file_profile.manage` | `201` |
| `POST .../{file_profile_id}/retire` | `file_profile.manage` | `200` |

A code is `^[A-Z][A-Z0-9_]{0,39}$`. `kind` is `STATEMENT`, `PAYOUT_BATCH`, `CHECKOFF_SCHEDULE` or
`CHECKOFF_REMITTANCE`; `format` is `CSV`, or `CAMT_053` or `MT940` for a statement. `layout` is
required for `CSV` and refused for the other two. Its fields and the meanings a column may have are
in [the payment schema](../database/payments-erd.md#profile-definitions).

| Status | Code | When |
| --- | --- | --- |
| `403` | `forbidden` | The permission is missing (named) |
| `404` | `resource_not_found` | No profile has this id in the tenant |
| `409` | `payments.file_profile_code_taken` | The tenant has a profile of this code |
| `409` | `payments.file_profile_retired` | The profile is already retired |
| `409` | `payments.file_profile_in_use` | A pending or approved settlement account uses it |
| `422` | `payments.code_invalid`, `payments.name_invalid` | A code or name is not admissible |
| `422` | `payments.file_profile_layout_invalid` | The layout could not read or write this kind of file |

### Settlement accounts (#568)

**The society's bank accounts, mobile-money floats and cheque-clearing accounts** (ADR 0067 M2, M3),
each standing on the GL account its mapping set maps to `SETTLEMENT` and posting in one branch. One
person proposes an account and another approves or rejects it.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/settlement-accounts?status&page&size` | `settlement_account.view` | `200` page, by code |
| `GET /api/v1/tenant/settlement-accounts/{settlement_account_id}` | `settlement_account.view` | `200` |
| `POST /api/v1/tenant/settlement-accounts` | `settlement_account.propose` | `201` the `PENDING` account |
| `PUT .../{settlement_account_id}/settings` | `settlement_account.propose` | `200`; an `APPROVED` account only |
| `POST .../{settlement_account_id}/approve` | `settlement_account.approve`; not the proposer, unless the tenant switched `require_maker_checker_for_settlement_accounts` off | `200` |
| `POST .../{settlement_account_id}/reject` `{reason}` | `settlement_account.approve`; never the proposer | `200` |
| `POST .../{settlement_account_id}/withdraw` | `settlement_account.propose`; the proposer only | `200` |
| `POST .../{settlement_account_id}/close` | `settlement_account.approve` | `200`; for good |

A proposal is `{code, name, kind, branch_id, mapping_set_id, provider_code, account_number,
statement_profile_id, payout_profile_id, statement_expected, float_minimum, float_maximum}`. `kind`
is `BANK`, `MOBILE_MONEY_FLOAT` or `CHEQUE_CLEARING`; `provider_code` is the tenant's own label; the
float limits are decimal strings in the functional currency. Everything from `provider_code` on is
optional. The account number is stored encrypted and only ever answered as `account_number_masked`.
The settings are `{row_version, name, statement_profile_id, payout_profile_id, statement_expected,
float_minimum, float_maximum}`, replaced whole. The code, kind, branch, mapping set, GL account and
account number never change: close the account and propose another.

| Status | Code | When |
| --- | --- | --- |
| `403` | `forbidden` | The permission is missing (named) |
| `403` | `payments.settlement_account_self_decision` | The proposer approves while a second person is required, or rejects; audited `DENIED` |
| `403` | `payments.settlement_account_not_proposer` | Another person withdraws; audited `DENIED` |
| `404` | `resource_not_found`, `accounting.mapping_set_not_found` | No account, or no mapping set, has this id in the tenant |
| `409` | `payments.settlement_account_code_taken` | A pending, approved or closed account has this code |
| `409` | `payments.settlement_account_gl_account_taken` | A pending or approved account stands on this GL account |
| `409` | `payments.settlement_account_not_pending`, `payments.settlement_account_not_approved` | The act does not fit the status |
| `409` | `payments.settlement_account_stale` | `row_version` is not current |
| `409` | `payments.settlement_account_paying_out` | The account is not closed while a payout batch out of it is unfinished (#572) |
| `422` | `payments.code_invalid`, `payments.name_invalid`, `payments.settlement_account_invalid` | A value is not admissible |
| `422` | `payments.settlement_account_not_mapped` | The mapping set maps no `SETTLEMENT` account |
| `422` | `payments.settlement_account_currency_not_functional` | The GL account is in another currency |
| `422` | `payments.settlement_account_branch_not_active` | The branch is not an active branch of the tenant |
| `422` | `payments.file_profile_not_usable` | No active profile of the needed kind has this id |
| `422` | `payments.reason_required`, `payments.reason_too_long` | A rejection's reason (1 to 500 characters) |

### Tills and their sessions (#570)

**Where a branch keeps its cash** (ADR 0067 M10). A `TILL` is a teller's drawer and has a cash limit;
a `VAULT` is the branch's store, one active per branch, and its limit is optional. One person holds
one till on one business date, in a session. Every permission is checked at the till's branch, held
tenant-wide or there.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tills?status&branch_id&page&size` | `till.view` | `200` page, by code, of the branches the caller may see |
| `GET /api/v1/tills/{till_id}` | `till.view` | `200`, with `cash_balance` and `over_limit` |
| `GET /api/v1/tills/{till_id}/sessions?page&size` | `till.view` | `200` page, newest day first |
| `POST /api/v1/tills` | `till.manage` | `201`, empty and `ACTIVE` |
| `PUT /api/v1/tills/{till_id}` | `till.manage` | `200`; the name and the limit |
| `POST /api/v1/tills/{till_id}/close` | `till.manage` | `200`; empty and in no session, for good |
| `POST /api/v1/tills/{till_id}/sessions` | `till_session.operate` | `201`, `OPEN` on the current business date |
| `GET /api/v1/till-sessions/mine` | `till.view` | `200`; the till the caller holds |
| `GET /api/v1/till-sessions/{till_session_id}` | `till.view` | `200` |
| `GET /api/v1/till-sessions/{till_session_id}/movements?newest_first&page&size` | `till.view` | `200` page of the cash in and out, in order unless `newest_first=true` |
| `POST /api/v1/till-sessions/{till_session_id}/count` | `till_session.operate`; the holder | `200`, `BALANCING` |
| `POST /api/v1/till-sessions/{till_session_id}/resume` | `till_session.operate`; the holder | `200`, `OPEN` again, its count dropped |
| `POST /api/v1/till-sessions/{till_session_id}/variance/approve` | `till_session.supervise`; not the holder, unless the tenant switched `require_maker_checker_for_till_variances` off | `200`, the difference `APPROVED` and posted |
| `POST /api/v1/till-sessions/{till_session_id}/close` | `till_session.operate`; the holder | `200`, `CLOSED` |
| `POST /api/v1/till-sessions/{till_session_id}/reopen` `{reason}` | `till_session.supervise`; never the holder | `200`, `OPEN` again |

A till is `{branch_id, code, name, kind, cash_limit}`, in the tenant's functional currency; an update
is `{row_version, name, cash_limit}`. Amounts are decimal strings. The branch, code, kind and
currency never change.

`mine` is a teller's own page: `{business_date, denominations, till, session, totals}`. The session
is the one the caller still has to close, whatever its date, or else theirs of the current business
date; `till` and `session` are `null` when they have neither. `denominations` are the notes and coins
a count may name, and `totals` holds `{type, count, amount}` for each type of movement of the
session, signed as the movements are. A movement's `origin` is `{type, id, number, member_id}`, the
`RECEIPT`, `PAYOUT`, `CASH_TRANSFER` or `TREASURY_TRANSFER` it was made for, and `null` for an
opening or a difference; only a receipt and a payout have a number and a member.

A count is `{denominations: [{value, count}], variance_reason}`: at most 50 values, each once, and
each one of the tenant's `cash_denominations` when it states them. An empty list says that there is
no cash. The count is compared with what the till should hold (`expected_closing`). A difference
(`variance`, counted less expected) needs a reason and waits `PENDING`: the session cannot close
until it is approved (#574). Until then the holder may resume and count again, which is also how a
wrong count is refused. The approval posts `CASH_OVER` or `CASH_SHORT` in the till's branch, where
the approver works, on the current business date, with the tenant's own rule and
`payments_mapping_set_id`; the till then holds what was counted. The response names the approver
(`variance_decided_by`), the journal and whether the holder approved it themselves.

A teller's till closes only when it is empty, so its cash goes to the vault after the count. A vault
closes holding what was counted. Counting and closing need no open business day, so yesterday's
session can always be ended; opening, resuming and reopening need one, and a session is resumed or
reopened only on its own business date.

| Status | Code | When |
| --- | --- | --- |
| `403` | `forbidden` | The permission is missing (named), or a branch-scoped caller names a till or session it may not see (unnamed) |
| `403` | `payments.till_session_not_teller` | The caller does not hold the till |
| `403` | `payments.till_session_self_reopen` | The holder reopens their own session; audited `DENIED` |
| `403` | `payments.till_variance_self_decision` | The holder approves their own difference while the switch is on; audited `DENIED` |
| `404` | `resource_not_found` | A tenant-wide holder names an unknown till or session |
| `409` | `payments.till_code_taken`, `payments.vault_exists` | A till has this code; the branch has an active vault |
| `409` | `payments.till_stale` | `row_version` is not current |
| `409` | `payments.till_closed`, `payments.till_not_empty` | The till is closed; it still holds cash |
| `409` | `payments.till_in_session` | The till has a session that is not closed |
| `409` | `payments.till_in_use` | A transfer to or from the till is open |
| `409` | `payments.teller_session_exists` | The caller already had a session on this business date |
| `409` | `payments.till_session_not_open` | The act does not fit the session's status or date |
| `409` | `payments.business_day_not_open` | The business date is not open |
| `409` | `payments.till_variance_pending`, `payments.cash_count_outdated` | The difference is not approved; the till no longer holds what was counted |
| `409` | `payments.till_variance_not_pending` | No difference waits |
| `422` | `payments.till_invalid`, `payments.name_invalid`, `payments.till_branch_not_active` | A value is not admissible |
| `422` | `payments.cash_count_invalid` | A note or coin is unknown, repeated or counted as nothing |
| `422` | `payments.reason_required`, `payments.reason_too_long` | A difference or a reopening without its reason (1 to 500 characters) |

### Cash transfers (#570)

**Cash that moves between two tills of the society**, the vault included. The person who holds the
source asks, another approves within their authority limit (`CASH_TRANSFER`), and the person who
holds the destination counts it in. The ledger and both tills move once, on receipt; until then the
cash is the sender's. Asking, deciding and cancelling are checked at the source's branch, receiving
at the destination's.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/cash-transfers?status&till_id&page&size` | `till.view` | `200` page, newest first, with an end in a branch the caller may see; `till_id` keeps those from or to one till |
| `GET /api/v1/cash-transfers/{cash_transfer_id}` | `till.view` | `200` |
| `POST /api/v1/cash-transfers` | `cash_transfer.request`; who holds the source | `201`, `PENDING` |
| `POST /api/v1/cash-transfers/{cash_transfer_id}/approve` | `cash_transfer.approve`; not the requester, unless the tenant switched `require_maker_checker_for_cash_transfers` off | `200` |
| `POST /api/v1/cash-transfers/{cash_transfer_id}/reject` `{reason}` | `cash_transfer.approve`; never the requester | `200` |
| `POST /api/v1/cash-transfers/{cash_transfer_id}/withdraw` | `cash_transfer.request`; the requester | `200` |
| `POST /api/v1/cash-transfers/{cash_transfer_id}/cancel` `{reason}` | `cash_transfer.approve` | `200`; an `APPROVED` transfer only |
| `POST /api/v1/cash-transfers/{cash_transfer_id}/receive` `{counted_amount}` | `till_session.operate`; who holds the destination. Tills of two branches also need `journal.post_inter_branch` | `200`, `RECEIVED`, with `journal_entry_id` |

A request is `{from_till_id, to_till_id, amount, reason}`; the reason is optional. The source must
hold the amount and the destination have room for it under its limit, both when it is asked and when
it is approved. A teller's till may still send after its count, once no difference waits; a vault
only while its session is `OPEN`. The destination needs an `OPEN` session of the current business
date. A count that is not the amount sent is refused and moves nothing: count again, or have the
transfer cancelled.

A receipt posts `CASH_TRANSFERRED` with the tenant's own rule and `payments_mapping_set_id`, one
journal for each branch.

| Status | Code | When |
| --- | --- | --- |
| `403` | `forbidden` | As above |
| `403` | `payments.till_session_not_teller`, `payments.cash_transfer_same_holder` | The caller does not hold the till; one person holds both |
| `403` | `payments.cash_transfer_self_decision`, `payments.cash_transfer_not_requester` | The requester decides; another person withdraws. Audited `DENIED` |
| `403` | `payments.authority_limit_exceeded` | The amount is above the approver's limit; audited `DENIED` |
| `404` | `resource_not_found` | A tenant-wide holder names an unknown till or transfer |
| `409` | `payments.cash_transfer_not_pending`, `payments.cash_transfer_not_approved` | The act does not fit the status |
| `409` | `payments.till_session_not_open`, `payments.till_closed`, `payments.business_day_not_open` | An end cannot take part now |
| `409` | `payments.till_cash_insufficient`, `payments.till_limit_exceeded` | The source holds too little; the destination has no room |
| `409` | `payments.cash_transfer_miscounted` | What was counted is not what was sent |
| `409` | `payments.mapping_set_missing` | The tenant states no `payments_mapping_set_id` |
| `422` | `payments.cash_transfer_invalid` | The tills are one, unknown, or in two currencies, or the amount does not fit |
| `422` | `payments.reason_required`, `payments.reason_too_long` | A rejection's or cancellation's reason |

A posting can also be refused by accounting, such as for a missing rule or a closed period.

### Statements (#571)

**The statements of a settlement account** (ADR 0067 M9), all tenant-wide. An upload answers at once
with an `UPLOADED` import; the file is then read, and the import becomes `PARSED` or `REFUSED`. Read
it until it is no longer `UPLOADED`.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/tenant/settlement-accounts/{settlement_account_id}/statement-imports?period_from&period_to` | `statement.import` | `201` the import |
| `GET /api/v1/tenant/statement-imports?settlement_account_id&status&page&size` | `statement.view` | `200` page, newest first |
| `GET /api/v1/tenant/statement-imports/{statement_import_id}` | `statement.view` | `200` |
| `GET /api/v1/tenant/statement-imports/{statement_import_id}/lines?match_status&page&size` | `statement.view` | `200` page, in the order of the file |

The body of the upload is the file itself (`application/octet-stream`, at most 10 MiB), laid out as
the account's statement profile says. `period_from` and `period_to` (`dd-MM-yyyy`, 1 to 366 days) are
the days it covers. A file is kept whole or not at all: when anything in it cannot be read the import
is `REFUSED`, its `findings` give up to 100 line numbers and codes (`FILE_UNREADABLE`,
`TOO_MANY_LINES` above 150,000, `COLUMN_MISSING`, `LINE_TOO_SHORT`, `DATE_INVALID`, `AMOUNT_INVALID`,
`DIRECTION_INVALID`, `REFERENCE_TOO_LONG`, `CURRENCY_OTHER`, `ACCOUNTS_MIXED`,
`OUTSIDE_PERIOD`), and the file is destroyed. It may be uploaded again once it is put right.

Periods may overlap: a transaction that an earlier file had is not kept twice, so `new_line_count`
can be below `line_count`, and the lines of an import are only those it brought. Two equal
transactions in one file are two.

| Status | Code | When |
| --- | --- | --- |
| `403` | `forbidden` | The caller lacks the permission tenant-wide |
| `404` | `resource_not_found` | The settlement account or the import is not the tenant's |
| `409` | `payments.settlement_account_not_approved`, `payments.statement_profile_missing` | The account is not in use, or says no layout |
| `409` | `payments.statement_duplicate` | The account has this very file, not refused |
| `422` | `payments.statement_period_invalid` | The period is upside down or longer than 366 days |
| `503` | `document_store.unavailable` | The document store cannot be used; try again |

### Payouts (#572)

**Where a member is paid** (ADR 0067 M4). The acts are checked at the member's home branch, held
tenant-wide or there. A body names either a bank account or a mobile-money number, never both, and
every answer shows the account masked, except the one that opens a proposal.
The answer of a change to an account or a payout leaves `decision_reason` out (`null`): it is kept for
a repeat of the call, where erasing a member does not reach. The reads show it.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/members/{member_id}/payout-accounts?page&size` | `payout.view` | `200` page, newest first |
| `POST /api/v1/members/{member_id}/payout-accounts` | `member_payout_account.propose` | `201` `PENDING` |
| `GET .../{payout_account_id}/details` | `member_payout_account.approve` | `200` a `PENDING` proposal in full; audited |
| `POST .../{payout_account_id}/approve`, `/reject` | `member_payout_account.approve` | `200`; a rejection takes a `reason` |
| `POST .../{payout_account_id}/withdraw` | `member_payout_account.propose` | `200`; the proposer only |
| `POST .../{payout_account_id}/end` | `member_payout_account.approve` | `200` `ENDED` |
| `GET /api/v1/member-payout-accounts?status&page&size` | `payout.view`, tenant-wide | `200` page, the queue of an approver |

An approval replaces the member's account of the same channel. Until then the old one stays in use.

**Payouts.** A product creates one; no route does. Each is checked at its own branch.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/payouts?status&channel&member_id&payout_batch_id&branch_id&payout_number&page&size` | `payout.view` | `200` page, latest first; a payout number is matched whole |
| `GET /api/v1/payouts/{payout_id}` | `payout.view` | `200` |
| `POST /api/v1/payouts/{payout_id}/channel` | `payout.prepare` | `200`; needs the `row_version` that was read |
| `POST /api/v1/payouts/{payout_id}/cancel` | `payout.approve` | `200` `CANCELLED`; the product takes the money back |
| `POST /api/v1/payouts/{payout_id}/confirm` | `payout.prepare` | `200` `CONFIRMED`, with the bank's `external_reference` if known |
| `POST /api/v1/payouts/{payout_id}/fail` | `payout.prepare` | `200` `FAILED`; the posting is reversed and the product takes the money back |

**Payout batches** may pay every branch, so all their routes are tenant-wide.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/payout-batches?status&page&size`, `/{payout_batch_id}` | `payout.view` | `200` |
| `POST /api/v1/payout-batches` | `payout.prepare` | `201` `PENDING`, with its count and total |
| `POST .../{payout_batch_id}/approve`, `/reject` | `payout.approve` | `200`; an approval queues the postings |
| `POST .../{payout_batch_id}/withdraw` | `payout.prepare` | `200`; the proposer only |
| `POST .../{payout_batch_id}/export` | `payout.prepare` | `200` `EXPORTED`, once every payout is posted |
| `GET .../{payout_batch_id}/file` | `payout.prepare` | `200` the file, the same one every time; audited |
| `POST .../{payout_batch_id}/settle` | `payout.prepare` | `200` `SETTLED`; confirms every payout still open |

A batch takes the oldest payouts that wait, at most 2,000, or the `payout_ids` it is given. The file is
made once, so that nobody is paid twice. Cancelling and failing also need what
accounting asks of a reversal: `journal.reverse`, a person other than the one whose posting it is,
and `journal.post_inter_branch` across branches.

| Status | Code | When |
| --- | --- | --- |
| `403` | `payments.payout_account_self_decision`, `payments.payout_batch_self_decision` | The proposer decides, while the tenant's switch is on, or rejects |
| `403` | `payments.payout_account_not_proposer`, `payments.payout_batch_not_proposer` | Another person withdraws |
| `409` | `payments.payout_account_already_proposed` | A proposal of that channel waits |
| `409` | `payments.payout_account_member_not_active` | The member was never admitted or has left |
| `409` | `payments.payout_account_wrong_status`, `payments.payout_wrong_status`, `payments.payout_batch_wrong_status` | It is not in the state the act needs |
| `409` | `payments.payout_stale` | The payout changed since it was read |
| `409` | `payments.payout_not_payable` | Nothing waits that the account could pay, or a stated payout does not |
| `409` | `payments.payout_account_missing` | A member in the batch no longer has an approved account |
| `409` | `payments.payout_profile_missing`, `payments.payout_file_not_encodable` | The account has no payout file layout, or its character set cannot hold a name |
| `409` | `payments.payout_batch_not_issued` | A payout of the batch still waits to be posted |
| `422` | `payments.payout_account_invalid`, `payments.payout_reference_invalid`, `payments.payout_batch_account_invalid` | The details, the reference or the settlement account cannot be used |
| `503` | `document_store.unavailable` | The document store cannot be used; try again |

### Receipts and held money (#573)

**Money the society received** (ADR 0067 M5 to M7). Each act is checked at the branch that holds the
money, tenant-wide or there. The reads show a branch-scoped caller its own branches' receipts.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/receipts?from&to&branch_id&member_id&employer_id&settlement_account_id&channel&status&receipt_number&page&size` | `receipt.view` | `200` page, latest first; a receipt number is matched whole |
| `GET /api/v1/receipts/{receipt_id}` | `receipt.view` | `200` the receipt, its parts and what the payer typed |
| `POST /api/v1/receipts` | `receipt.record` | `201` the receipt and what it paid |
| `POST /api/v1/receipts/{receipt_id}/reversals` | `receipt.request_reversal` | `201` `PENDING`; takes a `reason` |
| `GET /api/v1/receipt-reversals?status&receipt_id&page&size` | `receipt.view` | `200` page, latest first; `receipt_id` keeps those of one receipt |
| `POST /api/v1/receipt-reversals/{reversal_id}/approve`, `/reject` | `receipt.approve_reversal` | `200`; a rejection takes a `reason` |
| `POST /api/v1/receipt-reversals/{reversal_id}/withdraw` | `receipt.request_reversal` | `200`; the person who asked only |
| `GET /api/v1/members/{member_id}/obligations?amount` | `receipt.record`, in some branch | `200` what the member can pay and what is due, and what `amount` would pay and hold under the by-laws |
| `GET /api/v1/members/{member_id}/held-money` | `receipt.view` | `200` what is held, for each branch |
| `POST /api/v1/members/{member_id}/held-money/applications` | `receipt.record` | `201` a receipt with channel `INTERNAL` |
| `POST /api/v1/members/{member_id}/held-money/payouts` | `payout.prepare` | `201` a payout, `PENDING` |

A receipt names an approved bank or mobile-money account, the member, the amount and the bank's or
provider's `reference`. Without a `split` the by-laws' order decides what it pays; with one, every
part is stated and one that a product cannot take refuses the receipt. What nothing takes is held for
the member. `GET .../obligations` answers the same before anything is recorded: it locks nothing, so the
receipt decides again. **Repeating a reference with the same facts answers with the first receipt**, and with
other facts is refused, whatever `Idempotency-Key` it carries.

Approving a reversal undoes everything the receipt paid, or nothing. Accounting also asks for
`journal.reverse`, for a person other than whoever recorded the receipt, whatever the tenant's switch
says, and for `journal.post_inter_branch` across branches.
The answer to asking, approving, rejecting or withdrawing leaves the reasons out (`null`); the list
shows them.

| Status | Code | When |
| --- | --- | --- |
| `403` | `payments.receipt_reversal_self_decision` | The person who asked approves, while the tenant's switch is on, or rejects |
| `403` | `payments.receipt_reversal_not_requester` | Another person withdraws |
| `409` | `payments.receipt_reference_conflict` | The reference was recorded with other facts |
| `409` | `payments.receipt_member_left` | The member has left |
| `409` | `payments.business_day_not_open` | The business day is not open |
| `409` | `payments.receipt_part_declined` | A product cannot take a stated part |
| `409` | `payments.mapping_set_missing`, `payments.clearing_not_designated` | The tenant's or the account's mapping set is missing, or clears in another account |
| `409` | `payments.held_money_insufficient` | Less is held for the member in that branch, or money of the receipt has been used since |
| `409` | `payments.held_money_not_applied` | The member owes less than the held money to apply |
| `409` | `payments.receipt_wrong_status`, `payments.receipt_matched` | The receipt is not `ALLOCATED`, or a statement shows that its money came |
| `409` | `payments.receipt_reversal_already_requested`, `payments.receipt_reversal_not_pending` | A request waits already, or was decided |
| `422` | `payments.amount_invalid`, `payments.receipt_reference_invalid`, `payments.receipt_payer_reference_invalid`, `payments.receipt_value_date_invalid`, `payments.receipt_account_invalid` | The amount, a text, the day or the account cannot be used |

### Treasury transfers (#576)

**Money that moves between a vault, a bank account and a mobile-money float.** It is asked and
approved like a cash transfer, then sent, and is in transit until the other end shows that it
arrived. Asking, deciding, sending and cancelling are checked at the source's branch, receiving at
the destination's.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/treasury-transfers?status&expected_before&page&size` | `till.view` | `200` page, newest first, with an end in a branch the caller may see |
| `GET /api/v1/treasury-transfers/{treasury_transfer_id}` | `till.view` | `200` |
| `POST /api/v1/treasury-transfers` | `cash_transfer.request` | `201`, `PENDING` |
| `POST /api/v1/treasury-transfers/{treasury_transfer_id}/approve` | `cash_transfer.approve`; not the requester, unless the tenant switched `require_maker_checker_for_cash_transfers` off | `200` |
| `POST /api/v1/treasury-transfers/{treasury_transfer_id}/reject` `{reason}` | `cash_transfer.approve`; never the requester | `200` |
| `POST /api/v1/treasury-transfers/{treasury_transfer_id}/withdraw` | `cash_transfer.request`; the requester | `200` |
| `POST /api/v1/treasury-transfers/{treasury_transfer_id}/send` `{external_reference}` | `cash_transfer.request`; who holds the vault it leaves | `200`, `SENT`, with `sent_journal_entry_id` |
| `POST /api/v1/treasury-transfers/{treasury_transfer_id}/receive` `{counted_amount}` or `{statement_line_id}` | `cash_transfer.request`; who holds the vault it goes to | `200`, `RECEIVED`, with `received_journal_entry_id` |
| `POST /api/v1/treasury-transfers/{treasury_transfer_id}/cancel` `{reason}` | `cash_transfer.approve`; once sent, not who sent it | `200`; an `APPROVED` or `SENT` transfer |
| `GET /api/v1/tenant/settlement-accounts/{settlement_account_id}/float` | `settlement_account.view` | `200` the balance and `BELOW`, `WITHIN` or `ABOVE` its limits |

A request is `{from_till_id | from_settlement_account_id, to_till_id | to_settlement_account_id,
amount, expected_on, reason}`: each end names one place, and at least one of the two is an account.
`expected_on` is the business date or later; `status=SENT&expected_before=<today>` lists what is
overdue. The mapping sets of both ends must map `TRANSIT` to the same account.

Into a vault, `counted_amount` must be the amount sent. Into an account, `statement_line_id` names a
line of that account's statement that brings the same amount in and explains nothing else yet. A
transfer that was sent is cancelled by reversing its journal, and cash goes back into the vault it
left, whose session must be open.

| Status | Code | When |
| --- | --- | --- |
| `403` | `payments.till_session_not_teller` | The caller does not hold the vault |
| `403` | `payments.cash_transfer_self_decision`, `payments.cash_transfer_not_requester` | The requester decides; another person withdraws. Audited `DENIED` |
| `403` | `payments.authority_limit_exceeded` | The amount is above the approver's limit; audited `DENIED` |
| `409` | `payments.cash_transfer_not_pending`, `payments.cash_transfer_not_approved`, `payments.cash_transfer_not_sent` | The act does not fit the status |
| `409` | `payments.cash_transfer_miscounted`, `payments.cash_transfer_not_on_statement` | The arrival is not shown |
| `409` | `payments.transit_not_mapped`, `payments.mapping_set_missing` | The mapping sets do not say where money on its way is kept |
| `409` | `payments.till_session_not_open`, `payments.till_cash_insufficient`, `payments.business_day_not_open` | The vault or the day cannot take part now |
| `409` | `payments.settlement_account_in_use` | An account is closed while a transfer to or from it is open |
| `422` | `payments.cash_transfer_invalid` | An end, the amount or the day is not admissible |

### Suspense (#577)

**Money that came and whose owner nobody knows** (ADR 0067 M8). A receipt recorded with no
`member_id` is `IN_SUSPENSE` and opens an item. Nothing leaves suspense until a second person
agrees whose the money is, or that the bank or provider sent it back.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/suspense-items?status&branch_id&escalated&overdue_on&page&size` | `receipt.view` | `200` page, oldest first, of the branches the caller may see |
| `GET /api/v1/suspense-items/{suspense_item_id}` | `receipt.view` | `200` the item and what was said of it |
| `POST /api/v1/suspense-items/{suspense_item_id}/resolutions` | `suspense.resolve` | `201`, `PENDING` |
| `GET /api/v1/suspense-resolutions?status&page&size` | `receipt.view` | `200` page, latest first |
| `POST /api/v1/suspense-resolutions/{suspense_resolution_id}/approve` | `suspense.approve`; not the requester, unless the tenant switched `require_maker_checker_for_suspense_resolutions` off | `200` |
| `POST /api/v1/suspense-resolutions/{suspense_resolution_id}/reject` `{reason}` | `suspense.approve`; never the requester | `200` |
| `POST /api/v1/suspense-resolutions/{suspense_resolution_id}/withdraw` | `suspense.resolve`; the requester | `200` |

A request is `{kind, member_id, employer_id, parts, refund_reference, reason}`. `EMPLOYER` (#581)
names the employer whose payment for deductions it is. `IDENTIFY` names the member, and `parts` when
a person states what the money pays; without them it follows the by-laws' order. `parts` has at most
50, and what it leaves out, or all of it when it is empty, is held for them. `REFUND` names the
reference under which the money went back, and nothing else; the account the money came to may have
closed since. The answer of a change leaves both reasons out (`null`); the reads show them.

`overdue_on` is a business date (`dd-MM-yyyy`) and keeps the open items whose `resolve_by` is before
it. `escalated=true` lists what the daily run brought to management. Both days are absent while the
regulatory pack gives none.

| Status | Code | When |
| --- | --- | --- |
| `403` | `payments.suspense_resolution_self_decision`, `payments.suspense_resolution_not_requester` | The requester decides; another person withdraws. Audited `DENIED` |
| `409` | `payments.suspense_wrong_status` | The item was settled |
| `409` | `payments.suspense_resolution_already_requested`, `payments.suspense_resolution_not_pending` | A request waits already, or was decided |
| `409` | `payments.receipt_reversal_already_requested` | Undoing the receipt waits |
| `422` | `payments.suspense_resolution_invalid`, `payments.reason_required` | The kind lacks what it needs or has more, or no reason is given |

### Teller receipts and payouts (#578)

**Cash a teller takes from a member or pays to one** (ADR 0067 M10, M11), always at the caller's own
session, open on the current business date.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/till-sessions/{till_session_id}/receipts` | `receipt.record` and `till_session.operate` | `201` the receipt and what it paid |
| `POST /api/v1/till-sessions/{till_session_id}/payouts` | `till_session.operate`, and `payout.view` at the payout's branch | `200` the payout, `CONFIRMED` |
| `POST /api/v1/till-sessions/{till_session_id}/teller-approvals` | `till_session.operate` | `201`, `PENDING` |
| `GET /api/v1/teller-approvals?status&page&size` | `till.view` | `200` page, latest first, of the branches the caller may see |
| `GET /api/v1/teller-approvals/{teller_approval_id}` | `till.view` | `200` |
| `POST /api/v1/teller-approvals/{teller_approval_id}/approve` | `teller_transaction.approve`; not the requester, unless the tenant switched `require_maker_checker_for_teller_limits` off | `200` |
| `POST /api/v1/teller-approvals/{teller_approval_id}/reject` `{reason}` | `teller_transaction.approve`; never the requester | `200` |
| `POST /api/v1/teller-approvals/{teller_approval_id}/withdraw` | `till_session.operate`; the requester | `200` |

A receipt works as any other (#573): a repeat of its reference with the same facts answers with the
first receipt. A till above its limit accepts the cash that took it there, and then takes no more
until some went to the vault. A receipt in cash is undone only while its session is open.

A payout in cash is approved first (#572), unless its `teller_decides` is true (a savings
withdrawal, #595), and paid once. It cannot be undone. A part or a payout of
another branch also needs `journal.post_inter_branch`.

An amount above the caller's own `TELLER_RECEIPT` or `TELLER_PAYOUT` limit (and, for a payout with
`teller_decides`, any amount while the caller has no such limit) needs an approval, named
as `teller_approval_id` in the body. A request is `{operation, member_id, amount}` for a `RECEIPT`
and `{operation, payout_id}` for a `PAYOUT`. The approver's own limit covers the amount. An approval
is good once, at the same session, for exactly that member, payout and amount, and is `EXPIRED` when
the session closes. With no limit set, nothing is above it.
The answer of a change leaves the reason out (`null`); the reads show it.

| Status | Code | When |
| --- | --- | --- |
| `403` | `payments.till_session_not_teller` | The caller does not hold the till |
| `403` | `payments.authority_limit_exceeded` | The amount is above the caller's limit and no approval is named, or above the approver's. Audited `DENIED` |
| `403` | `payments.teller_approval_self_decision`, `payments.teller_approval_not_requester` | The requester decides; another person withdraws. Audited `DENIED` |
| `409` | `payments.till_session_not_open`, `payments.till_not_for_members` | The session does not serve members now |
| `409` | `payments.till_limit_exceeded`, `payments.till_cash_insufficient` | The till holds too much to take more, or too little to pay |
| `409` | `payments.payout_wrong_status` | The payout is not an `APPROVED` one in cash |
| `409` | `payments.teller_approval_not_usable`, `payments.teller_approval_not_pending` | The approval is not for this act, or was used, decided or ended |
| `409` | `payments.teller_approval_not_needed`, `payments.teller_approval_already_requested` | The amount is within the limit; the payout was asked for already |
| `409` | `payments.receipt_cash_session_over`, `payments.receipt_reference_conflict` | Undoing cash after its session; a reference used with other facts |
| `422` | `payments.teller_approval_invalid`, `payments.teller_approval_unknown` | The request lacks what its operation needs or has more; no approval has the id |

### What waits for a decision in payments

**One list of every request in payments that the caller may decide**, instead of one list for each
kind. The decision itself stays on the record's own route.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/payment-approvals?type&branch_id&own&page&size` | any one of the approve permissions below | `200` page: what holds up a teller first, then the oldest request first |
| `GET /api/v1/payment-approvals/pending-count?own` | the same | `200` `total` and `by_type` |

| Type | Permission | `parent_record_id` |
| --- | --- | --- |
| `TELLER_APPROVAL` | `teller_transaction.approve` | |
| `TILL_VARIANCE` (`record_id` is the session) | `till_session.supervise` | the till |
| `CASH_TRANSFER`, `TREASURY_TRANSFER` | `cash_transfer.approve` | |
| `RECEIPT_REVERSAL` | `receipt.approve_reversal` | the receipt |
| `SUSPENSE_RESOLUTION` | `suspense.approve` | the suspense item |
| `PAYOUT` (by cheque, or in cash without `teller_decides`) | `payout.approve` | |
| `PAYOUT_BATCH` | `payout.approve`, tenant-wide | |
| `CHECKOFF_REMITTANCE` | `checkoff.approve`, tenant-wide | the cycle |
| `MEMBER_PAYOUT_ACCOUNT` | `member_payout_account.approve` | |
| `SETTLEMENT_ACCOUNT` | `settlement_account.approve`, tenant-wide | |

A branch-scoped caller sees the requests of their branches; a transfer is of the branch it leaves,
and a member's payout account of the member's home branch.
`branch_id` leaves out what has no branch: a batch and a remittance.
The caller's own requests are left out, and `own=true` lists only those, for a tenant that switched
a second person off. A reversal of a receipt the caller recorded is never listed. An amount limit,
or a part the caller had in the money, may still refuse the decision. `label` is a name or number of
the institution's own and never names a member: `member_id` and `employer_id` do. A caller who may
decide none of the types gets `403`, and so does a `type` the caller may not decide.

### Statement matching and exceptions (#579)

**What the statements and the books do not agree on** (ADR 0067 M8, M9, M13). Every route is checked
tenant-wide.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/tenant/statement-imports/{statement_import_id}/match` | `statement.import` | `200` the import; its matching is queued again |
| `GET /api/v1/reconciliation-exceptions?status&reason&settlement_account_id&escalated&overdue_on&page&size` | `statement.view` | `200` page, oldest first |
| `GET /api/v1/reconciliation-exceptions/{exception_id}` | `statement.view` | `200` the exception and its statement line |
| `POST /api/v1/reconciliation-exceptions/{exception_id}/resolve` | `reconciliation_exception.resolve`; somebody who had no part in it, unless the tenant switched `require_maker_checker_for_payment_exceptions` off | `200` |

A statement is matched on its own once it was read, and again every night. A line that names a
recorded receipt, payout, transfer or refund proves it. Money in that nobody recorded becomes a
receipt: the member's, when the payer gave exactly one member's number, and otherwise it waits in
suspense. An import is `MATCHED` when no line waits. While the business day is closed the lines
wait. A deposit equal to a transfer under way waits until that transfer is received. Money that may
be a payout sent back is an exception; when the payer gave a member's number, only a failed payout to
that member counts. Money refunded before its statement came is known, not booked again.

| Reason | What it is about | How a person settles it |
| --- | --- | --- |
| `UNEXPLAINED_IN` | Money in that may be a payout sent back | `MATCHED`, `JOURNAL_POSTED`, `PROVIDER_CORRECTED`, `ACCEPTED` |
| `UNEXPLAINED_OUT` | Money out that nothing explains, such as a charge | The same |
| `AMOUNT_DIFFERS` | A line names a receipt or payout of another amount | The same, and `REVERSED` for a receipt that was undone: the line then brings the money anew |
| `NOT_ON_STATEMENT` | A record that the statement of its day does not show | `REVERSED`, `ACCEPTED` |
| `TRANSFER_OVERDUE` | A transfer that did not arrive | Settles itself when it is received or cancelled |
| `BALANCE_DIFFERS` | The books and the newest statement | `ACCEPTED`, or itself when they agree |

The body is `{resolution, record: {kind, record_id}, journal_id, note}`: `record` with `MATCHED` only
(whoever had a part in that record had a part in the exception),
`journal_id` with `JOURNAL_POSTED` only. The journal is an ordinary one, still standing, that moves
exactly the missing amount on the account. Settling moves no money. The note is needed, and the
answer leaves it out; the reads show it. What came after all settles its exception in nobody's name.

| Status | Code | When |
| --- | --- | --- |
| `403` | `payments.reconciliation_not_independent` | The caller recorded, approved or imported what it is about, or posted to the account since it was last reconciled. Audited `DENIED` |
| `409` | `payments.statement_not_waiting` | No line of the import waits |
| `409` | `payments.reconciliation_already_resolved` | It is settled |
| `409` | `payments.reconciliation_record_mismatch`, `payments.reconciliation_journal_mismatch` | Another amount, or shown or used already |
| `409` | `payments.reconciliation_not_reversed` | What it is about was not undone |
| `422` | `payments.reconciliation_resolution_invalid` | The resolution does not settle such an exception, or a record or journal is missing or not needed |
| `422` | `payments.reconciliation_record_unknown`, `payments.reconciliation_journal_unknown` | The account has no such record or journal |

### Cheques (#580)

**Cheques members pay with, and those the society draws** (ADR 0067 M12).

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/cheques?direction&status&settlement_account_id&member_id&branch_id&page&size` | `receipt.view` for `direction=IN`, `payout.view` for `OUT`; target-aware | `200` page, latest first |
| `GET /api/v1/cheques/{cheque_id}` | The same, at the cheque's branch | `200` the cheque and who drew it |
| `POST /api/v1/cheques` | `receipt.record` at the branch | `201` |
| `POST /api/v1/cheques/{cheque_id}/clear` | `receipt.record` at the branch | `200` |
| `POST /api/v1/cheques/{cheque_id}/bounce` | `receipt.approve_reversal` at the branch; never who recorded it | `200` |
| `POST /api/v1/payouts/{payout_id}/cheque` | `payout.prepare` at the branch | `201` |
| `POST /api/v1/cheques/{cheque_id}/present` | `payout.prepare` at the branch | `200` |
| `POST /api/v1/cheques/{cheque_id}/cancel` | `payout.approve` at the branch; never who drew it | `200` |

A member's cheque makes a receipt at once, `UNCLEARED`: its money waits in the cheque-clearing
account and pays nothing. When it clears, the money moves to the bank account and pays what the
member owes. When it bounces, exactly what was posted is reversed, and the member owes the by-laws'
`cheque_bounce_fee` as a `FEE`, unless the reason is `RECORDED_IN_ERROR`. The same cheque may then
be recorded again. A cheque of the society is confirmed once the bank paid it; cancelling one before
that fails its payout, and the member is owed the money again. An imported statement that shows the
number and the amount clears or presents a cheque without anybody asking. When two members' cheques
have both, the line is an `UNEXPLAINED_IN` exception until a person says which it is. Leading zeros
make no difference to a number, also when it is asked whether the society used it before.

A cheque that the bank takes back after it cleared is undone as a receipt (#573). An unpaid bounce
fee does not hold a member's exit.

| Status | Code | When |
| --- | --- | --- |
| `409` | `payments.cheque_state_invalid` | It cleared, bounced, was presented or was cancelled already |
| `409` | `payments.clearing_not_designated` | The account where cheques wait clears elsewhere than receipts do |
| `409` | `payments.cheque_number_already_used` | The society drew a cheque of that number on the account |
| `409` | `payments.payout_wrong_status` | The payout does not wait to be paid by cheque |
| `409` | `payments.receipt_reference_conflict` | The same cheque was recorded with other facts |
| `422` | `payments.cheque_account_invalid` | The account is not of the kind, currency or branch needed |
| `422` | `payments.cheque_number_invalid`, `payments.cheque_date_invalid`, `payments.cheque_drawer_invalid` | What the paper says is not usable |

### Check-off (#575)

**What an employer is asked to deduct from its staff in one month** (ADR 0067 M15). Every route is
checked tenant-wide: an employer's staff may belong to any branch.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/checkoff-cycles?employer_id&status&page&size` | `checkoff.view` | `200` page, latest month first |
| `GET /api/v1/checkoff-cycles/{checkoff_cycle_id}` | `checkoff.view` | `200` the cycle with its schedule |
| `GET /api/v1/checkoff-cycles/{checkoff_cycle_id}/lines?excluded&page&size` | `checkoff.view` | `200` page, by member |
| `GET /api/v1/checkoff-cycles/{checkoff_cycle_id}/file` | `checkoff.prepare` | `200` the file for the employer; audited |
| `POST /api/v1/checkoff-cycles` `{employer_id, period}` | `checkoff.prepare` | `201` `OPEN` |
| `POST /api/v1/checkoff-cycles/{checkoff_cycle_id}/schedule` `{schedule_profile_id}` | `checkoff.prepare` | `200` `BUILDING` |
| `POST /api/v1/checkoff-cycles/{checkoff_cycle_id}/close` | `checkoff.prepare` | `200` `CLOSED` (#581) |

`period` is the first day of the business date's month or of the next one. A schedule states what is
owed and who works there on `schedule_as_of`: the business date it was asked for on, or the first
day of a month to come. It is built after the answer, so read the cycle until it is no longer
`BUILDING`: it is then `SCHEDULED`, or `OPEN` again with a `failure_code` (`NOTHING_EXPECTED`,
`NOT_ENCODABLE`, `TOO_MANY_MEMBERS`), and its lines are then only those left out. Asking again
replaces the schedule and destroys its file.

The file has one line for each person, by payroll number, whatever they pay for. The lines have one
for each member and obligation (`expected_amount`, and the part of it that is overdue), or one with
an `excluded_reason`: `LEFT_EMPLOYER` or `NOT_ACTIVE` since the month before, or `NO_PAYROLL_NUMBER`
for a member who owes something.

| Status | Code | When |
| --- | --- | --- |
| `404` | `not_found` | No employer or cycle has the id in the tenant, or the cycle has no file |
| `409` | `payments.business_day_not_open` | The business day is not open |
| `409` | `payments.checkoff_employer_inactive`, `payments.checkoff_cycle_exists` | The employer is not in use, or has a cycle for the month |
| `409` | `payments.checkoff_wrong_status`, `payments.checkoff_period_over` | A schedule is being built or was answered, or the month is over |
| `422` | `payments.checkoff_period_invalid`, `payments.file_profile_not_usable` | The month cannot be opened, or the layout is not an active one of the kind `CHECKOFF_SCHEDULE` |
| `503` | `document_store.unavailable` | The document store cannot be used; try again |

### Employers' payments for deductions (#581)

**What an employer says it deducted, and the payment that brings it** (ADR 0067 M15). Every route is
checked tenant-wide.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/checkoff-remittances?checkoff_cycle_id&page&size` | `checkoff.view` | `200` page, newest first |
| `GET /api/v1/checkoff-remittances/{checkoff_remittance_id}` | `checkoff.view` | `200` |
| `GET /api/v1/checkoff-remittances/{checkoff_remittance_id}/lines?variance&member_id&unpaid&page&size` | `checkoff.view` | `200` page |
| `GET /api/v1/checkoff-remittances/{checkoff_remittance_id}/summary` | `checkoff.view` | `200`; people and money for each `variance`, and `to_credit_count` and `credited_count` |
| `POST /api/v1/checkoff-remittances?checkoff_cycle_id&file_profile_id` | `checkoff.prepare` | `201` `UPLOADED` |
| `POST .../{checkoff_remittance_id}/submit` `{receipt_id, unpaid, unpaid_variances}` | `checkoff.prepare` | `200` `APPROVED`, or `PENDING` when somebody stays unpaid |
| `POST .../{checkoff_remittance_id}/approve` | `checkoff.approve`; not who submitted it, unless the tenant switched `require_maker_checker_for_checkoff_shortfalls` off | `200` `APPROVED` |
| `POST .../{checkoff_remittance_id}/reject` `{reason}` | `checkoff.approve`; not who submitted it | `200` `REJECTED` |
| `POST .../{checkoff_remittance_id}/withdraw` | `checkoff.prepare`; who submitted it, or anyone while no payment is named | `200` `WITHDRAWN` |
| `POST .../{checkoff_remittance_id}/credit` | `checkoff.prepare` | `200`; goes on with a crediting that stopped |

The body of the upload is the file itself (`application/octet-stream`, at most 10 MiB and 150,000
lines), laid out as an active
`CHECKOFF_REMITTANCE` profile says: a payroll number and an amount on each line. It is read after
the answer: it is then `READ`, or `REFUSED` with its `findings`, as a statement is. Each line has a
`variance`: `NONE`, `SHORT`, `EXCESS`, `STOPPED` (on the schedule and not in the file),
`LEFT_EMPLOYMENT` or `UNKNOWN` (a `payroll_number` nobody has).

The employer's payment is a receipt with an `employer_id`, recorded or found on a statement, or
money in suspense that a resolution of the kind `EMPLOYER` says is the employer's. `submit` joins it
to the file. `unpaid` is a list of `{line_id, amount}` or `{payroll_number, amount}`, without
`amount` for the whole line. A payroll number is of whoever the file was read for, also when it was
given to somebody else since. `unpaid_variances` leaves everybody of those differences unpaid in
full, except whom `unpaid` names. What the file says less what stays unpaid is exactly the payment.
A refusal of one entry names it in `violations`, such as `unpaid[3]`. Members are credited after the answer,
each with a receipt whose `parent_receipt_id` is the payment, and the remittance is then `CREDITED`
and the cycle `RECONCILED`. What stayed unpaid is still owed and is asked for again as overdue.
A request body holds at most 1 MiB, about 14,000 entries of `unpaid`: when more people than that were
not paid, the employer sends a corrected file. Crediting a large file takes long (about 47 minutes for
98,000 people) and goes on where it stopped; the business day cannot end before it is done.

| Status | Code | When |
| --- | --- | --- |
| `403` | `payments.checkoff_remittance_self_decision`, `payments.checkoff_remittance_not_proposer` | The caller submitted it, or did not |
| `404` | `not_found` | No cycle or remittance has the id in the tenant |
| `409` | `payments.checkoff_wrong_status`, `payments.checkoff_remittance_wrong_status` | The act does not fit the status; a closed cycle takes no file |
| `409` | `payments.checkoff_remittance_waiting`, `payments.checkoff_remittance_duplicate` | Another file of the cycle is at work, or it has this very file |
| `409` | `payments.checkoff_receipt_used`, `payments.receipt_reversal_already_requested` | The payment explains another file, or may be undone |
| `409` | `payments.checkoff_period_not_over` | The month cannot close yet |
| `422` | `payments.checkoff_receipt_invalid` | Not a payment of the cycle's employer |
| `422` | `payments.checkoff_unpaid_invalid`, `payments.checkoff_total_mismatch` | A stated line is not one of the file or is too much, or the sums differ |
| `422` | `payments.file_profile_not_usable` | Not an active layout of the kind `CHECKOFF_REMITTANCE` |
| `503` | `document_store.unavailable` | The document store cannot be used; try again |

### Loan products (#605)

**What the society lends on which terms** (ADR 0069 N1). A product is a code and a name; everything
about its loans is in its versions, which one person proposes whole and another approves (unless the
tenant switched `require_maker_checker_for_loan_products` off) and which never change afterwards. A
later version takes over on its start date; loans keep the version they were made under. Every route
is checked tenant-wide, and every mutation is an idempotent tenant mutation in the default
transaction.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/loan-products?page&size`, `GET .../{loan_product_id}` | `loan_product.view` | `200` with the version in force and the one waiting |
| `POST /api/v1/tenant/loan-products` `{code, name}` | `loan_product.propose` | `201 {id}` |
| `GET /api/v1/tenant/loan-products/{loan_product_id}/versions?page&size` | `loan_product.view` | `200` page, newest first |
| `POST /api/v1/tenant/loan-products/{loan_product_id}/versions` | `loan_product.propose` | `201 {id, status, row_version}` |
| `GET /api/v1/tenant/loan-product-versions/{loan_product_version_id}` | `loan_product.view` | `200` |
| `POST .../{loan_product_version_id}/approve` | `loan_product.approve`; not the proposer while the switch is on | `200` |
| `POST .../{loan_product_version_id}/reject` `{reason}` | `loan_product.approve`; never the proposer | `200` |
| `POST .../{loan_product_version_id}/withdraw` | `loan_product.propose`; the proposer only | `200` |

The terms are proposed and read in one shape:

- `effective_from`, `amount_min`, `amount_max`, `mapping_set_id` and `approval_policy_id` (any
  version of the policy meant).
- `interest`: `method` (`FLAT`, `REDUCING_ANNUITY`, `REDUCING_EQUAL_PRINCIPAL`, `BULLET`),
  `annual_rate` in percent, `late_interest` (`ACTUAL_BALANCE` or `AS_SCHEDULED`; the latter for
  `FLAT`) and `day_count`.
- `repayment`: `frequency` (`WEEKLY`, `FORTNIGHTLY`, `MONTHLY`, `QUARTERLY`), `instalments_min` and
  `instalments_max`, `principal_grace` and `interest_grace` in instalments, `due_day` (monthly and
  quarterly only), `first_instalment_days`, `rounding_step`, `allocation_order` (`PENALTY`, `FEE`,
  `INTEREST`, `PRINCIPAL`, each once) and `prepayment_mode`.
- `appraisal`: `rules` of `{type, limit}` (`DEPOSIT_MULTIPLE`, `NET_PAY`, `TENURE`, `SHARES`,
  `EXISTING_LOANS`), `route` (`APPRAISAL` always; `EMPLOYER_CONFIRMATION` and
  `SECURITY_CONFIRMATION`, the latter exactly for guarantors or property) and `new_member_months`.
- `security`, a list of `{kind, cover_percent}`; `charges`, a list of `{code, name, basis, value,
  minimum, maximum, timing, role}`; and `penalty`, `{basis, value, base, grace_days, monthly,
  maximum}`. Each may be left out.
- `offer`, `{acceptance_methods, days}`: `SIGNED_AGREEMENT` is the only method so far.
- `top_up_allowed`, `tranches_allowed` and `authority_approval_reference`.

A rule of the by-laws holds for every loan, whether a product repeats it or not; a product may only
be stricter. The terms are checked when proposed and again when approved.

| Status | Code | When |
| --- | --- | --- |
| `403` | `lending.self_decision`, `lending.not_proposer` | As for the set-up below |
| `404` | `resource_not_found` | The tenant has no such product or version |
| `409` | `lending.product_code_taken` | Another product has the code |
| `409` | `lending.pending_exists`, `lending.not_pending` | One version waits at a time, and is decided once |
| `409` | `lending.receipts_required` | The tenant has not switched to receipts (`payments_through_receipts`) |
| `409` | `regulatory.parameter_missing` | The pack does not state a loan key ([publishing them](../operations/publish-loan-keys.md)) |
| `422` | `lending.product_terms_invalid` | The terms do not fit together; `field` names the first that is wrong |
| `422` | `lending.term_too_long`, `lending.prepayment_charge_not_allowed`, `lending.security_insufficient`, `lending.authority_approval_required` | The law of the market does not allow the terms |
| `422` | `lending.looser_than_bylaw` | A rule asks less than the by-laws do |
| `422` | `lending.policy_not_in_force` | No approved version of the policy applies when the terms start |
| `422` | `lending.control_account_wrong` | The mapping set's principal or interest account is not its control account |
| `422` | `lending.effective_from_past`, `lending.effective_from_too_far`, `lending.starts_before_predecessor` | The start is out of range |

A mapping set that does not cover what the terms will post is refused with accounting's own codes.

**The calculator (#607)** works out a loan under one version, of any status, and stores nothing:
`GET /api/v1/tenant/loan-product-versions/{loan_product_version_id}/quote?amount&instalments&starts_on`
(`loan_product.view`; `starts_on` is `dd-MM-yyyy`, the business date if left out and at most a year
after it). It answers:

- `amount`, `deducted_charges`, `capitalised_charges`, `net_payout` (what the member gets),
  `principal` (what they owe from the first day), `total_interest`, `total_instalment_charges` and
  `total_payable`.
- `effective_annual_rate`: what the loan costs a year in percent, with its interest and its charges.
- `charges`, each with what it comes to each time, without the one for clearing a loan early.
- `schedule`: for each instalment `instalment_number`, `due_on`, `principal_due`, `interest_due`,
  `charges_due`, `total_due` and `principal_after`, when every one is paid on its day.

It doesn't say whether a member may have the loan. A loan the product does not have, and an amount
too small for its charges or for so many instalments, is `422` `lending.quote_invalid` with the
`field`.

### Loan applications (#608)

**A member asks for a loan, and an officer writes it down** (ADR 0069 N4). Whoever wrote a draft
down is the only one who changes it and its files; anyone who may write one down at that branch
submits it or takes it back. Submitting it fixes who looks at it: a stage for each part of the product's route and of the approval policy, for
that amount and that applicant. Reads and writes hold tenant-wide or at the application's branch,
which is the member's home branch. A mutation answers `{id, status, row_version}` only.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/loan-applications?status&member_id&branch_id&open_stage&overdue&waiting_for_me&page&size` | `loan.view` | `200` page, newest first; `overdue` keeps those past the day the law wants a decision; `waiting_for_me` those whose open stage the caller may decide at, the most urgent first. It leaves out what the caller captured, submitted or already decided in this round, and the loans of themselves, of those they are related to in the insider register and of the groups and companies they sign for |
| `GET /api/v1/loan-applications/{loan_application_id}` | `loan.view` | `200` with its product and the stages of every round |
| `GET .../{loan_application_id}/finances` | `loan_finances.view`, or the writer of a draft | `200`; each reading is audited |
| `POST /api/v1/loan-applications` `{member_id, loan_product_id, answers, kind, changes_loan_id}` | `loan_application.capture` | `201` a draft |
| `PUT .../{loan_application_id}` `{row_version, answers}` | as above; the writer only | `200` |
| `POST .../{loan_application_id}/submit` `{row_version}` | `loan_application.capture` | `200` |
| `POST .../{loan_application_id}/withdraw` `{row_version, reason}` | `loan_application.capture`; while it is a draft or in review | `200` |
| `GET .../{loan_application_id}/documents` | `loan.view` | `200` the files, and whether you may open them |
| `POST .../documents/{document_type}?row_version` (the file as the body) | `loan_application.capture`; the writer only while it is a draft | `201` with the application's new `row_version` |
| `POST .../documents/{loan_document_id}/remove` `{row_version}` | the writer of a draft | `200` |
| `GET .../documents/{loan_document_id}/content` | `loan_finances.view`, or the writer of a draft | `200` the file; each opening is audited |

`answers` is `{amount, instalments, purpose, economic_sector, insider_declared, credit_consent,
finances}`, and `finances` is `{marital_status, dependants, monthly_income, monthly_deductions,
monthly_expenses, assets_value, other_loans}`, stored encrypted. Finances left out of a change stay
as they were; an empty `other_loans` says that there are none. Files are JPEG, PNG or PDF of at most
5 MiB, at most 20 for an application; an `AGREEMENT` comes with the acceptance of the offer.

| Status | Code | When |
| --- | --- | --- |
| `403` | `lending.application_not_captor` | Somebody else wrote the draft down |
| `409` | `lending.application_stale`, `lending.application_wrong_state` | It changed since it was read, or its state does not allow the act |
| `409` | `lending.member_not_eligible` | The member's standing does not allow a loan |
| `409` | `lending.document_limit_reached` | The application holds 20 files |
| `409` | `regulatory.parameter_missing` | The pack does not state the application keys ([publishing them](../operations/publish-loan-keys.md)) |
| `422` | `lending.application_incomplete` | Submission asks for more; each `field` that is missing is named |
| `422` | `lending.application_invalid` | An answer is out of range or beyond the product's terms |
| `409` | `lending.product_not_in_force`, `lending.policy_not_in_force` | The product has no terms in force, or its approval policy no version |
| `422` | `lending.product_not_found`, `lending.member_not_found` | The society has no such product, or no such admitted member |
| `422` | `lending.document_type_not_allowed` | This kind of file is not added here |
| `503` | `document_store.unavailable` | The document store cannot be used; try again |

### Loan decisions, offers and payouts (#608, #610, #613, #615)

**The stage that is open decides who may decide** (ADR 0069 N2 to N5, N11, N13). Nobody decides
twice in a round, or on an application they captured, submitted or have an interest in, and whoever
approved a loan last never pays it out. No setting changes that. Every route holds tenant-wide or at
the application's branch.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/loan-applications/{loan_application_id}/decisions` `{row_version, outcome, amount, no_interest_declared, overridden_rules, reason, refusal_code}` | `loan.view` and the stage's: `loan.appraise`, `loan.recommend`, `loan.approve`, `loan.committee_approve` or `loan.board_approve` | `200 {id, status, row_version}` |
| `GET .../{loan_application_id}/appraisal?amount` | `loan.view` and `loan_finances.view` | `200`; `provisional` when it is worked out now and not on record; each reading is audited |
| `GET .../{loan_application_id}/security` | `loan.view` | `200` each kind of security that is asked for, and whether it is there |
| `GET .../{loan_application_id}/offer` | `loan.view` | `200` the offer as it was made |
| `POST .../{loan_application_id}/acceptance?row_version&signed_by` (the signed agreement as the body) | `loan_application.capture` | `200`; the member's deposits are pledged |
| `GET .../{loan_application_id}/payout-outlook?amount` | `loan.view` | `200` what paying the loan, or `amount` of it, would give today: the charges, an earlier loan cleared, the net amount and the schedule, and in `payer_bar` why the caller may not pay it out. It stores nothing; `409 lending.application_wrong_state` before acceptance |
| `POST .../{loan_application_id}/payouts` `{row_version, channel, amount}` | `loan.disburse`, with the branch selected | `201` with the loan and what the member got |
| `POST .../{loan_application_id}/new-schedule` `{row_version}` | `loan.disburse`, with the branch selected | `200` a `RESCHEDULE` or `RESTRUCTURE` is carried out |

An application has a `kind`: `NEW`, `TOP_UP`, `REFINANCE`, `RESCHEDULE` or `RESTRUCTURE`; every kind
but `NEW` names the running loan in `changes_loan_id`. A top-up or refinancing is a new loan with a
new number, and its payout clears the old one in the same transaction. `channel` is `SAVINGS`,
`BANK`, `MOBILE_MONEY` or `CHEQUE`; `amount` is for a product that pays out in parts.

| Status | Code | When |
| --- | --- | --- |
| `403` | `lending.decider_took_part`, `lending.decider_is_interested` | The person had a part in the application, or an interest in it |
| `403` | `lending.authority_limit_exceeded` | The loan is above the person's `LOAN_APPROVE` limit, or they have none |
| `403` | `lending.payer_approved_loan`, `lending.payer_is_interested` | The person may not pay this loan out |
| `409` | `lending.appraisal_failed` | A rule fails that nobody may approve against here |
| `409` | `lending.core_capital_missing` | No approved core capital figure applies |
| `409` | `lending.security_not_met`, `lending.security_provider_missing` | The security is not there, or nothing can confirm it yet |
| `409` | `lending.offer_expired`, `lending.acceptance_method_not_allowed` | The offer can't be accepted, or not this way |
| `409` | `lending.loan_instalment_overdue`, `lending.loan_fully_paid_out` | A further part can't be paid out |
| `409` | `lending.savings_unavailable` | The member has no savings account that takes the money |
| `409` | `lending.top_up_not_allowed`, `lending.loan_change_pending`, `lending.changed_loan_not_running` | The running loan can't be changed, or another application is about it |
| `409` | `lending.amount_below_what_is_owed`, `lending.refinance_amount_too_low` | The amount does not cover the loan it replaces |
| `409` | `lending.application_wrong_kind` | A new schedule is not paid out, and money is not a new schedule |
| `422` | `lending.decision_invalid`, `lending.signatories_invalid`, `lending.changed_loan_invalid`, `lending.payout_amount_invalid`, `lending.tranches_not_allowed` | What was stated does not fit |

### Loans (#609 to #618)

**What each member owes** (ADR 0069 N7 to N12). A member repays through a
receipt (obligation `LOAN`), a check-off, or an offset below; no route takes a repayment of its own.
Reads need `loan.view`, tenant-wide or at the loan's branch.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/loans?status&member_id&branch_id&late&loan_number&loan_product_id&loan_application_id&days_late_from&days_late_to&page&size`, `GET .../{loan_id}` | `loan.view` | `200` with its product, what is owed, how late it is and, while it runs, how far its `payments` are |
| `GET /api/v1/loans/arrears-summary?branch_id` | `loan.view` | `200` the late loans added up for 1 to 30, 31 to 90, 91 to 180 and more days |
| `GET .../{loan_id}/repayment-outlook?amount` | `loan.view` | `200` what a repayment of `amount` would do today; it stores nothing. `409 lending.repayment_above_clearance` above what clears the loan |
| `GET .../{loan_id}/clearance` | `loan.view` | `200` what the member pays today to be rid of the loan |
| `GET .../{loan_id}/schedule?schedule_version&page&size` | `loan.view` | `200` the instalments of the running schedule or an earlier one |
| `GET .../{loan_id}/movements?page&size` | `loan.view` | `200` payouts, repayments and charges, newest first, each with its journal |
| `GET .../{loan_id}/disbursements?page&size` | `loan.view` | `200` the payouts |
| `GET .../{loan_id}/changes?page&size` | `loan.view` | `200` each time a decision gave it another schedule |
| `GET .../{loan_id}/deductions?page&size` | `loan.view` | `200` the months in which an employer paid something else than was asked |
| `GET .../{loan_id}/statement?from&to&cursor&size` | `loan.view` | `200` the principal line by line; at most 366 days |
| `POST .../{loan_id}/offsets` `{payer, account_id, amount, notice_given_on, reason, share_offset_kind, approving_officers}` | `loan.offset`, and the account's own offset code | `201`; nothing moves yet |
| `POST .../{loan_id}/offsets/{offset_id}/approve` | the same; not who asked, while the account's switch is on | `200`; the loan is paid that much |
| `POST .../{loan_id}/waivers` `{kind, amount, reason}` | `loan_waiver.request` | `201 {id, status, row_version}` |
| `GET /api/v1/loan-approvals?type&branch_id&own&page&size`, `GET .../pending-count?own` | any one of `loan_waiver.approve`, `loan_product.approve`, `loan_policy.approve`, `loan_insider.approve`, `core_capital.approve` | `200` what waits for a decision other than on a loan, of the kinds the caller may decide, the oldest first; `own` lists the caller's own requests instead |
| `GET /api/v1/loan-waivers?loan_id&status&page&size`, `GET .../{loan_waiver_id}` | `loan.view` | `200` |
| `POST .../{loan_waiver_id}/approve` | `loan_waiver.approve`, within the person's `LOAN_WAIVE` limit; not who asked, while `require_maker_checker_for_loan_waivers` is on | `200` |
| `POST .../{loan_waiver_id}/reject` `{reason}` | `loan_waiver.approve`; never who asked | `200` |
| `POST .../{loan_waiver_id}/withdraw` | `loan_waiver.request`; who asked only | `200` |

A waiver's `kind` is `PENALTY_WAIVER`, `FEE_WAIVER` or `INTEREST_WAIVER`; principal and insurance are
never waived. An offset is read, rejected and withdrawn among the offsets of
[deposits](#refunds-and-offsets-of-deposits-600) or shares.

| Status | Code | When |
| --- | --- | --- |
| `403` | `lending.waiver_authority_limit`, `lending.waiver_decider_is_interested` | The person has no limit that covers the waiver, or is related to the borrower |
| `404` | `resource_not_found`, `lending.loan_schedule_not_found` | No such loan, or no such version of its schedule |
| `409` | `lending.loan_not_active`, `lending.loan_cancelled` | The loan runs no more, or was cancelled and has no statement |
| `409` | `lending.loan_movement_exceeds_balance`, `lending.waiver_exceeds_waivable` | More than is owed, or more than can be waived |
| `409` | `lending.offset_not_waiting`, `lending.offset_of_another_member`, `lending.offset_mapping_invalid` | The offset can't be asked for or approved |
| `409` | `lending.pending_exists` | A waiver of this kind waits for the loan already |

### Guarantees (#625)

**Members who stand for the loan of another** (ADR 0070 N2), one for one with what they have free in
deposits and savings. They answer through their acknowledgement (`member_acknowledgement_id`), by a
signed form or a code. Their money is held when the offer is accepted. Each route is checked at the
loan's branch.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/loan-applications/{loan_application_id}/guarantees` `{guarantor_member_id, amount}` | `guarantee.capture` | `201 {id, status, row_version}`; nothing is held yet |
| `GET /api/v1/guarantees?guarantor_member_id&borrower_member_id&loan_application_id&loan_id&status&page&size` | `guarantee.view` | `200`, the newest first, each with its `consent` |
| `GET .../{guarantee_id}` | `guarantee.view` | `200` with the loan a guarantor has to be told of, what is held of each account and how it changed |
| `POST .../{guarantee_id}/cancel` | `guarantee.capture` | `200`; only before it holds money |
| `POST .../{guarantee_id}/substitutions` `{guarantor_member_id, amount}` | `guarantee.capture` | `201` the proposed guarantee; the old one stands until the approval |
| `POST .../{guarantee_id}/approve` | `guarantee.approve`; not who proposed, while `require_maker_checker_for_guarantee_substitutions` is on | `200`; the new money is held and the old is freed |

| Status | Code | When |
| --- | --- | --- |
| `403` | `creditrisk.self_decision`, `creditrisk.interest_in_loan` | The proposer decides, or somebody with an interest in the loan; audited `DENIED` |
| `409` | `creditrisk.application_not_open`, `creditrisk.guarantee_exists` | The offer was accepted already, or the member stands for the loan already |
| `409` | `creditrisk.guarantor_money_too_low`, `creditrisk.guarantor_not_eligible`, `creditrisk.consent_missing` | The guarantor cannot stand for it now |
| `409` | `creditrisk.guarantee_not_requested`, `creditrisk.guarantee_not_active`, `creditrisk.not_a_substitution` | The guarantee is not in the state the act needs |
| `409` | `creditrisk.business_date_missing` | The tenant has no business date |
| `422` | `creditrisk.amount_invalid`, `creditrisk.member_not_found`, `creditrisk.guarantor_is_borrower`, `creditrisk.replacement_too_small` | What was stated does not fit |

Where the security of an application stands says `GUARANTEED_TOO_LITTLE`, `GUARANTOR_MONEY_TOO_LOW`
or `GUARANTOR_NOT_ELIGIBLE` for the kind `GUARANTORS`.

### Opening loans (#618)

**The loans a society already has**, behind the draft of an opening balance batch
([the runbook](../operations/opening-loans.md)). They have no approval of their own: the batch's
second person approves them.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/loan-openings/{opening_balance_batch_id}/lines?page&size`, `GET .../totals` | `opening_balance.view` | `200` |
| `PUT .../{opening_balance_batch_id}/lines` `{lines}` | `opening_balance.prepare`; the batch's maker | `200` with the totals by branch; at most 500 lines, a `principal` of `0` takes one out |
| `POST .../{opening_balance_batch_id}/import` `{csv, check_only}` | `opening_balance.prepare`; the batch's maker | `200` with every row at fault; loads whole or not at all |

### Lending set-up (#606)

**Who decides on which loans, who is an insider, and the society's core capital** (ADR 0069 N2, N3,
N5). Each is proposed by one person and approved by another, unless the tenant switched its setting
off ([tenant settings](../operations/tenant-settings.md)). Every route is checked tenant-wide, and
every mutation is an idempotent tenant mutation in the default transaction that answers
`{id, status, row_version}` only.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/loan-approval-policies?code&status&page&size` | `loan_policy.view` | `200` page |
| `GET /api/v1/tenant/loan-approval-policies/{id}` | `loan_policy.view` | `200` |
| `GET /api/v1/tenant/loan-approval-policies/{id}/route?amount&flags` | `loan_policy.view` | `200` the stages a loan of that amount would go through, in order, also before the policy is approved |
| `POST /api/v1/tenant/loan-approval-policies` | `loan_policy.propose` | `201` a new version of the policy with this code |
| `GET /api/v1/loan-insiders?member_id&status&page&size`, `GET .../{id}` | `loan_insider.view` | `200` |
| `POST /api/v1/loan-insiders` | `loan_insider.propose` | `201` |
| `POST /api/v1/loan-insiders/{id}/end` `{ends_on}` | `loan_insider.propose` | `200` asks for an approved entry to end |
| `POST /api/v1/loan-insiders/{id}/end/approve` | `loan_insider.approve`; not who asked | `200` |
| `POST /api/v1/loan-insiders/{id}/end/cancel` | `loan_insider.propose` | `200` the request is dropped and the entry stays |
| `GET /api/v1/tenant/core-capital-figures?status&page&size`, `GET .../{id}` | `core_capital.view` | `200` |
| `POST /api/v1/tenant/core-capital-figures` `{as_of, amount, source_note}` | `core_capital.propose` | `201` |

All three also have `POST .../{id}/approve` (`.approve`; not the proposer while the switch is on),
`POST .../{id}/reject` `{reason}` (`.approve`; never the proposer) and `POST .../{id}/withdraw`
(`.propose`; the proposer only).

A policy is `{code, name, effective_from, stages}`. A stage is `{sequence, stage_type, band_from,
band_to, flags, scope, quorum, rejection_rule, may_override_appraisal}`, where `stage_type` is
`RECOMMENDATION`, `APPROVAL`, `COMMITTEE` or `BOARD`, `scope` is `BRANCH` or `TENANT`, and
`rejection_rule` is `ANY_REJECTS` or `MAJORITY`. It applies to a loan above `band_from` and up to
`band_to` (an open end is left out) that has no flags to match, or one of them: `INSIDER`, `TOP_UP`,
`RESTRUCTURE`, `OVER_MULTIPLE` or `NEW_MEMBER`. Stages of one sequence are alternatives by amount.
Every amount needs a deciding stage, and an insider's loan needs the board.

An insider entry is `{member_id, capacity, related_to_member_id, relationship, user_account_id,
effective_from}`; `capacity` is `BOARD`, `COMMITTEE`, `MANAGER`, `EMPLOYEE` or `RELATED`, and the
relation is stated exactly for `RELATED`. `user_account_id` is the member's own staff login, so that
the platform can keep them from deciding on their own loan. `effective_from` may be in the past.

| Status | Code | When |
| --- | --- | --- |
| `403` | `lending.self_decision`, `lending.not_proposer` | The proposer decides, or another person withdraws; audited `DENIED` |
| `404` | `resource_not_found` | The tenant has no such record |
| `409` | `lending.pending_exists`, `lending.not_pending` | One proposal waits at a time, and is decided once |
| `409` | `lending.business_date_missing` | The tenant has no business date |
| `409` | `regulatory.parameter_missing` | The pack does not state `loan_committee_required` |
| `409` | `lending.login_taken`, `lending.insider_exists` | The login is another member's, or the member has this entry |
| `409` | `lending.insider_not_current`, `lending.insider_end_not_asked` | The entry cannot be ended, or nobody asked for its end |
| `422` | `lending.policy_stages_invalid` | The stages are not a policy; `field` names the first that is wrong |
| `422` | `lending.effective_from_past`, `lending.effective_from_too_far`, `lending.starts_before_predecessor` | The policy's start is out of range |
| `422` | `lending.member_not_found`, `lending.login_not_staff` | Not an admitted member, or no membership of the tenant |
| `422` | `lending.insider_relation_invalid`, `lending.insider_end_invalid` | The relation or the end date does not fit the entry |
| `422` | `lending.as_of_in_future`, `lending.field_invalid` | A value the record does not admit |
| `422` | `lending.reason_required`, `lending.reason_too_long` | A rejection's reason is 1 to 500 characters |

### Deposit and savings products (#587)

**The tenant's products of members' money and their versioned terms** (ADR 0068 D3, D4, N1, N2).
BOSA products (member deposits, never withdrawn) and savings products (withdrawable savings and term
deposits) are two sets of routes with their own permissions, and neither finds the other's products
or versions. A product states what never changes: code, name, type and currency (always the tenant's
own). Its terms are versions, proposed whole by one person and approved or rejected by another; an
approval supersedes the approved version the day before the new one starts. Every mutation is an
idempotent tenant mutation in the default transaction.

`{family}` is `bosa` or `savings`; the permissions are `bosa_product.*` or `savings_product.*`.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/{family}-products?page&size` | `.view` | `200` page, by code |
| `GET /api/v1/tenant/{family}-products/{id}` | `.view` | `200` |
| `POST /api/v1/tenant/bosa-products` `{code, name}` | `.propose` | `201` |
| `POST /api/v1/tenant/savings-products` `{code, name, product_type}` | `.propose` | `201` |
| `GET /api/v1/tenant/{family}-products/{id}/versions?page&size` | `.view` | `200` page, highest number first |
| `POST /api/v1/tenant/{family}-products/{id}/versions` | `.propose` | `201` the `PENDING` version |
| `GET /api/v1/tenant/{family}-product-versions/{id}` | `.view` | `200` |
| `GET /api/v1/tenant/savings-products/{id}/interest-runs?page&size` | `.view` | `200` page of the days its interest was worked out for, newest first: `{id, branch_id, accrued_on, status, accounts, posted_amount, not_taken_back_amount, currency_code, journal_entry_id}` (#592) |
| `POST /api/v1/tenant/{family}-product-versions/{id}/approve` | `.approve`; not the proposer, unless the tenant switched `require_maker_checker_for_deposit_products` off | `200` |
| `POST /api/v1/tenant/{family}-product-versions/{id}/reject` `{reason}` | `.approve`; not the proposer | `200` |
| `POST /api/v1/tenant/{family}-product-versions/{id}/withdraw` | `.propose`; the proposer only | `200` |

A code is `^[A-Z][A-Z0-9_]{0,19}$`, unique among both families. A savings product's `product_type`
is `ORDINARY`, `TARGET`, `CHILDREN`, `HOLIDAY`, `FIXED` or `CALL`.

A BOSA version is `{effective_from, day_count, minimum_interest_balance, mapping_set_id}`: its rate
is declared once a year, not here. A savings version adds `interest_payment` (`AT_MATURITY` exactly
for `FIXED` and `CALL`), `rate_tiers` `[{from, rate}]` with `tier_method` (`WHOLE` or `SLICE`; both
left out with `NONE`), `minimum_balance`, `withdrawal_limit_count` (a month), `withdrawals_from` and
`withdrawals_to` (months, `HOLIDAY` only), `charges` `{withdrawal, monthly, below_minimum}`,
`dormancy_months` (required but for `FIXED` and `CALL`), `term_months_min` and `term_months_max`
(`FIXED`), `call_notice_days` (`CALL`) and `early_interest_percent` (`FIXED` and `CALL`: the part of
the interest kept when ended early). Amounts and percents are decimal strings; `effective_from` is
`dd-MM-yyyy`, from the business date to one year after it. The terms are checked again at approval.

| Status | Code | When |
| --- | --- | --- |
| `403` | `deposits.version_self_decision` | The proposer approves while a second person is required, or rejects; audited `DENIED` |
| `403` | `deposits.version_not_proposer` | Another person withdraws; audited `DENIED` |
| `404` | `resource_not_found` | No product or version of this family has this id in the tenant |
| `404` | `accounting.mapping_set_not_found` | The mapping set is not the tenant's |
| `409` | `deposits.product_code_taken` | A product of either family has the code |
| `409` | `deposits.version_pending_exists`, `deposits.version_not_pending` | One proposal waits at a time, and is decided once |
| `409` | `deposits.receipts_required` | The tenant does not take members' money through receipts yet |
| `409` | `deposits.business_date_missing` | The tenant has no business date |
| `409` | `regulatory.parameter_missing` | The pack does not state `deposit_product_types_allowed` |
| `422` | `deposits.product_invalid`, `deposits.terms_invalid` | A value the product or its type does not admit |
| `422` | `deposits.product_type_not_allowed` | The licence does not admit the type on the start date |
| `422` | `deposits.control_account_wrong` | The mapping set does not map the family's role to the family's control account |
| `422` | `accounting.mapping_role_missing` | An event of the terms has no account in the mapping set |
| `422` | `deposits.effective_from_past`, `deposits.effective_from_too_far`, `deposits.starts_before_predecessor` | The start is out of range |
| `422` | `deposits.reason_required`, `deposits.reason_too_long` | A rejection's reason is 1 to 500 characters |

### Deposit and savings accounts (#588)

**The members' accounts, their movements and the acts on them** (ADR 0068 D4, D5, N3, N4, N13). BOSA
and savings accounts are two sets of routes over one engine, and neither finds the other's rows.
Every read is target-aware: a tenant-wide holder reads every branch, a branch-scoped one its own
branches, and an unknown or unseen id is one unnamed `403` to them (`404` only to a tenant-wide
holder). Mutations are idempotent tenant mutations checked at the account's branch, which is the
member's home branch when it opens.

**No route takes money in.** It comes through a receipt, whose obligations of type `DEPOSIT` (#589)
are the member's open accounts, named by account id, and each BOSA product in force that they have
no account of, named by product id: the first payment opens it. `due` is what is overdue from
earlier months and `expected` adds this month's. Money nothing was due for goes to the member's
oldest open `ORDINARY` savings account when the by-laws' `excess_money_route` is `SAVINGS`.

Two routes move savings inside the society. Both are final, idempotent and `SERIALIZABLE`, ask for
`savings.transfer` at the branch the money leaves (accounts of two branches also need
`journal.post_inter_branch`), and answer `201`
`{id, from_movement_id, to_movement_id, value_date}`:

| Method and path | Body |
| --- | --- |
| `POST /api/v1/deposits/savings-accounts/{id}/transfers` | `{to_savings_account_id, amount, signed_by}` |
| `POST /api/v1/deposits/savings-accounts/{id}/bosa-contributions` | `{to_bosa_account_id, amount}`, the same member's |

Another member's savings are paid only where the pack's `member_to_member_transfer_allowed` says so,
and `signed_by` then names enough of the signatories of a joint, group or company member. **BOSA
deposits have no such route.** Refusals: `404` or an unnamed `403` for an account the caller cannot
see; `409` `deposits.member_restricted`, `.member_not_eligible`, `.account_not_open`,
`.not_withdrawable_now`, `.balance_insufficient`, `.product_not_in_force`, `.account_closed`,
`.member_transfer_not_allowed`; `422` `deposits.amount_invalid`, `.destination_invalid`,
`.signatories_insufficient`. A monthly amount below the by-laws' minimum is `422`
`deposits.plan_below_minimum`.

`{family}` is `bosa` or `savings`; the permissions are `bosa_deposit.*` or `savings.*`.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/deposits/{family}-accounts?member_id&{family}_product_id&branch_id&status&number&page&size` | `.view` | `200` page; `number` is an account's number or a member's, matched whole |
| `GET /api/v1/deposits/{family}-accounts/{id}` | `.view` | `200`; a savings account `{account, child}`, the only read that names the child |
| `POST /api/v1/deposits/bosa-accounts` `{member_id, bosa_product_id, monthly_amount, interest_route}` | `.maintain` | `201` |
| `POST /api/v1/deposits/savings-accounts` `{member_id, savings_product_id, details}` | `.maintain` | `201` |
| `PUT /api/v1/deposits/bosa-accounts/{id}/interest-route` `{interest_route}` | `.maintain` | `200`; null goes back to the by-laws' |
| `PUT /api/v1/deposits/savings-accounts/{id}/details` `{name, child, target}` | `.maintain` | `200`; the whole set is replaced |
| `GET /api/v1/deposits/bosa-accounts/{id}/contribution-plans?page&size` | `.view` | `200` page, newest first |
| `POST /api/v1/deposits/bosa-accounts/{id}/contribution-plans` `{monthly_amount, effective_from}` | `.maintain` | `201`; from the first of this month or of one within a year |
| `GET /api/v1/deposits/{family}-accounts/{id}/movements?page&size` | `.view` | `200` page, newest first |
| `POST /api/v1/deposits/{family}-accounts/{id}/requests` `{kind, reason, legal_order, deposit_hold_id}` | `.maintain` | `201` the `PENDING` request; `FREEZE`, `UNFREEZE`, `PLACE_HOLD` with `legal_order` `{amount, reference}`, or `RELEASE_HOLD` with `deposit_hold_id` |
| `GET /api/v1/deposits/{family}-accounts/{id}/holds?page&size` | `.view` | `200` page, those in force first |
| `GET /api/v1/deposits/{family}-account-requests?status&page&size` | `.view` | `200` page |
| `GET /api/v1/deposits/{family}-account-requests/{id}` | `.view` | `200` |
| `POST /api/v1/deposits/{family}-account-requests/{id}/approve` | `.approve`; not the person who asked, unless the tenant switched `require_maker_checker_for_deposit_accounts` (for a legal hold `require_maker_checker_for_deposit_holds`) off | `200` |
| `POST /api/v1/deposits/{family}-account-requests/{id}/reject` `{reason}` | `.approve`; not the person who asked | `200` |
| `POST /api/v1/deposits/{family}-account-requests/{id}/withdraw` | `.maintain`; the person who asked only | `200` |

Three reads state an account or a member (#594); amounts are positive for what the society holds:

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/deposits/{family}-accounts/{id}/statement?from&to&size&cursor` | `.view` | `200` one page, oldest movement first |
| `GET /api/v1/deposits/member-statements/{member_id}?from&to&page&size` | `bosa_deposit.view` or `savings.view` | `200` `{member_id, from, to, bosa, savings}` |

An account's statement gives the balance before and after the page and after each movement, what is
held (`held_amount`) and the interest earned and not yet added (`accrued_interest`), both as they
are now. `from` and `to` are inclusive business dates at most 366 days apart, and `next_cursor` is
sealed for this account, window and caller (`422` `accounting.statement_window_invalid`,
`accounting.statement_cursor_invalid`, or `accounting.statement_cursor_stale` when a movement was
recorded behind it: start again). A member's statement lists their accounts by number with the
balance before `from` and at the end of `to`; `bosa` and `savings` are each a page, and null for a
caller without that family's code.

An account number is `D-` or `S-`, the member number and the product's code, with a counter from the
member's second savings account of a product (`S-M-0001-SAV-2`). `interest_route` is `DEPOSITS`,
`SAVINGS`, `CASH` or `PAYABLE`. `details.child` `{name, born_on}` is stated exactly for a `CHILDREN`
product and `details.target` `{amount, target_on}` only for a `TARGET` one. A change answers with no
typed text; only the reads show a name or a reason. A frozen account still takes money in.

`balance` is what the account has and `available_balance` what is left of it after its holds
(#590), before the product's minimum. `LOAN_COLLATERAL` and `GUARANTEE_LIEN` holds are placed and
released by lending, `LEGAL` ones by an approved request; a legal order may name more than there
is, so `available_balance` can be shown as zero while `balance` is not.

| Status | Code | When |
| --- | --- | --- |
| `403` | `deposits.request_self_decision` | The person who asked approves while a second person is required, or rejects; audited `DENIED` |
| `403` | `deposits.request_not_requester` | Another person withdraws; audited `DENIED` |
| `409` | `deposits.member_not_eligible`, `deposits.member_kyc_expired` | The person is no admitted member in good standing, or their identity documents or review have expired |
| `409` | `deposits.product_not_in_force` | No approved terms of the product are in force |
| `409` | `deposits.account_exists` | The member has an account of this BOSA product already |
| `409` | `deposits.account_closed` | The account is closed |
| `409` | `deposits.request_not_possible` | The act does not suit the account's status, no term runs for `END_TERM`, or it is `REACTIVATE`, which comes later |
| `409` | `deposits.request_pending_exists`, `deposits.request_not_pending` | One request waits at a time for an account, and is decided once |
| `422` | `deposits.product_unknown` | The tenant has no such product of this family |
| `409` | `deposits.hold_reference_in_use`, `deposits.hold_not_active` | The account is held under this order already; it has no such legal hold in force |
| `422` | `deposits.request_details_invalid` | The order or the hold is missing, or stated for another kind |
| `422` | `deposits.account_details_invalid`, `deposits.amount_invalid`, `deposits.plan_start_invalid` | A value the product or the currency does not admit |
| `422` | `deposits.reason_required`, `deposits.reason_too_long` | A reason is 1 to 500 characters |

### What waits for a decision in deposits and savings

**One list of every request in deposits and savings that the caller may decide.** The decision
itself stays on the record's own route.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/deposits/approvals?type&branch_id&own&page&size` | any one of the approve permissions below | `200` page, the oldest request first |
| `GET /api/v1/deposits/approvals/pending-count?own` | the same | `200` `total` and `by_type` |

| Type | Permission | `parent_record_id` |
| --- | --- | --- |
| `BOSA_ACCOUNT_REQUEST` | `bosa_deposit.approve` | the account |
| `SAVINGS_ACCOUNT_REQUEST` | `savings.approve` | the account |
| `UNCLAIMED_SAVINGS` (proposed) | `unclaimed_asset.approve` | the account |
| `BOSA_INTEREST` | `bosa_interest.approve`, tenant-wide | the product |
| `BOSA_PRODUCT_TERMS` | `bosa_product.approve`, tenant-wide | the product |
| `SAVINGS_PRODUCT_TERMS` | `savings_product.approve`, tenant-wide | the product |

A branch-scoped caller sees the requests of their branches. What the caller asked for themselves is
left out, and `own=true` lists only that. `label` is an account's number or a product's name and
never a member's; no typed reason is shown. Paying a loan from an account (#600) is decided with the
loan and is not listed.

### Withdrawals of savings (#595)

**A member takes savings out** (ADR 0068 N8). The money leaves the account and the payout is made in
one posting; a payout that later fails puts it back. BOSA deposits have no such route.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/deposits/savings-accounts/{id}/withdrawals` `{amount, channel, signed_by}` | `savings.withdraw` | `201`, `POSTED` |
| `POST /api/v1/deposits/savings-accounts/{id}/withdrawal-notices` `{amount}` | `savings.withdraw` | `201`, `NOTICE` |
| `POST /api/v1/deposits/savings-withdrawals/{id}/pay` `{channel, signed_by}` | `savings.withdraw` | `200`, `POSTED` |
| `POST /api/v1/deposits/savings-withdrawals/{id}/cancel` | `savings.withdraw` | `200`, `CANCELLED` |
| `GET /api/v1/deposits/savings-withdrawals?savings_account_id&status&page&size` | `savings.view` | `200` page, latest first |
| `GET /api/v1/deposits/savings-withdrawals/{id}` | `savings.view` | `200` |
| `GET /api/v1/deposits/savings-accounts/{id}/withdrawal-outlook` | `savings.view` | `200` |

All are checked at the account's branch. `channel` is `CASH`, `BANK`, `MOBILE_MONEY` or `CHEQUE`;
without it the member's preferred way, and cash until they have one. `signed_by` names enough of the
signatories of a joint, group or company member. The answer names the payout (`payout_id`), which is
paid as any other (#572, #578, #580), except cash: its payout has `teller_decides`, stays `PENDING`,
needs no approval of its own, and the teller pays it at
`POST /api/v1/till-sessions/{till_session_id}/payouts` within their own `TELLER_PAYOUT` limit. Above
it, or with no limit set, the teller asks for a teller approval first.

The outlook tells what a withdrawal would meet before one is made: the `maximum`, the `charge` (taken
out of what is left), `made_this_month` of the `monthly_limit`, `notice_above` with `notice_days`, how
many of `signatory_member_ids` must sign, and `refusals`, the codes any withdrawal is refused with now.
It holds nothing, so the withdrawal itself may still be refused.

A notice holds no money and is good for its amount, once, from `available_on` on.

| Status | Code | When |
| --- | --- | --- |
| `409` | `deposits.withdrawal_notice_required`, `deposits.withdrawal_notice_not_needed` | The by-laws ask for notice of this amount, or do not |
| `409` | `deposits.withdrawal_notice_running`, `deposits.withdrawal_not_waiting` | The days are not over; it was paid or cancelled |
| `409` | `deposits.not_withdrawable_now`, `deposits.withdrawal_limit_reached` | The product admits none now, or no more this month |
| `409` | `deposits.not_cleared_by_payouts` | The product's mapping set does not pay through payouts clearing |
| `409` | `deposits.balance_insufficient`, `deposits.account_not_open`, `deposits.member_restricted` | Holds and the product's minimum balance count |
| `422` | `deposits.amount_invalid`, `deposits.signatories_insufficient` | |

### Fixed and call deposits (#596)

**A savings account of a fixed or call product holds one term at a time** (ADR 0068 N7). A term is
placed with the whole balance, keeps the rate in force for that amount and the rules of that day to
its end, and while it runs no money enters or leaves the account.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/deposits/savings-accounts/{id}/terms?page&size` | `savings.view` | `200` page, newest first |
| `POST /api/v1/deposits/savings-accounts/{id}/terms` `{months, maturity, funding}` | `savings.maintain`, and `savings.transfer` for `funding` | `201`, `RUNNING` |
| `PUT /api/v1/deposits/savings-accounts/{id}/running-term/maturity` `{instruction, transfer_to_savings_account_id, signed_by}` | `savings.maintain` | `200` |
| `POST /api/v1/deposits/savings-accounts/{id}/running-term/call`, the same body | `savings.maintain` | `200`, with the day it ends |
| `GET /api/v1/deposits/savings-accounts/{id}/running-term/early-ending` | `savings.view` | `200`, what ending it today would come to |
| `POST /api/v1/deposits/savings-accounts/{id}/requests` `{kind: "END_TERM", reason}` | `savings.maintain`, then `savings.approve` | `201`, `PENDING` |

`maturity` says what becomes of the money: `ROLL_PRINCIPAL` places the principal again and leaves the
interest in the account, `ROLL_ALL` places both, `TRANSFER` moves all to another savings account of
the member and `PAY_OUT` pays them (`signed_by` as for a withdrawal). A fixed deposit states it with
its `months`; a call deposit states neither, but `TRANSFER` or `PAY_OUT` when it is called, and ends
once its notice is over. `funding` `{from_savings_account_id, amount}` first moves the member's own
money in.

The end of the last day pays the interest, less its tax, and follows the instruction. When that is
not possible, the money stays in the account and earns nothing, the term is `MATURED` and the member
gets a message. Ending early costs the part of the interest the product states
(`forfeited_interest`) and never any principal.

| Status | Code | When |
| --- | --- | --- |
| `409` | `deposits.not_a_term_account` | The product is neither fixed nor call |
| `409` | `deposits.term_running`, `deposits.term_not_running` | A term runs already, or none does |
| `409` | `deposits.term_nothing_to_place`, `deposits.account_not_open` | The account holds no money, or is frozen or closed |
| `409` | `deposits.term_call_state` | A call deposit is called once, and instructed only then |
| `409` | `deposits.interest_tax_not_stated` | The pack states no tax on interest, so none could be paid |
| `409` | `deposits.interest_behind` | An early ending waits until yesterday's interest is worked out |
| `422` | `deposits.term_length_invalid`, `deposits.term_instruction_invalid`, `deposits.signatories_insufficient` | |

`GET .../running-term/early-ending` tells beforehand what `END_TERM` would come to today: the
`interest_amount` earned, the `forfeited_amount` of it, the `withholding_tax_amount` at
`tax_percent`, and the `balance_after`. `interest_behind` is true while a day that is over has not
earned its interest yet, so the ending itself would be refused. It asks for nothing and stores
nothing, and is a `409` `deposits.term_not_running` when no term runs.

### Members behind with their monthly deposits (#598)

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/deposits/bosa-contribution-arrears?branch_id&cursor&size` | `bosa_deposit.view` | `200` `items`, `next_cursor`, `page_size` |

An admitted member who is not leaving is behind while they contributed less than the months before
this one asked: what they agreed to, or the by-law `minimum_monthly_deposit` where that is more
(ADR 0068 N4). It is worked out as it is read, so catching up clears it at once. An item holds
`member_id`, `member_number`, `branch_id`, `currency_code`, `overdue` (of earlier months),
`expected` (with this month) and `overdue_since`. A page may hold fewer than `size`, or none, and
still have a next one. A branch-scoped caller sees the members of their branches.

They have `BOSA_CONTRIBUTION_OVERDUE` on their standing, and are told once a month by the nightly
job `bosa-contribution-daily` (`member.deposits.behind`).

### Paying from savings and standing instructions (#597)

**What a member owes may be paid with their savings, and a member may have money moved out of an
account again and again** (ADR 0068 N8).

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/deposits/savings-accounts/{id}/obligation-payments` `{obligation, amount}` | `savings.transfer` | `201` `{movement_id, value_date}` |
| `POST /api/v1/deposits/savings-accounts/{id}/standing-instructions` `{kind, amount, target, frequency, starts_on, ends_on, retries}` | `savings.maintain`, and what moving the money takes: `savings.transfer`, or `savings.withdraw` for `PAYOUT` | `201`, `ACTIVE` |
| `GET /api/v1/deposits/savings-accounts/{id}/standing-instructions?page&size` | `savings.view` | `200` page, newest first |
| `GET .../standing-instructions/{standing_instruction_id}/runs?page&size` | `savings.view` | `200` page, latest due date first |
| `POST .../standing-instructions/{standing_instruction_id}/pause`, `/resume`, `/end` | `savings.maintain` | `200` |

`obligation` is `FEE`, `LOAN` or `SHARES`; without it the by-laws' order decides. No more than is owed
is taken, and never into a deposit.

`FIXED_AMOUNT` moves `amount` and `SWEEP_ABOVE` all that is above it. `target`
`{type, account_id, obligation, signed_by}` is another account of the member (`DEPOSIT_ACCOUNT`), what
they owe (`OBLIGATION`) or the member (`PAYOUT`, `signed_by` as for a withdrawal). The first due date
is after today; `frequency` is `WEEKLY`, `MONTHLY`, `QUARTERLY` or `YEARLY`. Each due date is carried
out once, when the business date has reached it. One that is refused is tried again on up to `retries`
(0 to 5) more days, then its run is `FAILED` with the code of the refusal and the member gets a
message. Another amount or target is another instruction.

| Status | Code | When |
| --- | --- | --- |
| `409` | `deposits.instruction_account_invalid` | A fixed or call deposit takes no instruction |
| `422` | `deposits.instruction_target_invalid` | The target is not the member's, is the account itself, or cannot take the money |
| `422` | `deposits.instruction_schedule_invalid` | It starts today or before, ends before it starts, or states more than 5 retries |
| `409` | `deposits.instruction_state_invalid` | It has ended, is not in the state the act needs, or has no due date left |

### Dormant and unclaimed savings (#599)

**Savings a member no longer uses go dormant, and in the end where the law sends them** (ADR 0068
N10). The nightly job `deposit-dormancy-daily` turns an account `DORMANT` after the product's
`dormancy_months` and opens a case after the months the regulatory pack states; no route does. A
member who comes back gets the account with the request `REACTIVATE` (#588), before the end of the
case or, for money in the reserve, after it.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/deposits/unclaimed-savings?status&page&size` | `savings.view` | `200` page, newest first |
| `GET /api/v1/deposits/unclaimed-savings/{unclaimed_asset_case_id}` | `savings.view` | `200` |
| `POST .../{unclaimed_asset_case_id}/notices` `{member_told_on, kin_told_on}` | `unclaimed_asset.manage` | `200`, `NOTIFIED` |
| `POST .../{unclaimed_asset_case_id}/meeting-minute` (the file as the body) | `unclaimed_asset.manage` | `200` |
| `GET .../{unclaimed_asset_case_id}/meeting-minute` | `savings.view` | `200`, the file |
| `POST .../{unclaimed_asset_case_id}/propose`, `/withdraw` | `unclaimed_asset.manage` | `200`, `PENDING` or `NOTIFIED` |
| `POST .../{unclaimed_asset_case_id}/reject` `{reason}` | `unclaimed_asset.approve` | `200`, `NOTIFIED` |
| `POST .../{unclaimed_asset_case_id}/approve` | `unclaimed_asset.approve`, the account's branch selected | `200`, `REMITTED` or `RESERVED` |
| `POST .../{unclaimed_asset_case_id}/reclaim` `{external_reference}` | `unclaimed_asset.manage` | `200`, `RECLAIMED` |

An act answers `{id, status, row_version}`; only the reads show typed text. A case states the rule it
was opened under: `destination` (`AUTHORITY`, `SOCIETY_RESERVE`), `notice_days` and
`needs_general_meeting`. The notice runs from the latest day stated. The approval adds the interest
the account earned, moves the whole balance and closes the account.

| Status | Code | When |
| --- | --- | --- |
| `403` | `deposits.unclaimed_self_decision` | The caller proposed it, and a second person decides |
| `403` | `deposits.unclaimed_not_proposer` | Only the person who proposed withdraws |
| `409` | `deposits.unclaimed_state_invalid` | The case is not in the state the act needs |
| `409` | `deposits.unclaimed_notice_running` | The notice is not over |
| `409` | `deposits.unclaimed_minute_required` | The law asks for the general meeting's minute |
| `409` | `deposits.unclaimed_member_returned` | The member used the account since |
| `409` | `deposits.unclaimed_account_not_ready` | The account is frozen or empty, or money of it is held |
| `422` | `deposits.unclaimed_notice_invalid` | No day is stated, or one is before the case or after today |
| `422` | `deposits.unclaimed_reference_invalid` | The authority's reference is missing or over 200 characters |

### Refunds and offsets of deposits (#600)

**What members who left were sent, and loans paid from deposits** (ADR 0068 N11), each family apart.
The completion of an exit sends the refunds, one for the member or one for each nominee; until it is
cleared, the exit lists the product `deposits` with its reasons, and shows `refund_due_on` where the
regulatory pack states a limit. The module that lends asks for an offset and approves it. No route
here does either.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/deposits/bosa-refunds?status&page&size`, `/{bosa_refund_id}` | `bosa_deposit.view` | `200` page, newest first; `200` |
| `POST /api/v1/deposits/bosa-refunds/{bosa_refund_id}/pay-again` | `bosa_deposit.approve`, the account's branch selected | `200`, `SENT` |
| `GET /api/v1/deposits/bosa-offsets?status&page&size`, `/{bosa_offset_id}` | `bosa_deposit.view` | `200` page, newest first; `200` |
| `POST /api/v1/deposits/bosa-offsets/{bosa_offset_id}/reject` `{reason}` | `bosa_deposit.offset` | `200`, `REJECTED` |
| `POST /api/v1/deposits/bosa-offsets/{bosa_offset_id}/withdraw` | `bosa_deposit.offset`; the person who asked | `200`, `WITHDRAWN` |

Savings have the same routes under `savings-refunds` and `savings-offsets`, with `savings.view`,
`savings.approve` and `savings.offset`. A refund is `OWED` when its payout never arrived; paying it
again makes a new payout of the same amount for the same person, and `attempt` counts them. An act on
an offset answers `{id, status, row_version}`; only the reads show typed text.

| Reason an exit waits | What to do |
| --- | --- |
| `deposit_request_pending`, `deposit_offset_pending` | Decide it |
| `deposit_opening_pending` | Post the opening balances, or take the member out of them |
| `deposit_withdrawal_waiting`, `deposit_instruction_active` | Pay or cancel the notice; end the instruction |
| `deposit_unclaimed_open` | The member is back: ask to reactivate the account |
| `deposit_interest_year_pending` | Decide and post the year's declared interest |
| `deposit_interest_rate_missing` | Approve an interim rate |
| `deposit_interest_tax_missing` | The regulatory pack states no tax on interest yet |
| `deposit_interest_not_ready` | The night's interest is not worked out yet |
| `deposit_account_frozen`, `deposit_hold_active`, `deposit_term_running` | Release it, or end the term |
| `deposit_nominees_incomplete` | The nominees of a member who died must share out 100% |

| Status | Code | When |
| --- | --- | --- |
| `403` | `deposits.offset_self_decision` | The caller asked for it, and a second person decides |
| `403` | `deposits.offset_not_requester` | Only the person who asked withdraws |
| `409` | `deposits.offset_not_pending` | It was decided already |
| `409` | `deposits.refund_not_owed` | The refund is on its way or was paid |

### Deposit and savings openings (#591)

**What members' accounts held when the society moved to Finaxis** (ADR 0068 N14), stated behind a
`DRAFT` opening-balance batch (#520), each family apart. Nothing moves until the batch is approved,
and the batch is submitted only when these totals equal its `MEMBER_DEPOSITS` line (BOSA) and its
`SAVINGS_DEPOSITS` line (savings) in each branch.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/deposits/{family}-openings/{opening_balance_batch_id}/lines?page&size` | `opening_balance.view` | `200` page, by account number |
| `GET /api/v1/deposits/{family}-openings/{opening_balance_batch_id}/totals` | `opening_balance.view` | `200` `{opening_balance_batch_id, totals}`, as the `PUT` answers |
| `PUT /api/v1/deposits/bosa-openings/{opening_balance_batch_id}/lines` `{lines: [{member_id, bosa_product_id, amount, monthly_amount}]}` | `opening_balance.prepare`; the batch's maker only | `200` `{opening_balance_batch_id, totals: [{branch_id, currency_code, amount, accounts}]}` |
| `PUT /api/v1/deposits/savings-openings/{opening_balance_batch_id}/lines` `{lines: [{member_id, savings_product_id, old_account_number, amount, last_activity_on, accrued_interest, term}]}` | `opening_balance.prepare`; the batch's maker only | `200`, the same, each total with its `accrued_interest` |
| `POST /api/v1/deposits/{family}-openings/{opening_balance_batch_id}/import` `{csv, check_only}` (#601) | `opening_balance.prepare`; the batch's maker only | `200` `{loaded, row_count, problem_count, problems, file_totals, totals}` |

A `PUT` states 1 to 500 accounts. An account stated before is replaced, `amount` `"0"` takes it out,
and every other stays. One bad line refuses them all. `monthly_amount`, `last_activity_on`
(`dd-MM-yyyy`) and `accrued_interest` (what the old books owed the account, #592) are optional. `term` `{rate_percent, placed_on,
matures_on, instruction}` is stated exactly for a fixed or call deposit (#596). It is an idempotent tenant mutation in a `SERIALIZABLE` transaction,
and writes one `deposit_opening.state` audit row with a count. The accounts open with the batch's
approval, so `bosa_account_id`, `savings_account_id` and `account_number` are null until then for an
account the member did not have.

An import reads a CSV of at most 2,000 rows, matched by member number and product code. It loads all
of them or, when any is at fault, none, and lists every row at fault with a code; the forms and the
codes are in [the runbook](../operations/opening-member-deposits.md).

| Status | Code | When |
| --- | --- | --- |
| `403` | `accounting.opening_batch_not_the_maker` | Another person made the batch; audited `DENIED` |
| `404` | `accounting.opening_batch_not_found` | No batch has this id in the tenant |
| `409` | `accounting.opening_batch_not_editable` | The batch is not a `DRAFT` |
| `422` | `deposits.member_not_eligible` | A line names nobody the society admitted, or one leaving |
| `422` | `deposits.product_unknown` | A line names no product of this family |
| `422` | `deposits.opening_term_invalid` | A fixed or call deposit has no term, or not a whole one that runs on the opening date; another account has one |
| `422` | `deposits.account_closed` | The member's account of this BOSA product is closed |
| `422` | `deposits.opening_line_repeated` | An account is stated twice |
| `422` | `deposits.amount_invalid` | An amount is negative or does not fit the currency |
| `422` | `deposits.opening_last_use_invalid` | The last use is after the opening date. Judged again when the batch is submitted and approved, because its date can change |

A `422` names the line, such as `lines[1]`. Approving a batch whose accounts changed since they were
stated is `409` `deposits.opening_line_stale`, and reversing one whose money has moved on or is
pledged is `409` `deposits.reversal_exceeds_balance`. The order of a go-live is in
[`opening-member-deposits.md`](../operations/opening-member-deposits.md).

### Yearly interest of BOSA deposits (#593)

The interest a BOSA product earned in a year (ADR 0068 N6), under
`/api/v1/deposits/bosa-interest-declarations`. Every route is tenant-wide. A read needs
`bosa_deposit.view`.

| Endpoint | Permission | Answer |
| --- | --- | --- |
| `POST` `{bosa_product_id, fiscal_year_id, rate_percent, appropriation_id?}` | `bosa_interest.prepare` | `201`, `DRAFT` until the background has worked it out, then `PENDING` |
| `POST /interim` `{bosa_product_id, rate_percent, effective_from}` | `.prepare` | `201`, `PENDING` |
| `GET ?bosa_product_id&kind&status&page&size` | view | `200` page, newest first; `kind` is `YEAR` or `INTERIM` |
| `GET /{id}` | view | `200` |
| `GET /{id}/totals` | view | `200` accounts, gross, tax withheld, paid and owed, and what tax and members would get at today's rate (`tax_percent`, `expected_tax_amount`, `expected_net_amount`, null while the pack states no rate): what an approver reads first |
| `GET /{id}/allocations?owed&page&size` | view | `200` page by account number; `owed=true` lists what is posted and not paid |
| `POST /{id}/withdraw` | `.prepare`, the declarer | `200`, `WITHDRAWN` |
| `POST /{id}/reject` `{reason}` | `.approve`, not the declarer | `200`, `REJECTED` |
| `POST /{id}/approve` | `.approve` | `200`, `APPROVED`, then `POSTED` once all of it is in the ledger |
| `POST /{id}/meeting-minute` (the file itself, JPEG, PNG or PDF, at most 5 MiB) | `.prepare` | `200` |
| `GET /{id}/meeting-minute` | view | `200` the file, as an attachment |
| `POST /{id}/pay` | `.approve` | `200`; the members are paid in the background |
| `POST /{id}/reverse` `{reason}` | `.approve` and `journal.reverse` | `200`, `REVERSED` |

An answer to an act holds `{id, status}` only. `appropriation_id` is stated exactly when the by-laws
in force on the year's last day say `SURPLUS`. The declarer approves their own only while
`require_maker_checker_for_deposit_interest` is off. A payment withholds the pack's
`interest_withholding_tax_percent` and goes by the account's `interest_route`, else the by-laws';
what cannot go its way (`CASH` before the counter serves it, a closed account) stays owed and is
tried again when `pay` is asked again. An `INTERIM` declaration pays nobody: it is the rate of
members who leave before their year's rate is declared.

| Status | Code | When |
| --- | --- | --- |
| `403` | `deposits.interest_self_decision` | The declarer approves while a second person is required, or rejects; the declarer or the approver reverses; audited `DENIED` |
| `403` | `deposits.interest_not_declarer` | Another person withdraws; audited `DENIED` |
| `409` | `deposits.interest_already_declared` | The product has live interest for the year, or an interim rate that waits |
| `409` | `deposits.interest_year_not_ended`, `deposits.interest_year_closed` | The year still runs; or the year is to bear the interest and its last period is closed |
| `409` | `deposits.interest_year_incomplete` | The accounts came in with an opening balance during the year |
| `409` | `member.bylaw_parameter_missing` | The by-laws state no `deposit_interest_basis` |
| `409` | `deposits.interest_appropriation_exceeded`, `deposits.interest_account_mismatch` | It comes to more than was set aside, or the mapping set draws on another account |
| `409` | `deposits.interest_not_pending`, `deposits.interest_not_posted`, `deposits.interest_not_reversible` | The act does not suit the status; interest is not reversed once its payment was asked for |
| `409` | `deposits.interest_minute_required`, `deposits.interest_minute_fixed`, `deposits.interest_nothing_to_pay` | No minute is attached, a payment has begun, or nobody is owed anything |
| `409` | `regulatory.parameter_missing` | The pack states no `interest_withholding_tax_percent` |
| `422` | `deposits.interest_rate_invalid`, `deposits.interest_year_invalid` | The rate or the year cannot be used |
| `422` | `deposits.interest_appropriation_required`, `deposits.interest_appropriation_not_used`, `deposits.interest_appropriation_invalid` | The appropriation is missing, not used by these by-laws, or set nothing aside |
| `422` | `deposits.reason_required`, `deposits.reason_too_long` | A reason is 1 to 500 characters |

### Share products (#553)

**The tenant's share products and their versioned terms** (ADR 0064 S3, S11). A product states what
never changes: code, name, class and currency (always the tenant's own). Its terms are versions,
proposed whole by one person and approved or rejected by another; an approval supersedes the
approved version the day before the new one starts. A product can be used while a version is in
force. Every mutation is an idempotent tenant mutation in the default transaction.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/share-products?page&size` | `share_product.view` | `200` page, by code |
| `GET /api/v1/tenant/share-products/{share_product_id}` | `share_product.view` | `200` |
| `POST /api/v1/tenant/share-products` `{code, name, share_class}` | `share_product.propose` | `201` |
| `GET .../share-products/{share_product_id}/versions?page&size` | `share_product.view` | `200` page, highest number first |
| `POST .../share-products/{share_product_id}/versions` | `share_product.propose` | `201` the `PENDING` version |
| `GET /api/v1/tenant/share-product-versions/{share_product_version_id}` | `share_product.view` | `200` |
| `POST .../{share_product_version_id}/approve` | `share_product.approve`; not the proposer, unless the tenant switched `require_maker_checker_for_share_products` off | `200` |
| `POST .../{share_product_version_id}/reject` `{reason}` | `share_product.approve`; not the proposer | `200` |
| `POST .../{share_product_version_id}/withdraw` | `share_product.propose`; the proposer only | `200` |

A code is `^[A-Z][A-Z0-9_]{0,19}$` and `share_class` is `COMPULSORY` or `VOLUNTARY`. A version is
`{effective_from, par_value, minimum_paid, transferable, refund_rule, seizable_on_default,
mapping_set_id, regulator_approval_reference}`. `effective_from` is `dd-MM-yyyy`, from the business
date to one year after it; the amounts are decimal strings in the product's currency; `refund_rule`
is `AT_EXIT` or `NEVER`; the reference is optional. The terms are checked again at approval.

| Status | Code | When |
| --- | --- | --- |
| `403` | `forbidden` | The permission is missing (named) |
| `404` | `resource_not_found` | No message is sent for this event on this channel |
| `409` | `notification.business_date_missing` | The tenant has no business date |
| `409` | `notification.template_stale` | `row_version` is not the tenant template's |
| `422` | `notification.template_language_unsupported` | The pack does not support the language |
| `422` | `notification.template_subject_invalid`, `_body_invalid` | A missing or bad text |
| `422` | `notification.template_placeholder_invalid` | An unknown or missing placeholder |

**Platform defaults.** A platform administrator, in the platform organisation, reads and rewrites
the defaults themselves at `/api/v1/platform/notification-templates`.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET ...?event_code&channel&language&page&size` | `notification_template.view` | `200` page |
| `PUT .../{event_code}/{channel}/{language}` | `notification_default_template.manage` | `200` |

A `PUT` body is `{subject, body, row_version}`, with the tenant route's text rules. A default is
neither created nor switched off. `404` `resource_not_found` when no default has that key, `409`
`notification.template_stale` when `row_version` is not current, and `422` for the text as above.
The change applies to every tenant without its own template for that key; it is recorded in the
platform organisation's audit log (no text) and change log.
| `403` | `shares.version_self_decision` | The proposer approves while a second person is required, or rejects; audited `DENIED` |
| `403` | `shares.version_not_proposer` | Another person withdraws; audited `DENIED` |
| `404` | `resource_not_found` | No product or version has this id in the tenant |
| `404` | `accounting.mapping_set_not_found` | No mapping set has this id in the tenant |
| `409` | `shares.product_code_taken` | The tenant has a product of this code |
| `409` | `shares.version_pending_exists` | A version of the product awaits a decision |
| `409` | `shares.version_not_pending` | The version is not `PENDING` |
| `409` | `shares.business_date_missing` | The tenant has no business date |
| `409` | `regulatory.parameter_missing` | The pack states no value for a term that needs one |
| `409` | `member.bylaw_version_missing`, `member.bylaw_parameter_missing` | A compulsory product and no by-law minimum in force on the start |
| `422` | `shares.product_invalid`, `shares.terms_invalid` | A code, name, amount or reference is not admissible |
| `422` | `shares.refund_not_allowed`, `shares.seizure_not_allowed` | The pack forbids the refund, or the seizure of compulsory shares |
| `422` | `shares.approval_reference_required` | A higher par value or minimum without the reference the pack requires |
| `422` | `shares.minimum_below_bylaws` | A compulsory minimum below the by-laws' |
| `422` | `shares.effective_from_past`, `shares.effective_from_too_far` | A start outside the window |
| `422` | `shares.starts_before_predecessor` | A start not after the approved version's |
| `422` | `accounting.mapping_role_missing` | The set maps no account to a role the terms post through |
| `422` | `shares.reason_required`, `shares.reason_too_long` | A rejection's reason (1 to 500 characters) |

### Share contributions (#555)

**A member's payment for shares**, recorded by an officer (ADR 0064 W1, D6, S2).

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/share-contributions` `{member_id, share_product_id, amount, receipt_number}` | `share_movement.post` | `201` the movement |

`amount` is a decimal string in the product's currency. `receipt_number` is the number of the receipt
or bank slip, 1 to 60 letters, digits and `.`, `_`, `/` or `-`: the ledger keeps it for good, so it
holds no sentence and no name. The first payment opens the member's account of the product in their
home branch. The session is on the account's branch. One person posts it: no second person is asked.

A receipt number pays into an account once. Sent again with the same amount, it answers the first
movement, whatever the `Idempotency-Key`. The movement's `source_reference` is `officer:` and the
number; a payment another module passed in carries that module's own prefix. The route is
`SERIALIZABLE`.

| Status | Code | When |
| --- | --- | --- |
| `400` | `validation_failed` | A field is missing, or the amount or receipt number is malformed |
| `403` | `forbidden` | The permission is missing (named), or the member is unknown or not visible to a branch holder (unnamed) |
| `404` | `resource_not_found` | No such member or product in the tenant, to a tenant-wide holder |
| `409` | `shares.member_not_eligible` | The member was never admitted, is leaving or has left |
| `409` | `shares.product_not_in_force` | The product has no approved terms today |
| `409` | `shares.account_closed` | The account is closed |
| `409` | `shares.contribution_reversed` | The receipt number names a payment since reversed; use another |
| `409` | `shares.pay_through_receipt` | The society takes money through receipts only (`payments_through_receipts`); record a receipt |
| `409` | `accounting.posting_request_conflict` | The receipt number was used for another amount |
| `409` | `regulatory.parameter_missing` | The pack states no ownership cap and the payment goes past the by-law minimum |
| `422` | `shares.amount_invalid` | The amount is zero or finer than the currency |
| `422` | `shares.ownership_cap_exceeded` | The member would hold more of the capital than the pack allows |

### Share accounts, movements and reversals (#554)

**A member's paid-up shares** (ADR 0064 D1, S2, S12, S17, S19). An account is one member's holding of
one product, in the branch it opened in for good. Its number is `<member number>-<product code>`. The
balance is an amount; `full_shares` is that amount in whole shares at the par value in force today,
`null` when no terms are in force.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/share-accounts?member_id&share_product_id&branch_id&status&page&size` | `share_account.view` | `200` page, by account number |
| `GET /api/v1/share-accounts/{share_account_id}` | `share_account.view` | `200` |
| `GET /api/v1/share-accounts/{share_account_id}/movements?page&size` | `share_account.view` | `200` page, newest first |
| `PUT /api/v1/share-accounts/{share_account_id}/dividend-payout-route` `{route}` | `share_movement.post` at the account's branch | `200` the route, null for the by-laws' default (#564); `409` `shares.account_closed` |
| `GET /api/v1/share-accounts/{share_account_id}/nominee-parts` | `share_account.view` at the account's branch | `200` `{share_account_id, member_id, currency_code, total_amount, transferred_amount, remaining_amount, undivided_amount, nominees: [{related_party_id, percent, amount}]}` (#561), what each nominee of a member who died is to receive; `409` `shares.member_not_deceased` unless an exit because of their death is under way |
| `GET /api/v1/share-accounts/{share_account_id}/statement?from&to&cursor&size` | `share_account.view` | `200` a statement page, oldest first (#439) |
| `POST /api/v1/share-movements/{share_movement_id}/reversals` `{reason}` | `share_movement.reverse` | `201` the reversal |
| `GET /api/v1/share-reversals?status&page&size` | `share_account.view` | `200` page |
| `GET /api/v1/share-reversals/{share_reversal_id}` | `share_account.view` | `200` |
| `POST /api/v1/share-reversals/{share_reversal_id}/approve` | `share_movement.reverse`; not the person who asked while the second person is required | `200` |
| `POST /api/v1/share-reversals/{share_reversal_id}/reject` `{reason}` | `share_movement.reverse`; not the person who asked | `200` |
| `POST /api/v1/share-reversals/{share_reversal_id}/withdraw` | `share_movement.reverse`; the person who asked only | `200` |

A statement covers `from` to `to` (`dd-MM-yyyy`, both required, at most 366 days). A page has
`opening_balance`, `closing_balance`, and `items` with the `balance` after each movement; shares held
are positive. `next_cursor` is sealed for the caller, the account and the window, and is sent back as
`cursor` with the same dates; it is `null` on the last page. No balance is ever taken from the client.

The reads and the acts are target-aware: a branch holder sees and acts on that branch's accounts. The
request answers `PENDING`; when the tenant has switched
`require_maker_checker_for_share_reversals` off (it is on unless two people turned it off) it
answers `APPROVED` with `self_approved`, and the movement is then already reversed. **The answer of
every change to a reversal carries no `request_reason` and no `decision_reason`**; the list and the
read do. The act that reverses posts in the account's branch, so the session is on that branch and
the actor holds `journal.reverse` too. Those routes are `SERIALIZABLE`.

| Status | Code | When |
| --- | --- | --- |
| `400` | `validation_failed` | A reason that is blank or over 500 characters |
| `403` | `forbidden` | The permission is missing (named), or the row is unknown or not visible to a branch holder (unnamed) |
| `400` | `invalid_parameter` | A statement date that is not `dd-MM-yyyy` in a year from 1900 to 9999, or a page size out of range |
| `422` | `accounting.statement_window_invalid` | A window reversed or over 366 days |
| `422` | `accounting.statement_cursor_invalid` | A cursor that is forged, expired or issued for another caller, account or window |
| `422` | `accounting.statement_cursor_stale` | A movement was recorded behind the cursor: start from the first page |
| `403` | `accounting.journal_self_reversal` | The person who posted the payment reverses it, whatever the switch |
| `403` | `shares.reversal_self_decision` | The person who asked approves while a second person is required, or rejects; audited `DENIED` |
| `403` | `shares.reversal_not_proposer` | Another person withdraws; audited `DENIED` |
| `404` | `resource_not_found` | No such row in the tenant, to a tenant-wide holder |
| `409` | `shares.movement_already_reversed` | The movement is reversed |
| `409` | `shares.reversal_pending_exists` | A reversal of the movement awaits a decision |
| `409` | `shares.reversal_not_pending` | The reversal is decided |
| `409` | `shares.reversal_exceeds_balance` | The account no longer holds what the payment added |
| `409` | `shares.account_closed` | The account is closed |
| `422` | `shares.movement_not_reversible` | The movement is not a contribution |

### Share transfers (#556)

**Shares given to another member** (ADR 0064 D8, S16, S17, S19, S20). One person asks, and the
approval, with the committee's minute, moves the shares at once.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `POST /api/v1/share-transfers` `{from_account_id, to_member_id, amount, reason}` | `share_transfer.request` | `201`, `PENDING` |
| `GET /api/v1/share-transfers?status&page&size` | `share_account.view` | `200` page, newest first |
| `GET /api/v1/share-transfers/{share_transfer_id}` | `share_account.view` | `200` |
| `POST /api/v1/share-transfers/{share_transfer_id}/approve` `{committee_minute_reference, committee_met_on}` | `share_transfer.approve`; not the person who asked while the second person is required | `200`, the shares have moved |
| `POST /api/v1/share-transfers/{share_transfer_id}/reject` `{reason}` | `share_transfer.approve`; not the person who asked | `200` |
| `POST /api/v1/share-transfers/{share_transfer_id}/withdraw` | `share_transfer.request`; the person who asked only | `200` |

Every route is target-aware at the branch of the account the shares leave. The approval posts, so
the session is on that branch, and accounts of two branches also need `journal.post_inter_branch`.
The receiver may be an applicant when asked, and is an `ACTIVE` member when approved; their account
opens in their home branch if they have none. Every rule is checked when asked and again when
approved. **The answer of a request, approval, refusal or withdrawal carries no `request_reason` and
no `decision_reason`**; the list and the read do. The setting `require_maker_checker_for_share_transfers` is on unless the tenant stores
`false`. The mutations are `SERIALIZABLE`.

| Status | Code | When |
| --- | --- | --- |
| `400` | `validation_failed` | A blank or long reason or minute reference, or an amount that is not a decimal string |
| `403` | `forbidden` | The permission is missing (named), or the row is unknown or not visible to a branch holder (unnamed) |
| `403` | `shares.transfer_self_decision` | The person who asked approves while a second person is required, or rejects; audited `DENIED` |
| `403` | `shares.transfer_not_requester` | Another person withdraws; audited `DENIED` |
| `404` | `resource_not_found` | No such account or transfer in the tenant, to a tenant-wide holder |
| `409` | `shares.transfer_not_allowed` | The regulatory pack does not allow transfers |
| `409` | `regulatory.parameter_missing` | The pack does not say whether, or after how long, shares are transferred |
| `409` | `shares.product_not_transferable` | The product's terms do not allow it |
| `409` | `shares.member_indebted` | The giver owes the society |
| `409` | `shares.transfer_exceeds_balance` | The account does not hold that much |
| `409` | `shares.transfer_held_too_short` | The account has not held that much for the pack's months |
| `409` | `shares.transfer_below_minimum` | The giver would keep less than the required shares |
| `409` | `shares.member_not_eligible` | The giver has left the society |
| `409` | `shares.transferee_not_active` | The receiver is not an active member (nor, when asked, an applicant) |
| `409` | `shares.account_closed` | One of the accounts is closed |
| `409` | `shares.transfer_not_pending` | The transfer is decided |
| `422` | `shares.transfer_to_self` | The receiver is the giver |
| `422` | `shares.transferee_unknown` | No member or applicant has the id |
| `422` | `shares.amount_invalid` | The amount is zero or does not fit the currency |
| `422` | `shares.ownership_cap_exceeded` | The receiver would hold more than the pack's cap |
| `422` | `shares.committee_minute_invalid` | The minute's date is after the business date |

### Share openings (#557)

**What members had paid for shares when the society moved to Finaxis** (ADR 0064 S7), stated behind
a `DRAFT` opening-balance batch (#520). Nothing moves until the batch is approved, and the batch is
submitted only when these totals equal its `SHARE_CAPITAL` line in each branch.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/share-openings/{opening_balance_batch_id}/lines?page&size` | `opening_balance.view` | `200` page, by account number |
| `GET /api/v1/share-openings/{opening_balance_batch_id}/totals` | `opening_balance.view` | `200` `{opening_balance_batch_id, totals}`, as the `PUT` answers |
| `PUT /api/v1/share-openings/{opening_balance_batch_id}/lines` `{lines: [{member_id, share_product_id, amount, first_paid_on}]}` | `opening_balance.prepare`; the batch's maker only | `200` `{opening_balance_batch_id, totals: [{branch_id, currency_code, amount, accounts}]}` |
| `POST /api/v1/share-openings/{opening_balance_batch_id}/import` `{csv, check_only}` | `opening_balance.prepare`; the batch's maker only | `200` `{loaded, row_count, problem_count, problems: [{row, code}], over_cap_count, over_cap_rows, cap_checked, totals}` (#563) |

A `PUT` states 1 to 500 members. A member stated before is replaced, `amount` `"0"` takes them out,
and everyone else stays, so a large society sends several. One bad line refuses them all. The totals
are the whole detail's. A member without an account of the product gets an empty one, dated the
opening date. `first_paid_on` is optional, `dd-MM-yyyy`, and not after the opening date. It is an
idempotent tenant mutation in a `SERIALIZABLE` transaction, and writes one `share_opening.state`
audit row with a count.

| Status | Code | When |
| --- | --- | --- |
| `403` | `accounting.opening_batch_not_the_maker` | Another person made the batch; audited `DENIED` |
| `404` | `accounting.opening_batch_not_found` | No batch has this id in the tenant |
| `409` | `accounting.opening_batch_not_editable` | The batch is not a `DRAFT` |
| `422` | `shares.member_not_eligible` | A line names nobody the society admitted, or one leaving |
| `422` | `shares.opening_product_unknown` | A line names no share product of the tenant |
| `422` | `shares.opening_line_repeated` | A member and product are stated twice |
| `422` | `shares.amount_invalid` | An amount is negative or does not fit the currency |
| `422` | `shares.opening_first_payment_invalid` | The first payment is after the opening date. Judged again when the batch is submitted and approved, because its date can change |

A `422` names the line, such as `lines[1]`.

**The import (#563)** takes a CSV as text, `member_number,product_code,amount,first_paid_on`, of at
most 2,000 rows. A file at fault is still a `200`: `loaded` is `false`, nothing is kept and
`problems` names each row (the header is row 1) and its code, never a cell. The codes are in
[`opening-member-shares.md`](../operations/opening-member-shares.md). `check_only` never loads. The
`problems` and `over_cap_rows` lists stop at 500; the counts do not. The batch errors above are the
same. A load writes the `share_opening.state` audit row of a `PUT`.

### Share offsets (#558)

**Shares that pay a member's loan** (ADR 0064 D9, S5, S10, S17, S19), at exit or on default. The
lending module asks for an offset and approves it through the port `ShareOffsets`, in the
transaction that moves the loan, so no route does either. A person reads, rejects or withdraws one.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/share-offsets?status&page&size` | `share_account.view` | `200` page, newest first |
| `GET /api/v1/share-offsets/{share_offset_id}` | `share_account.view` | `200` |
| `POST /api/v1/share-offsets/{share_offset_id}/reject` `{reason}` | `share_offset.approve`; not the person who asked | `200` |
| `POST /api/v1/share-offsets/{share_offset_id}/withdraw` | `share_offset.request`; the person who asked only | `200` |

Every route is target-aware at the branch of the share account. The mutations are `SERIALIZABLE`.
**The answer of a refusal or withdrawal carries no `request_reason` and no `decision_reason`**; the
list and the read do.
The codes marked "port" reach a caller through the lender's own route.

| Status | Code | When |
| --- | --- | --- |
| `400` | `validation_failed` | A blank or long reason |
| `403` | `forbidden` | The permission is missing (named), or the row is unknown or not visible to a branch holder (unnamed) |
| `403` | `shares.offset_self_decision` | The person who asked rejects, or approves while a second person is required (port); audited `DENIED` |
| `403` | `shares.offset_not_requester` | Another person withdraws; audited `DENIED` |
| `404` | `resource_not_found` | No such offset in the tenant, to a tenant-wide holder |
| `409` | `shares.offset_not_pending` | The offset is decided |
| `409` | `shares.not_seizable` | Port: the terms or the pack do not let the shares be seized |
| `409` | `shares.offset_member_not_leaving` | Port: an offset at exit for a member who is staying |
| `409` | `shares.offset_exceeds_balance` | Port: the account does not hold that much |
| `409` | `shares.offset_notice_running` | Port: the member's notice has not run out |
| `409` | `regulatory.parameter_missing` | Port: the pack does not say how long the notice is |
| `422` | `shares.offset_grounds_invalid` | Port: the loan, the notice or the officers are not stated |
| `422` | `shares.offset_division_invalid` | Port: the parts of the loan do not make up the amount |

### Dividends (#559)

**A draft dividend and what each account earns** (ADR 0064 S6, S21). It is paid out of a posted
surplus appropriation with a `dividend` line, at one rate for each share product. The by-laws say how
the year is measured (`dividend_basis`) and who earns (`dividend_eligibility`), within the pack's
`dividend_allowed_bases`. The acts that decide it are under "Deciding a dividend".

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/dividend-declarations?status&page&size` | `dividend.view` | `200` page, newest first |
| `GET /api/v1/dividend-declarations/{dividend_declaration_id}` | `dividend.view` | `200` |
| `GET /api/v1/dividend-declarations/{dividend_declaration_id}/allocations?payout_route&page&size` | `dividend.view` | `200` page by account number; tax, `arrears_to_shares` and `net` are null until it is posted |
| `GET /api/v1/dividend-declarations/{dividend_declaration_id}/totals` | `dividend.view` | `200` the tax and what the members receive, before the approval at the rates in force; once posted, also `arrears_to_shares`, `net`, `paid_out` by route and `still_owed` |
| `POST /api/v1/dividend-declarations` `{appropriation_id, rates: [{share_product_id, rate_percent}]}` | `dividend.prepare` | `201` id, status, `computing`, `row_version` |
| `PUT /api/v1/dividend-declarations/{dividend_declaration_id}/rates` `{rates}` | `dividend.prepare` | `200`, the same |
| `POST /api/v1/dividend-declarations/{dividend_declaration_id}/compute` | `dividend.prepare` | `200`, the same |
| `POST /api/v1/dividend-declarations/{dividend_declaration_id}/cancel` | `dividend.prepare` | `200`, the same |

Every route is checked tenant-wide. The figures are worked out in the background: `computing` is
`true` until they are those of the last request, and until then the read shows the run before.

| Status | Code | When |
| --- | --- | --- |
| `404` | `resource_not_found` | No such dividend in the tenant |
| `409` | `shares.dividend_not_appropriated` | The appropriation is unknown, not posted or has no dividend line |
| `409` | `shares.dividend_already_declared` | The appropriation has a dividend that is neither cancelled nor reversed |
| `409` | `shares.dividend_basis_not_allowed` | The pack does not allow the by-laws' basis |
| `409` | `shares.dividend_year_incomplete` | Shares were brought over after a day the basis needs a balance of |
| `409` | `shares.dividend_not_draft` | The dividend is no longer a draft |
| `409` | `member.bylaw_parameter_missing`, `regulatory.parameter_missing` | The by-laws or the pack do not state what the dividend needs |
| `422` | `shares.dividend_rates_invalid` | A repeated product, or a rate above 100 or of more than 4 decimals |
| `422` | `shares.dividend_product_unknown` | A rate names an unknown share product |

### Deciding a dividend (#562)

**From a computed draft to the ledger and back** (ADR 0064 S6, S19, S21). An approval answers
`APPROVED` at once; a background job posts the dividend and makes it `POSTED`.

| Route | Permission | Success |
| --- | --- | --- |
| `POST /api/v1/dividend-declarations/{dividend_declaration_id}/capital-evidence` (the file itself, JPEG, PNG or PDF, at most 5 MiB) | `dividend.prepare` | `200` id, status, `computing`, `row_version` |
| `GET /api/v1/dividend-declarations/{dividend_declaration_id}/capital-evidence` | `dividend.view` | `200` the file, as an attachment |
| `POST /api/v1/dividend-declarations/{dividend_declaration_id}/submit` `{regulator_approval_reference?}` | `dividend.prepare` | `200`, the state |
| `POST /api/v1/dividend-declarations/{dividend_declaration_id}/withdraw` | `dividend.prepare`, the submitter | `200`, a draft again |
| `POST /api/v1/dividend-declarations/{dividend_declaration_id}/return` `{reason}` | `dividend.approve`, not a maker | `200`, a draft again |
| `POST /api/v1/dividend-declarations/{dividend_declaration_id}/approve` | `dividend.approve` | `200`, `APPROVED` |
| `POST /api/v1/dividend-declarations/{dividend_declaration_id}/reverse` `{reason}` | `dividend.approve` and `journal.reverse` | `200`, `REVERSED` |

| Status | Code | When |
| --- | --- | --- |
| `403` | `shares.dividend_self_decision` | A maker returns it, or approves or reverses it while `require_maker_checker_for_dividends` is on |
| `403` | `shares.dividend_not_submitter` | Someone else withdraws it |
| `403` | `accounting.journal_self_reversal` | The approver reverses it |
| `409` | `shares.dividend_not_computed` | It is still being worked out, or comes to nothing |
| `409` | `shares.dividend_terms_changed` | The by-laws share a dividend out differently now: compute it again |
| `409` | `shares.dividend_exceeds_appropriation` | It comes to more than was set aside |
| `409` | `shares.dividend_capital_evidence_missing` | No evidence is attached |
| `409` | `shares.dividend_reserve_not_mapped` | A product's mapping set names another reserve than the appropriation filled |
| `409` | `shares.dividend_product_not_in_force` | A product that earns it has no approved terms in force |
| `409` | `shares.dividend_not_pending` | It is not waiting for a decision |
| `409` | `shares.dividend_not_reversible` | It is not posted, or a member was paid out |
| `422` | `shares.dividend_regulator_approval_required`, `shares.dividend_regulator_reference_invalid` | The regulator's approval is missing or malformed |

### Paying a dividend out (#564)

`POST /api/v1/dividend-declarations/{dividend_declaration_id}/pay-out` (`dividend.approve`) answers
`200` with the state and pays the members in the background (ADR 0064 S9). Unpaid required shares
come first where the by-laws deduct them. The rest goes by the route of the account, else by the
by-law `dividend_default_payout_route`, else it stays payable:

| Route | What happens |
| --- | --- |
| `REINVEST` | More shares of the account that earned it, within the ownership cap |
| `SAVINGS` | Added to the member's oldest open ordinary savings account (#594); without one it stays payable |
| `CASH` | A payout to the member, which a second person approves (#583) |
| `PAYABLE` | The society owes it to the member |

Unpaid shares are compulsory shares, whichever share type earned the dividend; a member without a
compulsory account gets one.

`GET .../allocations?payout_route=PAYABLE` lists what is still owed. The `payout_route` of an
allocation is null while nothing of it was paid, and `PAYABLE` when only its unpaid shares were.
Asking again tries what is owed once more, and pays nobody twice. The first member paid out makes
the dividend final; a payout that paid nobody leaves it reversible.

| Status | Code | When |
| --- | --- | --- |
| `409` | `shares.dividend_not_posted` | It is not in the ledger yet, or was reversed |
| `409` | `shares.dividend_nothing_to_pay` | Every member was paid out |
| `409` | `shares.dividend_product_not_in_force` | A product whose shares it buys has no approved terms in force |
| `409` | `shares.dividend_payable_not_mapped` | The mapping set of a product whose shares it buys names another member payable account than the one the dividend was credited to |

### Members behind with their shares (#560)

**Who has paid less for their compulsory shares than is due by now** (ADR 0064 S8, S15), worked out
as it is asked. The minimum is the higher of the by-laws' `minimum_share_capital` and the minimum of
the compulsory products in force. `INITIAL` is the pack's `share_buildup_initial_percent` of it, due
from admission; `FULL` is all of it, due `share_buildup_months` after the first payment, or after
admission for a member who never paid. The by-laws' months count, up to the pack's. A milestone
that neither states is not due.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/share-buildup-arrears?branch_id&cursor&size` | `share_account.view` | `200` `items`, `next_cursor`, `page_size` |

Each item holds `member_id`, `member_number`, `branch_id`, `admitted_on`, `milestone`, `due_on`,
`currency_code`, `required`, `paid` and `shortfall`. **A page may hold fewer than `size`, or none, and
still have a `next_cursor`**: read on until it is null. A branch-scoped reader sees the members of
their branches, and another branch is `403`. The same members carry the restriction
`SHARE_BUILDUP_OVERDUE` on their standing, and are reminded once for each milestone by the nightly
job `share-buildup-daily` (`member.shares.overdue`).

### Regulatory Packs (Platform, #513)

**Regulatory packs and their versions.** Base path: `/api/v1/platform/regulatory-packs`. A pack is
the platform's reference data for one market, regulator and licence class (ADR 0060 W1, W2). Its
versions are proposed by one platform person and checked by a second. Every route needs the
platform organisation context: a tenant token is refused `403` `platform_context_required`. Every
mutation is an idempotent platform-scope mutation in the default (READ COMMITTED) transaction;
`Idempotency-Key` is optional and the server generates one when omitted. The reads are rate limited
by `platform-read`, the mutations by `platform-command`: no new rate-limit policy is added.

| Method and path | Permission | Body | Answer |
| --- | --- | --- | --- |
| `GET /api/v1/platform/regulatory-packs?market_code&status&page&size` | `regulatory_pack.view` | none | `200` page, by pack code |
| `GET /api/v1/platform/regulatory-packs/{pack_id}` | `regulatory_pack.view` | none | `200`, any status |
| `GET /api/v1/platform/regulatory-packs/{pack_id}/versions?status&page&size` | `regulatory_pack.view` | none | `200` page, newest version number first |
| `GET /api/v1/platform/regulatory-packs/{pack_id}/versions/{version_id}` | `regulatory_pack.view` | none | `200`, the version with its parameters |
| `GET /api/v1/platform/regulatory-packs/{pack_id}/versions/{version_id}/diff?against` | `regulatory_pack.view` | none | `200`, the keys that differ |
| `POST /api/v1/platform/regulatory-packs/{pack_id}/versions` | `regulatory_pack.propose` | `{effective_from, change_summary, parameters}` | `201`, `Location` set to the version |
| `PATCH .../versions/{version_id}` | `regulatory_pack.propose`, the author only | `{parameters}` | `200` |
| `POST .../versions/{version_id}/submit` | `regulatory_pack.propose`, the author only | none | `200`, `PENDING_APPROVAL` |
| `POST .../versions/{version_id}/withdraw` | `regulatory_pack.propose`, the author only | `{reason}` | `200`, `CANCELLED` |
| `POST .../versions/{version_id}/return` | `regulatory_pack.approve` | `{reason}` | `200`, back to `DRAFT` |
| `POST .../versions/{version_id}/reject` | `regulatory_pack.approve` | `{reason}` | `200`, `REJECTED` |
| `POST .../versions/{version_id}/approve` | `regulatory_pack.approve` | none | `200`, `APPROVED`; the open approved version of the pack is `SUPERSEDED` in the same write (ADR 0060 Q18) |

The `...` rows sit under `/api/v1/platform/regulatory-packs/{pack_id}/versions`. Every version route
is nested under its pack: a version id that belongs to another pack is `404`
`regulatory.pack_version_not_found`, and the refusal changes nothing. The named `403` for a missing
authority comes first, so a caller without the code learns nothing about the version.

A mutation's `@PreAuthorize` names only its mutation code. The service checks the view it implies
(`regulatory_pack.view`) and the separation of duties. The author may not check their own version,
so `return`, `reject` and `approve` are refused `403` to the author
(`regulatory.pack_version_checker_is_author`) and to the submitter
(`regulatory.pack_version_checker_is_submitter`). `amend`, `submit` and `withdraw` are refused
`403` `regulatory.pack_version_not_author` to anyone but the author. `withdraw`, `return` and
`reject` accept an empty body: a missing reason is the service's `422`
`regulatory.pack_version_reason_required`, and a reason over 500 characters is
`regulatory.pack_version_reason_too_long`.

**Pack reads.** The list is filtered by `market_code` (two upper-case letters) and `status`
(`ACTIVE` or `RETIRED`). A malformed filter is `400` `invalid_parameter`. The version list is
filtered by `status` (`DRAFT`, `PENDING_APPROVAL`, `APPROVED`, `REJECTED`, `CANCELLED` or
`SUPERSEDED`). `page` and `size` follow [Pagination](#pagination). A version's detail carries its
parameters at their current revision, by key: at most 100, returned whole inside the resource and
not paged, because the array is bounded (ADR 0060 decision H).

**Diff semantics.** `GET .../versions/{version_id}/diff` compares the stored parameters of the
baseline (before) with those of the version (after), each at its own current revision. A key is
listed when its value type, canonical value or citation differs, sorted by key, with `ADDED`,
`REMOVED` or `CHANGED`. Without `against` the baseline is the predecessor: the pack's `APPROVED` or
`SUPERSEDED` version with the latest `effective_from` strictly before this one's, never the version
itself. A first version has no predecessor, so every key is `ADDED` and `against_version_id` is
`null`. `against` must be a version of the same pack (`404` otherwise). `against` equal to the
version answers an empty list. Any status may be diffed, so a draft can be compared with the version
it would replace.

**Dates and values.** Request dates are `dd-MM-yyyy` (`effective_from`). A parameter's `value` is
any
JSON value: a string stays a string (`"12.5000"`), and nothing passes through a floating-point
number. A proposal or amendment carries at least one and at most 100 parameters; more is `400`
`validation_failed` before the service's own `422` `regulatory.pack_version_too_many_parameters`.

**Errors.** Besides the shared `400`, `401`, `403`, `409`, `413`, `415` and `500` (see
[Error Responses](#errors)), these routes answer:

| Status | Code | When |
| --- | --- | --- |
| `403` | `platform_context_required` | A tenant token reads or acts on a pack route |
| `403` | `regulatory.pack_version_not_author` | Amend, submit or withdraw by a person other than the author |
| `403` | `regulatory.pack_version_checker_is_author` | Return, reject or approve by the author |
| `403` | `regulatory.pack_version_checker_is_submitter` | Return, reject or approve by the submitter |
| `404` | `regulatory.pack_not_found` | Unknown pack |
| `404` | `regulatory.pack_version_not_found` | Unknown version, or a version of another pack (and an unknown `against`) |
| `409` | `regulatory.pack_retired` | Propose, amend, submit or approve on a retired pack |
| `409` | `regulatory.pack_version_in_preparation` | A version of the pack is still `DRAFT` or `PENDING_APPROVAL` when proposing |
| `409` | `regulatory.pack_version_number_taken` | The next number was taken by a concurrent proposal |
| `409` | `regulatory.pack_version_transition_not_allowed` | The act does not apply to the version's status |
| `409` | `regulatory.pack_version_content_mismatch` | Approval after the content changed since submission |
| `409` | `regulatory.pack_version_dates_overlap` | Approval whose dates overlap a version in force |
| `422` | `regulatory.pack_version_effective_from_not_future` | The start is not in the future, or not after the latest approved version |
| `422` | `regulatory.pack_version_starts_before_predecessor` | The start is not after the version it supersedes |
| `422` | `regulatory.pack_version_reason_required` | A withdrawal, return or rejection with no reason |
| `422` | `regulatory.pack_version_reason_too_long` | A reason of more than 500 characters |
| `422` | `regulatory.parameter_key_unknown` | A parameter key is not in the catalogue |
| `422` | `regulatory.parameter_value_invalid` | A value is malformed for its type, or an explicit `null` |

**Example: propose a version.** Request:

```json
{
  "effective_from": "01-01-2027",
  "change_summary": "Liquidity ratio update",
  "parameters": [
    {
      "parameter_key": "min_liquidity_ratio_pct",
      "value_type": "PERCENT",
      "value": "15",
      "source_citation": "GN 675 of 2019, reg 46(1)"
    }
  ]
}
```

Response `201` with `Location: /api/v1/platform/regulatory-packs/{pack_id}/versions/{version_id}`:

```json
{
  "id": "0195f2a4-7c1e-7d2a-9b6e-3f1a2c4d5e6f",
  "pack_id": "0195f2a0-1111-7000-8000-000000000001",
  "version_number": 2,
  "status": "DRAFT",
  "status_reason": null,
  "effective_from": "01-01-2027",
  "effective_to": null,
  "change_summary": "Liquidity ratio update",
  "parameter_revision": 1,
  "content_digest": null,
  "proposed_by": "0195f2a0-2222-7000-8000-000000000002",
  "submitted_by": null,
  "submitted_at": null,
  "approved_by": null,
  "approved_at": null
}
```

**Example: diff a version with its predecessor.** `GET .../versions/{version_id}/diff` answers:

```json
{
  "version_id": "0195f2a4-7c1e-7d2a-9b6e-3f1a2c4d5e6f",
  "against_version_id": "0195f2a0-3333-7000-8000-000000000003",
  "differences": [
    {
      "parameter_key": "min_liquidity_ratio_pct",
      "kind": "CHANGED",
      "before": {
        "value_type": "PERCENT",
        "value": "15",
        "source_citation": "GN 675 of 2019, reg 46(1)"
      },
      "after": {
        "value_type": "PERCENT",
        "value": "20",
        "source_citation": "GN 675 of 2019, reg 46(1) (as amended)"
      }
    }
  ]
}
```

### Tenant Regulatory Bindings (Platform, #513)

**A tenant's regulatory binding.** Base path:
`/api/v1/platform/tenants/{tenant_id}/regulatory-bindings`. A binding names the pack a tenant is
bound to, over an inclusive window (ADR 0060 W2, W3, Q5, Q6). The reads are in the platform
organisation and need `regulatory_pack.view`: holders of either binding mutation hold that view, and
`tenant.view` is not used, so bindings are not shown to staff who cannot see packs. The platform
organisation has no binding and lists an empty page. An unknown tenant is `404`
`regulatory.binding_tenant_not_found` on every route.

| Method and path | Permission | Body | Answer |
| --- | --- | --- | --- |
| `GET /api/v1/platform/tenants/{tenant_id}/regulatory-bindings?status&page&size` | `regulatory_pack.view` | none | `200` page, newest request first |
| `GET /api/v1/platform/tenants/{tenant_id}/regulatory-bindings/{binding_id}` | `regulatory_pack.view` | none | `200`, any status |
| `POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings` | `regulatory_binding.request` | `{regulatory_pack_code, effective_from?}` | `201`, `Location` set to the binding |
| `POST .../regulatory-bindings/{binding_id}/approve` | `regulatory_binding.approve` | none | `200`, `ACTIVE` |
| `POST .../regulatory-bindings/{binding_id}/reject` | `regulatory_binding.approve` | `{reason}` | `200`, `REJECTED` |

A binding's status is `PENDING_APPROVAL`, `ACTIVE`, `ENDED`, `REJECTED` or `WITHDRAWN`. The response
carries `regulatory_pack_code` and the decision: `decided_by` and `decided_at` name the person who
approved the binding, or who rejected it when its status is `REJECTED`, and `decision_reason` holds
a
rejection's reason. The requester is never the decider (`regulatory.binding_checker_is_requester`,
`403`). `binding_id` belongs to the tenant in the path; another tenant's binding is `404`
`regulatory.binding_not_found`.

An unbound tenant takes an initial binding by a request with no `effective_from`; it starts on the
tenant's business date at approval. A bound tenant takes a change: `effective_from` is required and
must be after the business date. Approving a change ends the binding it replaces the day before. A
reject needs a reason (`422` `regulatory.binding_reason_invalid` when missing, blank or over 500
characters). A mutation answers the binding it wrote, read back through the detail route.

**Errors.** Besides the shared errors (see [Error Responses](#errors)), these routes answer:

| Status | Code | When |
| --- | --- | --- |
| `403` | `platform_context_required` | A tenant token reads or acts on a binding route |
| `403` | `regulatory.binding_checker_is_requester` | The requester approves or rejects the binding |
| `403` | `regulatory.binding_system_actor` | A system actor acts on a binding |
| `404` | `regulatory.binding_tenant_not_found` | Unknown tenant |
| `404` | `regulatory.binding_not_found` | Unknown binding, or another tenant's |
| `409` | `regulatory.binding_pending_exists` | A binding is already pending for the tenant |
| `409` | `regulatory.binding_tenant_not_operating` | The tenant is not `ACTIVE` or `SUSPENDED` |
| `409` | `regulatory.binding_platform_organisation` | The platform organisation cannot be bound |
| `409` | `regulatory.binding_dates_overlap` | The window overlaps another binding |
| `409` | `regulatory.binding_transition_not_allowed` | Approve or reject on a binding not `PENDING_APPROVAL` |
| `409` | `regulatory.binding_stale` | The binding changed since it was read |
| `422` | `regulatory.market_not_deployed` | The pack's market is not in `finaxis.deployment.markets` |
| `422` | `regulatory.binding_pack_not_found` | Unknown pack code |
| `422` | `regulatory.binding_pack_retired` | The pack is retired |
| `422` | `regulatory.binding_market_mismatch` | The pack belongs to another market than the tenant's |
| `422` | `regulatory.binding_pack_unchanged` | The pack is the one already bound |
| `422` | `regulatory.binding_effective_from_required` | A bound tenant's change has no start |
| `422` | `regulatory.binding_effective_from_not_allowed` | An unbound tenant's initial binding names a start |
| `422` | `regulatory.binding_effective_from_not_future` | The start is not after the business date |
| `422` | `regulatory.binding_starts_before_predecessor` | The start is not after the binding it ends |
| `422` | `regulatory.binding_reason_invalid` | A rejection with no reason, or one over 500 characters |

**Example: request a binding for an unbound tenant.** Request:

```json
{
  "regulatory_pack_code": "KE-SASRA-NWDT"
}
```

Response `201`:

```json
{
  "id": "0195f2b1-4d2e-7c3f-8a9b-1c2d3e4f5a6b",
  "organisation_id": "22222222-2222-2222-2222-222222222222",
  "pack_id": "0195f2a0-4444-7000-8000-000000000004",
  "regulatory_pack_code": "KE-SASRA-NWDT",
  "status": "PENDING_APPROVAL",
  "effective_from": null,
  "effective_to": null,
  "requested_by": "0195f2a0-2222-7000-8000-000000000002",
  "requested_at": "2026-12-19T09:14:03.512+03:00",
  "decided_by": null,
  "decided_at": null,
  "decision_reason": null
}
```

### Current Tenant

Base path: `/api/v1/tenant`.

| Method | Path | Summary                                | Permission    | Shape |
|--------|------|----------------------------------------|---------------|-------|
| GET    | `/`  | Get current tenant from active context | `tenant.view` | item  |

The response uses `TenantDetailResponse`, including `bootstrap_status` and
`bootstrap_failure_code` (a closed code, see
[Maker-Checker Tenant Onboarding](#maker-checker-tenant-onboarding)), and the always-present,
nullable `status_reason` of the tenant's last transition (see
[Platform Tenant Administration](#platform-tenant-administration)).

### Regulatory Profile (#513)

**The tenant's regulatory profile.** `GET /api/v1/tenant/regulatory-profile` (ADR 0060 W2, W3, W7;
row 18). It is tenant context only, and the organisation is the caller's active one: no parameter
names a tenant, so another tenant's profile cannot be asked for. It needs `regulatory_policy.view`,
tenant-wide (held by every seeded `TENANT_ADMIN` and the bootstrap `local-admin`). It is a read: it
writes nothing and audits nothing. Rate limiting uses the `tenant-read` policy.

The profile shows the market, the pack bound on the tenant's business date, the version of that pack
in force on the date, the languages the tenant may present in with its default, and every stored
parameter of that version. It shows no pending or scheduled change (ADR 0060 O7). The version's
`effective_to` is the last day the version is in force, and an approved successor may set it.

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/tenant/regulatory-profile` | `regulatory_policy.view`, tenant-wide | `200` profile; `409` when not in force |

**Answer (`200`).** `organisation_id`, `business_date` (`dd-MM-yyyy`), `market_code`, `pack`
(`code`,
`name`, `regulator`, `licence_class`), `version` (`id`, `version_number`, `effective_from`,
`effective_to`, `null` when open), `supported_languages`, `default_language` and `parameters` (each
`parameter_key`, `value_type`, `value` and `source_citation`, by key). A parameter absent from the
version is absent from the list: a `GAP` key is not stored.

**Languages (W7).** The two Tanzanian packs offer `["en", "sw"]` with `en` as the default; the two
Kenyan packs offer `["en"]`. A client shows a choice of language only when `supported_languages` has
more than one entry, and it never hard-codes a language by market.

**Unbound tenant.** A tenant with no binding in force on its business date is refused `409`
`regulatory.binding_missing`, not answered with nulls: the market and the default language come from
the pack, and there is no default market (ADR 0060 W3, Q6). The bootstrap tenant `FINAXIS-LOCAL` is
bound to `KE-SASRA-NWDT` by migration `V67` (ADR 0060 Q17), so its profile answers `200`; every
other tenant is bound through the platform binding routes (see
[Tenant Regulatory Bindings](#tenant-regulatory-bindings-platform-513)). A bound pack with no
version in force is `409` `regulatory.pack_version_missing`.

**Other refusals.** A platform-context token is `403` `tenant_context_required`. A token without
`regulatory_policy.view` is `403` with the named detail `Missing permission:
regulatory_policy.view.`

**Example (`200`, a Tanzanian tenant bound to `TZ-TCDC-TIER3A`):**

```json
{
  "organisation_id": "22222222-2222-2222-2222-222222222222",
  "business_date": "15-03-2027",
  "market_code": "TZ",
  "pack": {
    "code": "TZ-TCDC-TIER3A",
    "name": "Tanzania Tier 3 SACCOS, category A licence (GN 675 of 2019)",
    "regulator": "TCDC",
    "licence_class": "TIER3A"
  },
  "version": {
    "id": "0195f2a0-5555-7000-8000-000000000005",
    "version_number": 1,
    "effective_from": "01-01-2026",
    "effective_to": null
  },
  "supported_languages": ["en", "sw"],
  "default_language": "en",
  "parameters": [
    {
      "parameter_key": "supported_languages",
      "value_type": "LANGUAGE_LIST",
      "value": ["en", "sw"],
      "source_citation": "<the citation stored with the version>"
    },
    {
      "parameter_key": "default_language",
      "value_type": "LANGUAGE",
      "value": "en",
      "source_citation": "<the citation stored with the version>"
    }
  ]
}
```

The `parameters` array lists every stored key of the version; the example shows two of them, and
the citation text is whatever the version stores, shown here as a placeholder.

### Tenant Users

Base path: `/api/v1/tenant/users`. List filters: `q`, `user_status`, `membership_status`,
`sort_by`, `sort_dir`, `page`, `size`. Sorting is described under [Pagination](#pagination).

| Method | Path         | Summary                           | Permission    | Shape    |
|--------|--------------|-----------------------------------|---------------|----------|
| GET    | `/`          | Search users in the active tenant | `user.view`   | page     |
| POST   | `/`          | Invite tenant user                | `user.invite` + `membership.view` + `user.view` | mutation |
| GET    | `/{user_id}` | Get tenant user                   | `user.view`   | item     |

Invite request and response:

```json
{
  "email": "member@acme.test",
  "username": "member01",
  "display_name": "Member One",
  "phone_e164": "+254711000000",
  "membership_type": "STAFF",
  "primary_branch_id": "33333333-3333-7333-8333-333333333333",
  "branch_assignments": [
    {
      "branch_id": "33333333-3333-7333-8333-333333333333",
      "assignment_type": "HOME"
    }
  ],
  "role_assignments": [
    {
      "role_id": "55555555-5555-7555-8555-555555555555",
      "scope_type": "TENANT",
      "branch_id": null
    }
  ],
  "send_keycloak_invite": true,
  "send_application_invite": false
}
```

```json
{
  "user_id": "66666666-6666-7666-8666-666666666666",
  "membership_id": "77777777-7777-7777-8777-777777777777",
  "user_status": "DRAFT",
  "membership_status": "PENDING_APPROVAL"
}
```

A `role_assignments[]` entry with `scope_type` `BRANCH` must carry a `branch_id`; without one the
invite is `400 validation_failed` with the violation attributed to
`role_assignments[n].branch_id`, and nothing is created (#207; it used to be a `500`). A `TENANT`
entry that names a `branch_id` is `422 invalid_operation` (also formerly a `500`). See
[Role Assignments](#role-assignments).

Every other client mistake in the invite is refused with a `4xx` problem (`code`, `detail`,
`request_id`), and **atomically**: a refused invitation leaves no user, membership, branch
assignment, role assignment or audit row behind (#211; each used to be a `500`). Permission checks
still run first, so a caller without `user.invite` gets `403` for a well-formed body (a body that
fails Bean Validation is a `400` before any permission check, as on every route).

- **`409 conflict`**: the user (matched by email, ignoring case) already has a membership in the
  organisation in any state but `REVOKED` ("This user already has a membership in the selected
  organisation."; a revoked member is re-invited, below); the `username` is already held by another
  user
  (usernames are global and case-insensitive); or the organisation is not `ACTIVE`. The email and
  username lookups are courtesies that give the specific message; two concurrent invitations for
  one new email or username can both pass them, and the loser, refused by the database's unique
  index, gets the same `409` with "A user with this email or username already exists; retry the
  invitation."
- **`422 invalid_operation`**: a `role_id` is unknown, belongs to another organisation or is not
  `ACTIVE`; a `branch_id` (`primary_branch_id`, a branch assignment or a branch-scoped role) is
  unknown, belongs to another organisation or is not `ACTIVE`; or a `TENANT` role names a branch.
  The detail never echoes the offending value.
- **`400 validation_failed`**: an email the service refuses though the DTO accepts it (for example
  `user@localhost`), no branch assignment for a member type that needs one, or no role assignment.

**Re-inviting a revoked member (ADR 0037, #172).** The same route and permission invite a user whose
membership in the organisation is `REVOKED`: the response is the same `201`, `membership_id` is the
revoked membership's id (no second membership is made), and `membership_status` is
`PENDING_APPROVAL` again. The membership type, primary branch, preferences and assignments come from
the new request, the caller becomes the maker (`created_by`), the membership's dates and
`status_reason` are cleared and its direct permission overrides are deleted; the first life's
assignments stay as ended history. A checker other than the re-inviter approves it again
(`lifecycle.approver_is_membership_maker` for the re-inviter, as for any invitation), and the
approval sends a fresh invitation: the dispatch keys, and so the background job ids, carry the
membership's generation (`:G<n>` from the first re-invitation; a membership never re-invited keeps
the keys it always had). The audit row is the transition's own, `membership.reinvite`, not
`user.invite`. A membership in any other state is still the `409` above.

### Memberships

Base path: `/api/v1/tenant/memberships`. List filters: `q`, `membership_status`, `membership_type`,
`user_id`, `staff_number`, `member_number` (deprecated), `sort_by`, `sort_dir`, `page`, `size`.
`user_id` narrows the list to that user's membership in the active organisation (a malformed UUID is
`400`; a user with no membership here is an empty page). `staff_number` is an exact match (`400`
when it is not a positive integer). Sorting is described under [Pagination](#pagination).

**Staff number (#287, #533, [ADR 0040](../adr/0040-member-number.md)).** The detail and the list
items carry `staff_number`: the membership's number within this organisation, a positive integer
taken from the tenant's `MEMBER` counter when the membership first becomes `ACTIVE`, gapless across
the organisation's staff and unique within it. It is `null` while the membership has never been
active (an invitation awaiting approval, or revoked before approval, takes none). Suspension,
revocation and a re-invite keep it, so a returning user keeps their number; nothing edits it. A
user of two tenants has a number in each. Memberships active before the number existed were numbered
by `V35` in the order they first became active.

**Deprecated: `member_number`.** The former name of `staff_number`; it is not the SACCO member's
number. For one release the responses still carry it, with the same value, and the list still
accepts it as a filter (`400 invalid_parameter` when both filters are sent and differ). Both are
marked deprecated in OpenAPI. Move to `staff_number`.

| Method | Path                          | Summary                         | Permission              | Shape    |
|--------|-------------------------------|---------------------------------|-------------------------|----------|
| GET    | `/`                           | Search tenant memberships       | `membership.view`       | page     |
| GET    | `/{membership_id}`            | Get membership                  | `membership.view`       | item     |
| POST   | `/{membership_id}/activate`   | Approve and activate membership | `user.approve` + `membership.view` | mutation |
| POST   | `/{membership_id}/suspend`    | Suspend membership              | `membership.suspend` + `membership.view` | mutation |
| POST   | `/{membership_id}/reactivate` | Reactivate                      | `membership.reactivate` + `membership.view` | mutation |
| POST   | `/{membership_id}/revoke`     | Revoke membership               | `membership.revoke` + `membership.view` | mutation |
| PATCH  | `/{membership_id}`            | Edit type and primary branch    | `membership.update` + `membership.view` | mutation |

**Self-access guard (#341, ADR 0043).** Suspending or revoking the caller's **own** membership is
`403 lifecycle.self_membership_change`. The check runs after the permission check and the lookup
(a caller without the permission still gets `403 forbidden`, an unknown membership `404`) and
before any write: nothing changes, nothing cascades, and the attempt is one `DENIED`, `HIGH` audit
row under `membership.suspend` or `membership.revoke`, with the caller as `subject_user_id`.
Reactivating or editing one's own membership, and revoking one's own role or branch assignment,
stay allowed.

**Edit (`PATCH /{membership_id}`, #161).** The body takes `membership_type` (`STAFF`, `ADMIN` or
`AUDITOR`) and `primary_branch_id`; an absent key leaves the field as it is, an explicit
`primary_branch_id: null` clears it, and at least one field is required (else `422`). A revoked or
`SYSTEM` membership, a `SYSTEM` type and a branch that is not an ACTIVE branch of the tenant are
`422 invalid_operation`; an ACTIVE membership cannot move to `STAFF` or `ADMIN` while the user holds
no active branch assignment (`409`, as activation requires one; an `AUDITOR` may have none); an
unknown membership is `404`. Idempotent, answers the membership detail,
and is audited as `membership.update` naming the changed fields (ADR 0033).

**Invitation status and recovery (#274).** A membership detail carries `invitation`: `status`
(`AWAITING_APPROVAL`, `IN_PROGRESS`, `FAILED`, `COMPLETED` or `NOT_REQUIRED`), `attempts`
(provisioning attempts plus resends), `last_error_code` and `updated_at`. It is derived from the
membership and its Keycloak provisioning dispatch, not a new lifecycle state (the user and
membership state machines are unchanged): `FAILED` is a membership still awaiting approval whose
user waits on provisioning and whose job has ended without success (a failed dispatch behind an `ACTIVE` or
`SUSPENDED` member is stale and reads `COMPLETED`). The membership and its dispatch are read by
one statement, and the dispatch is that of the membership's current generation: a re-invited member
awaits approval until that life's approval queues its own, whatever the first life's dispatch ended
as (ADR 0037). `last_error_code` is the closed failure
code (`IDENTITY_PROVIDER_FAILED`, `CONFLICT`, `NOT_FOUND`, `INVALID_STATE`, `DATABASE_ERROR`,
`UNEXPECTED`, `CANCELLED` for a job ended because its membership was revoked, or `UNKNOWN` for a
failure recorded before codes existed), while `FAILED` or while `IN_PROGRESS` after an attempt that
will be retried: never the failure's text. It is `null` on the answer of a mutation that does not read it.

| Method | Path                                  | Summary                       | Permission                           | Shape    |
|--------|---------------------------------------|-------------------------------|--------------------------------------|----------|
| POST   | `/{membership_id}/invitation/retry`   | Run failed provisioning again | `user.approve` + `membership.view`   | mutation |
| POST   | `/{membership_id}/invitation/resend`  | Send the invitation email again | `user.invite` + `membership.view` + `user.view` | mutation |

`retry` runs the failed job again under its own id (a job still scheduled or running is left
alone, a job that is gone is queued again). It is no approval: it is `409` unless the membership is
awaiting approval with provisioning pending and a recorded dispatch that did not succeed, and it
changes no state of its own. `resend` applies to an account that exists in Keycloak and has not
signed in (`INVITED`), whose membership here is `ACTIVE` and which has a succeeded provisioning
dispatch in any organisation (the account is global: a tenant that activated an
already-provisioned user has none of its own), else
`409 lifecycle.invitation_resend_not_applicable` (a revoked or suspended member is never mailed). It
is rate limited per account, a second resend inside the cooldown
(`finaxis.invitation.resend-cooldown`, 5 minutes) being `409 lifecycle.invitation_resend_too_soon`,
and each resend is one durable job that carries no personal data: it emails the account's linked
Keycloak subject, only if the account is still `INVITED` when it runs, and fails for reconciliation
rather than creating an identity when no subject is linked. Both answer the
membership detail, are idempotent, and are audited (`user.invitation_retry`,
`user.invitation_resend`). A membership revoked while its job waited ends the job without calling
Keycloak, audited as a failed `user.keycloak_provisioning`, and shows `FAILED` with `last_error_code`
`CANCELLED`, unless the dispatch had already
succeeded, which a redelivered job leaves as it is.

Membership response and revoke request:

```json
{
  "id": "77777777-7777-7777-8777-777777777777",
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "user_id": "66666666-6666-7666-8666-666666666666",
  "username": "member01",
  "email": "member@acme.test",
  "display_name": "Member One",
  "user_status": "ACTIVE",
  "membership_status": "ACTIVE",
  "membership_type": "STAFF",
  "primary_branch_id": "33333333-3333-7333-8333-333333333333",
  "created_at": "2026-07-25T08:00:00Z",
  "updated_at": "2026-07-25T08:10:00Z"
}
```

```json
{
  "reason": "User left the organisation."
}
```

Activating (approving) a membership answers `409 conflict`, and changes nothing, when the
membership is not `PENDING_APPROVAL`; when the user has no active branch assignment (member types
`SYSTEM` and `AUDITOR` are exempt) or no active role assignment yet; or when the user account is not
in a state that allows identity provisioning (a user without a linked identity must be `DRAFT` or
`PENDING_APPROVAL`) or the membership activation (a user with a linked identity must be `ACTIVE` or
`INVITED`), except a `PROVISIONING_IDP` user whose dispatch is unfinished, which answers `202` (see
Repeating a 202 approval). The detail names the missing prerequisite, for example `The membership cannot be
approved until the user has an active role assignment.` These were `500`s before #211. The
permission check (`403`) and the unknown-membership check (`404`) still come first.

Revoking a membership that is already `REVOKED` is `409 conflict` with the detail
`This membership has already been revoked.`, and changes nothing: no state change, no transition
row, no audit row (#207; it used to be a `500`). A second revoke under a new `Idempotency-Key` is
refused rather than repeated; replaying the original key still returns the original response. A
revoked member is not lost for good: the invite route re-invites them on the same membership (ADR
0037, see [Re-inviting a revoked member](#tenant-users)).

#### Decision remarks

**Maker-checker refusals on a membership (#156).** `POST .../memberships/{id}/activate`, on the
tenant and the platform route, refuses with `403 lifecycle.approver_is_membership_maker` ("The
approver cannot be the member's inviter.") or `403 lifecycle.approver_is_membership_beneficiary`
("The approver cannot be the invited user."); a missing permission is still `403 forbidden`. Each
refusal writes a `DENIED`, `HIGH` audit row (action `user.approve`, the invited user as subject,
the code as reason) in its own transaction, so the request's rollback does not take it; a refusal
before the rule (permission, 404) writes none. An audit search on `action=user.approve` therefore
also returns refused attempts; add `outcome=SUCCESS` for approvals only.

Three approvals accept an **optional** JSON body carrying a remark. The body itself is optional and
so is the field, so a call without one behaves exactly as before:

| Route | Permission |
|-------|------------|
| `POST /api/v1/tenant/memberships/{membership_id}/activate` | `user.approve` + `membership.view` |
| `POST /api/v1/platform/tenants/{tenant_id}/memberships/{membership_id}/activate` | `user.approve` + `membership.view` |
| `POST /api/v1/platform/tenants/{tenant_id}/approve` | `tenant.approve` + `tenant.view` |

```json
{
  "reason": "Checked against the signed request form."
}
```

`reason` is at most 500 characters; a longer one is `400` (`validation_failed`) and nothing is
changed. The remark never changes who may approve. Replaying a request with the same
`Idempotency-Key` and body returns the original response; the same key with a different body is
the usual idempotency mismatch.

Where the remark lands depends on the path, because a membership approval does not always activate
the membership itself:

| Route and outcome                                        | `status_reason`                      | Audit `reason`                            |
|----------------------------------------------------------|--------------------------------------|-------------------------------------------|
| Membership activate, **200** (invitee already has an identity) | membership `ACTIVATE` transition | `user.approve` and `membership.activate`  |
| Membership activate, **202** (identity provisioning queued) | none; the membership stays `PENDING_APPROVAL` | `user.approve` only; the later job-driven `membership.activate` row carries no reason |
| Tenant approve, **202**                                  | the organisation and its head office | the `START_PROVISIONING`, head office and organisation `ACTIVATE` transition rows |

**Repeating a 202 approval (#162).** A membership whose user is `PROVISIONING_IDP` because an
earlier approval queued identity provisioning answers the same route again with **`202`** and the
membership detail, never `409` for that state. The repeat recovers a failed provisioning job: a
`FAILED` job is enqueued again under its existing JobRunr id, so the same job runs again; a job
still scheduled for a JobRunr retry, enqueued or processing is left alone, and nothing is published.
A repeat requests no second application invitation, which the first approval already requested. A
user whose provisioning dispatch has already `SUCCEEDED`, or has no dispatch, still answers
**`409 conflict`** and changes nothing. Maker-checker, window and prerequisite checks run as on the
first approval. Each repeat buys one attempt: a requeued job that fails again goes straight to
`FAILED`. A job still `SCHEDULED` for its retry can be hours away (`3^n` seconds after the n-th
failure), and a repeat before then answers `202` and changes nothing. A repeat sent with the same
`Idempotency-Key` as an earlier approval replays that stored `202` and requeues nothing, so send a
fresh key or omit the header. The requeue commits on JobRunr's connection at once, so a later
rollback of the approval can leave the job running without a committed `user.approve` row. See
[Failed Keycloak provisioning](../operations/tenant-provisioning.md#failed-keycloak-provisioning).

The membership detail does not expose a status reason. The platform tenant detail does, as
`status_reason` (see [Platform Tenant Administration](#platform-tenant-administration)), and so
does the branch detail.

#### Reason bounds

Every lifecycle `reason` is validated twice: by Bean Validation on the request body, and again by
the application layer's value objects, so a non-HTTP caller cannot bypass the bound. A rejection
from either layer is `400` (`validation_failed`) and changes nothing: no state change, no
transition row, no audit row. Whether a reason is required is carried by the type: `Reason`
(required, non-null) or `DecisionRemark` (optional, nullable). The text is trimmed before it is
stored or audited. The minimum is measured after trimming; the maximum is checked on the raw
request text by Bean Validation and again after trimming by the value object, so a reason padded
past 500 characters is rejected even if its trimmed text would fit.

- **Required, 3 to 500 characters and not blank (`Reason`):** tenant suspend, return, reject and
  deprovision; branch suspend, close, discard and return (withdraw; return also on the platform
  routes);
  membership suspend and revoke; user suspend and deactivate.
- **Optional, at most 500 characters (`DecisionRemark`):** branch submit, activate and reactivate
  (submit and activate also on the platform routes), tenant approve and reactivate, membership
  activate and reactivate, user reactivate.

An optional `reason` may be omitted: `{}`, `{"reason": null}` and a blank `reason` are all
accepted and record no reason. An absent body is accepted wherever the body itself is optional
(the branch, tenant approve and reactivate, and membership activate and reactivate routes); user
reactivate still requires a body, `{}` being enough. The tenant-setting, business-date and role
reasons are not bounded by this rule.

Behaviour changes (#206). The optional bodies of
`POST /api/v1/branches/{branch_id}/submit`, `.../activate` and `.../reactivate` and of
`POST /api/v1/platform/tenants/{tenant_id}/reactivate` previously skipped Bean Validation, so
the advertised 500 character limit was not enforced:

- a `reason` of 501 to 1000 characters was accepted, stored, echoed and audited (`200`); it is now
  `400 validation_failed`;
- on tenant reactivate a `reason` of 1001 or more characters overflowed
  `organisation.status_reason VARCHAR(1000)` and surfaced as `500`; it is now
  `400 validation_failed`;
- a padded `reason` is now stored and audited trimmed (`"  Audit done "` is recorded as
  `"Audit done"`);
- a blank optional `reason` (`""`, `"   "`) is now recorded as no reason (`NULL`); it used to be
  stored as the blank string;
- the bounds are measured after trimming, so `"  ab  "` on a required route is now
  `400 validation_failed`, where it used to pass the 3 character minimum.

As on every route that validates its body, validation runs before the permission check, so a
caller without the permission who sends an over-long `reason` receives `400`, not `403`. Every
`@RequestBody` DTO that carries constraints must be `@Valid`; the architecture test
`RequestBodyValidationArchitectureTest` enforces it.

### Branch Assignments

Base path: `/api/v1/tenant/branch-assignments`. List filters: `branch_id`,
`assignment_type`, `status`, `user_id`, `sort_by`, `sort_dir`, `page`, `size`. Sorting is
described under [Pagination](#pagination).

| Method | Path               | Summary                   | Permission               | Shape    |
|--------|--------------------|---------------------------|--------------------------|----------|
| GET    | `/`                | Search branch assignments | `branch_assignment.view` | page     |
| GET    | `/{assignment_id}` | Get branch assignment     | `branch_assignment.view` | item     |
| POST   | `/`                | Assign user to branch     | `user.assign_branch` + `branch_assignment.view` | mutation |
| DELETE | `/{assignment_id}` | Revoke branch assignment  | `user.revoke_branch` + `branch_assignment.view` | mutation |

**Self-assignment (#342, ADR 0044).** When `user_id` is the caller, `POST /` also needs
`user.assign_self` held tenant-wide, checked right after its own permission (which also answers
`404` for an unknown branch) and before any other lookup.
Only the seeded administrator roles hold it (every tenant's `TENANT_ADMIN`, the bootstrap
`local-admin` and `PLATFORM_SUPER_ADMIN`), and no role can be granted it through the API. Anyone
else is refused `403 forbidden` with detail `Missing permission: user.assign_self.`, even for an
assignment they already hold; assigning someone else is unchanged.

Reads are target-aware (ADR 0030, decision 5) and carry no coarse `@PreAuthorize` gate: the
check is a tenant-wide `branch_assignment.view` **or** that permission on the assignment's branch,
and the application layer is the only authorisation.

- `GET /{assignment_id}`: a tenant-wide holder gets `404` for an unknown id; a branch-scoped holder
  gets `403` for an assignment on another branch and for an unknown id alike (no existence
  oracle); no grant: `403`.
- `GET /`: lists the assignments of every branch the caller holds the view on, restricted in the
  query so pages and totals are exact. An explicit `branch_id` outside that set is `403`; no grant
  is `403`. Without `branch_id`, one rule applies to every tenant caller: the list defaults to the
  selected branch when the caller may view it, and is every viewable branch otherwise (clear the
  selection to list across all). A `user_id` filter switches that default off: the user's
  assignments are listed across every branch the caller may view, and only an explicit `branch_id`
  narrows them (#188).
- A grant scoped to a branch counts only while the branch is `ACTIVE` (issue #242): the
  assignments of a suspended or closed branch are visible to a tenant-wide holder only, and to a
  branch-scoped holder they are absent from the list and `403` by id or by `branch_id`.

- `POST /` reads the assignment it wrote **by its id**, gated like `GET /{assignment_id}` at that
  assignment's branch, so a branch with more than a page of assignments can no longer answer `404`
  after a successful assign.
- **Behaviour change (ADR 0030 step 6c).** `POST /` now authorises at the **target branch**, like
  every branch-targeted mutation: `user.assign_branch` and `branch_assignment.view`, each held
  tenant-wide **or** on that branch. Before, the controller also demanded the tenant-wide
  `user.assign_branch`, so a branch-scoped holder was refused at its own branch; it can now assign
  at **its** branch (and gets a named `403` for any other branch). `DELETE /{assignment_id}` changed
  the same way: a branch-scoped revoker, refused before, now revokes at its own branch.
- `DELETE /{assignment_id}` is an authorised combined lookup, like the role-assignment revoke: the
  service resolves where the caller may revoke (`user.revoke_branch` **and**
  `branch_assignment.view`, tenant-wide or per branch; `403` naming the first code held nowhere),
  then reads the row, never returned to the caller. A tenant-wide holder gets `404` for an unknown
  id. A branch-scoped holder gets the **same** `403` (`Missing permission: user.revoke_branch.`,
  same status and body apart from `request_id` and the echoed `instance` path) for an unknown id
  and for an assignment on a branch it may not act on, so existence is no oracle; at its own
  branch it revokes. A caller with no grant at all gets `403` naming the first missing code.

Assign request and response:

```json
{
  "user_id": "66666666-6666-7666-8666-666666666666",
  "branch_id": "33333333-3333-7333-8333-333333333333",
  "assignment_type": "HOME"
}
```

```json
{
  "id": "88888888-8888-7888-8888-888888888888",
  "user_id": "66666666-6666-7666-8666-666666666666",
  "branch_id": "33333333-3333-7333-8333-333333333333",
  "assignment_type": "HOME",
  "status": "ACTIVE"
}
```

### Roles

Base path: `/api/v1/tenant/roles`. List filters: `q`, `status`, `system_role`,
`sort_by`, `sort_dir`, `page`, `size`. Role permission list filters: `page`, `size`. Without a
`status` filter the list omits `ARCHIVED` roles; `status=ARCHIVED` lists them. A role's `status` is
`ACTIVE`, `DISABLED` or `ARCHIVED` (terminal); every change is one `role_transition_log` row.

Endpoints:

- `GET /`: search roles. Permission `role.view`. Shape: page.
- `POST /`: create role. Permission `role.create` + `role.view`. Shape: mutation.
- `GET /{role_id}`: get role. Permission `role.view`. Shape: item.
- `PATCH /{role_id}`: update role metadata. Permission `role.update` + `role.view`. Shape: mutation.
  Each field is optional (#340). `role_name`: absent or `null` keeps the name; a value must hold
  a non-whitespace character, or the request is `400 validation_failed`. `description`: absent
  keeps it, an explicit `null` clears it, a string sets it, and a blank string is
  `400 validation_failed` (send `null` to remove a description). An empty body is a no-op update
  that still writes its `role.update` audit row.
- `POST /{role_id}/activate`: re-enable a `DISABLED` role. Permission `role.activate` +
  `role.view`. Shape: mutation. Any other status (including a repeat) is 409 `conflict`. When the
  caller holds an `ACTIVE` assignment of the role (any scope), re-enabling it gives them its
  permissions back, so it also needs `user.assign_self` tenant-wide (#342, ADR 0044): `403
  forbidden`, detail `Missing permission: user.assign_self.`, otherwise.
- `POST /{role_id}/deactivate`: disable an `ACTIVE` role. Permission `role.deactivate` +
  `role.view`. Shape: mutation. Any other status (including a repeat) is 409 `conflict`.
- `POST /{role_id}/archive`: archive a role, a **terminal** state (ADR 0035, #297). Permission
  `role.archive` + `role.view`. Shape: mutation, no request body. Allowed from `ACTIVE` or
  `DISABLED`; refused `409 conflict` while the role has any `ACTIVE` assignment (the `detail`
  names how many: "The role has 2 active assignments; revoke them before archiving it"), for a
  system role, and for a role that is already archived. Nothing leaves `ARCHIVED`: activate,
  deactivate and archive are `409` after it, and the role's permissions, name and description are
  not edited (`409`) and it cannot be assigned or invited to (`422`). An archived role is hidden
  from the default list (`GET /` with no `status`), is listed by `status=ARCHIVED` and is still
  read by `GET /{role_id}`. **Its `role_code` stays reserved:** creating a role with an archived
  role's code is `409`, and the message says so. Assignments are not revoked on the caller's
  behalf; revoke them first. Audit action `role.archive` (for both source states, with the source
  in the row's `from` metadata), one row per call.
- `GET /{role_id}/permissions`: list role permissions. Permission `role.view`.
  Shape: page.
- `POST /{role_id}/permissions`: grant role permission. Permission `role.assign_permission` +
  `role.view`. Shape: mutation. Refused with `400 validation_failed` when it grants a mutation
  permission whose required views the role does not hold (see "Role composition" below), and with
  `422 invalid_operation` for `user.assign_self`, which only the seeded administrator roles hold
  and no role can be granted (#342, ADR 0044; see "Self-assignment" under Role Assignments). When
  the caller holds an `ACTIVE` assignment of the role (any scope), the grant adds to their own
  access, so it also needs `user.assign_self` tenant-wide: `403 forbidden`, detail
  `Missing permission: user.assign_self.`, otherwise, even when the role already has the
  permission. Removing a permission needs no such check.
- `DELETE /{role_id}/permissions/{role_permission_id}`: remove role permission grant.
  Permission `role.remove_permission` + `role.view`. Shape: mutation. The permission check is
  first (`403` naming `Missing permission: role.view.` when the view is missing), then the role
  and the grant are looked up (`404`). Refused with `400 validation_failed` when it removes a view
  that a held mutation permission needs.

`POST /{role_id}/permissions` reads the grant it wrote **by role and permission code**, gated by
`role.view`, so a role holding more than a page of grants can no longer answer `404` after a
successful grant.

Create role and assign-permission examples:

```json
{
  "role_code": "LOAN_OFFICER",
  "role_name": "Loan Officer",
  "description": "Can operate loan origination workflows."
}
```

```json
{
  "permission_code": "loan.application.view"
}
```

Role detail response:

```json
{
  "id": "55555555-5555-7555-8555-555555555555",
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "role_code": "LOAN_OFFICER",
  "role_name": "Loan Officer",
  "description": "Can operate loan origination workflows.",
  "system_role": false,
  "status": "ACTIVE",
  "missing_view_permissions": [],
  "created_at": "2026-07-25T08:00:00Z",
  "updated_at": "2026-07-25T08:10:00Z"
}
```

#### Role composition and `missing_view_permissions`

A role that holds a mutation permission must hold every view permission the catalogue pairs with
it (`required_view_permissions` on [Permissions](#permissions); [ADR
0030](../adr/0030-mutation-permission-implies-view-permission.md)), so the user can see their
writes. The two composition routes enforce it, counting only `ACTIVE` permissions, and take a row
lock on the role first so concurrent requests cannot both commit a violating role:

- **Grant** a mutation whose views are not all held: `400`, `code` `validation_failed`, nothing
  written. The `detail` lists every missing view and the permission that needs it:

```json
{
  "type": "urn:finaxis:problem:validation_failed",
  "title": "Bad Request",
  "status": 400,
  "detail": "Missing view permissions: branch.view (required by branch.suspend).",
  "instance": "/api/v1/tenant/roles/55555555-5555-7555-8555-555555555555/permissions",
  "code": "validation_failed",
  "request_id": "019f7d3b-3fa4-7f91-a0a4-49b038244bd0"
}
```

  The problem carries no `violations` member: the `detail` lists them in a fixed format.

  With several missing views the entries are joined by `; `, one per view and needing mutation.

- **Remove** a view that another held mutation needs: `400`, `code` `validation_failed`, `detail`
  `Permission branch.view is required by held permissions: branch.close, branch.suspend.`
- Granting a view never fails, and granting a **new** mutation fails only on **its own** missing
  views, so a role that already violates the rule can be repaired one permission at a time.
  Re-granting a mutation the role already holds is an idempotent no-op; granting one that is not
  `ACTIVE` (it grants nothing) is written without the check. Neither is ever refused. Removing a
  mutation or a context permission never fails.

Role list items and the role detail carry **`missing_view_permissions`**: the sorted flat list of
view codes the role's held `ACTIVE` mutation permissions need and the role lacks (`[]` when it
complies). It is computed for the roles on the returned page only, so pagination is unaffected.
Activating a role that violates the rule stays allowed; the field is the signal. Memberships carry
no such field: operators find violating memberships (direct overrides) and platform roles, which no
API lists, with [the operator view-gap report](../operations/permission-view-gap-report.md).

### Role Assignments

Base path: `/api/v1/tenant/role-assignments`. List filters: `user_id`, `role_id`,
`branch_id`, `scope_type`, `status`, `page`, `size`.

| Method | Path               | Summary                 | Permission             | Shape    |
|--------|--------------------|-------------------------|------------------------|----------|
| GET    | `/`                | Search role assignments | `role_assignment.view` | page     |
| GET    | `/{assignment_id}` | Get role assignment     | `role_assignment.view` | item     |
| POST   | `/`                | Assign role to user     | `user.assign_role` + `role_assignment.view` | mutation |
| DELETE | `/{assignment_id}` | Revoke role assignment  | `user.revoke_role` + `role_assignment.view` | mutation |

**Self-assignment (#342, ADR 0044).** When `user_id` is the caller, `POST /` also needs
`user.assign_self` held tenant-wide, checked right after its own permission and before any lookup.
Only the seeded administrator roles hold it (every tenant's `TENANT_ADMIN`, the bootstrap
`local-admin` and `PLATFORM_SUPER_ADMIN`), and no role can be granted it through the API. Anyone
else is refused `403 forbidden` with detail `Missing permission: user.assign_self.`, even for an
assignment they already hold; assigning someone else is unchanged.

Reads are target-aware (ADR 0030, decision 5) and carry no coarse `@PreAuthorize` gate. Rows with
`scope_type = BRANCH` need a tenant-wide `role_assignment.view` **or** that permission on the
row's branch; `TENANT`-scope rows need the tenant-wide view.

- `GET /{assignment_id}`: a tenant-wide holder gets `404` for an unknown id; a branch-scoped holder
  gets `403` for a row on another branch, for a `TENANT`-scope row and for an unknown id alike; no
  grant: `403`.
- `GET /`: a tenant-wide holder lists every row. A branch-scoped holder lists only `BRANCH`-scope
  rows on the branches it holds the view on, restricted in the query so totals are exact; an
  explicit `branch_id` outside that set is `403`. `scope_type` is matched exactly like every
  enum-like filter, so for such a holder any value other than `BRANCH` (`TENANT`, `tenant`, an
  unknown value) is an empty page. No grant: `403`.
- A grant scoped to a branch counts only while the branch is `ACTIVE` (issue #242): the rows on a
  suspended or closed branch are visible to a tenant-wide holder only. To a branch-scoped holder
  they are absent from the list and `403` by id or by `branch_id`, and the revoke below treats
  them as rows it may not touch.

- `POST /`: the permission is checked before the user, role or branch is looked up. A role that is
  not `ACTIVE` (`DISABLED` or `ARCHIVED`) is `422 invalid_operation` when the assignment would be
  created: it grants nothing, but would start to once it was re-enabled. This matches the
  invitation path. Repeating an assignment that already exists returns it, whatever the role's
  status, so the call stays idempotent. The role row is locked before its status is read (the
  invitation's role check does the same), so an archive that runs at the same time either counts
  this assignment and is refused, or commits first and this call is refused (ADR 0035).

**Revoke is an authorised combined lookup.** `DELETE /{assignment_id}` takes only the assignment
id, and the permission check depends on the assignment's scope, so the service resolves that scope
itself: it first works out, from the caller's grants alone, where the caller may revoke (the
mutation `user.revoke_role` **and** `role_assignment.view`, tenant-wide or per branch; `403` naming
the first code held nowhere), then reads the row, which is never returned to the caller, and
revokes only a row the caller may touch: a `BRANCH`-scope row on a branch where it holds both, or
any row for a tenant-wide holder. Consequences:

- A **tenant-wide** holder gets `404` for an unknown id.
- A **branch-scoped** holder gets the **same** `403` (`Missing permission: user.revoke_role.`,
  same status, same body apart from the per-request `request_id` and the echoed `instance` path)
  for an unknown id, for a row on a branch it may not act on and for a `TENANT`-scope row, so the
  response is no existence oracle.
- A caller with **no grant at all** gets `403` naming the first missing code, whatever id it asks
  for.
- A branch-scoped revoker holding both codes at its own branch revokes a row there and gets the
  gated detail back (`role_assignment.view` at that branch), as before.

Assign role request and response:

```json
{
  "user_id": "66666666-6666-7666-8666-666666666666",
  "role_id": "55555555-5555-7555-8555-555555555555",
  "scope_type": "TENANT",
  "branch_id": null
}
```

```json
{
  "id": "99999999-9999-7999-8999-999999999999",
  "user_id": "66666666-6666-7666-8666-666666666666",
  "role_id": "55555555-5555-7555-8555-555555555555",
  "branch_id": null,
  "scope_type": "TENANT",
  "status": "ACTIVE"
}
```

`branch_id` is required when `scope_type` is `BRANCH` and is checked together with the other body
fields (#207). A `BRANCH` assignment without one is `400 validation_failed`, with the violation
attributed to `branch_id`, and nothing is written (it used to be a `500`):

```json
{
  "type": "urn:finaxis:problem:validation_failed",
  "title": "Bad Request",
  "status": 400,
  "detail": "One or more request fields are invalid.",
  "instance": "/api/v1/tenant/role-assignments",
  "code": "validation_failed",
  "request_id": "019f7d47-2c3e-7a1b-9d64-5e0f8b7a31c2",
  "violations": [
    {
      "field": "branch_id",
      "code": "BranchScopeRequiresBranch",
      "message": "A branch is required when the scope type is BRANCH."
    }
  ]
}
```

The application layer enforces the same rule for a caller that skipped body validation, with the
same `400 validation_failed` code. A `TENANT` assignment that names a `branch_id` is not a body
violation: the application layer refuses it as `422 invalid_operation`, as before. The invite
request's `role_assignments[]` entries (see [Tenant Users](#tenant-users)) follow the same two
rules: a `BRANCH` entry without a `branch_id` is `400 validation_failed`, attributed to
`role_assignments[n].branch_id`, and a `TENANT` entry that names a `branch_id` is
`422 invalid_operation`, nothing being created in either case.

### Permissions

Base path: `/api/v1/tenant/permissions`. List filters: `q`, `risk_level`, `status`,
`sort_by`, `sort_dir`, `page`, `size`.

| Method | Path               | Summary                        | Permission        | Shape |
|--------|--------------------|--------------------------------|-------------------|-------|
| GET    | `/`                | Search permission catalogue    | `permission.view` | page  |
| GET    | `/{permission_id}` | Get permission catalogue entry | `permission.view` | item  |

Permission response:

```json
{
  "id": "aaaaaaaa-aaaa-7aaa-8aaa-aaaaaaaaaaaa",
  "permission_code": "tenant.view",
  "permission_name": "View Tenant",
  "module_code": "tenant",
  "description": "View active tenant metadata.",
  "risk_level": "LOW",
  "status": "ACTIVE",
  "kind": "VIEW",
  "grant_scope": "TENANT",
  "required_view_permissions": [],
  "created_at": "2026-07-25T08:00:00Z",
  "updated_at": "2026-07-25T08:00:00Z"
}
```

`module_code` is one of `accounting`, `audit`, `branch`, `iam`, `settings` or `tenant` (the codes
seeded by `V2`, `V5` and the later permission migrations); there is no `lifecycle` module code.

Catalogue metadata (ADR 0030, `V22`), on both the list items and the detail, with the same
fields:

- `kind`: `VIEW` (a read), `MUTATION` (changes state) or `CONTEXT` (gates the caller's own session
  context or a platform-only setting; requires nothing).
- `grant_scope`: `TENANT` (evaluated in a tenant organisation) or `PLATFORM` (only ever evaluated
  in the PLATFORM organisation, so a tenant role holding it gains nothing).
- `required_view_permissions`: the codes of the view permissions a `MUTATION` implies, sorted
  (`user.invite` has two: `membership.view` and `user.view`). Always present; empty for a `VIEW`
  or `CONTEXT` code.

```json
{
  "permission_code": "user.invite",
  "kind": "MUTATION",
  "grant_scope": "TENANT",
  "required_view_permissions": ["membership.view", "user.view"]
}
```

Paging, sorting and the filters are unchanged: the pairings are read for the page's rows in one
extra bounded lookup. See
[the authorization model](../security/authorization-model.md#catalogue-metadata).

### Audit Events

Base path: `/api/v1/tenant/audit-events`. List filters: `entity_type`, `entity_id`,
`actor_id`, `subject_user_id`, `action`, `action_prefix`, `occurred_from`, `occurred_to`, `outcome`,
`severity`, `min_severity`, `branch_id`, `q`, `actor_type`, `actor_subject`, `sort_dir`, `page`,
`size`.

| Method | Path          | Summary                    | Permission   | Shape |
|--------|---------------|----------------------------|--------------|-------|
| GET    | `/`           | Search tenant audit events | `audit.view` | page  |
| GET    | `/{event_id}` | Get tenant audit event     | `audit.view` | item  |
| GET    | `/export`     | Export audit events as CSV | `audit.export` (and `audit.view`) | file  |

#### Audit search filters

Every filter is optional, filters combine with AND, and every search stays inside one
organisation's log (the caller's active tenant, or the organisation the platform route names)
and is paginated (#183):

- `action`: the action, exactly (`branch.update`).
- `action_prefix`: a literal prefix of the action, 2 to 64 characters (`branch.`); `%` and `_`
  match themselves. This is the event type filter: `event_type` is the action. Every membership
  revocation after the cut-over of ADR 0031 is `action_prefix=membership.revoke&outcome=SUCCESS`:
  it matches `membership.revoke`, `membership.revoke_pending` and `membership.revoke_suspended`,
  and not the cascade row `membership.assignments_revoked`. Before the cut-over the same search
  also matches the old service `membership.revoke` row, which has no `from` or `to` in its metadata.
- `outcome`: `SUCCESS`, `FAILURE` or `DENIED`, exactly.
- `severity`: `INFO`, `LOW`, `MEDIUM`, `HIGH` or `CRITICAL`, exactly.
- `min_severity`: that severity or above, in the order `INFO` < `LOW` < `MEDIUM` < `HIGH` <
  `CRITICAL`. Not together with `severity`.
- `branch_id`: the branch the row was recorded against (a UUID).
- `q`: case-insensitive text, 3 to 64 characters, anywhere in the action, the entity type or the
  reason; `%` and `_` match themselves.
- `actor_type`: `USER` (a person) or `SYSTEM` (a job, a listener or the bootstrap).
- `actor_subject`: the identity-provider subject (`actor_external_subject`), exactly, 1 to 255
  characters. **Tenant route only.**
- `subject_user_id`: the user the events are **about**, a UUID, exactly (#186). It is the user
  whose account, membership, branch assignment or role assignment the row changed, and it is
  never the administrator who made the change: `actor_id` answers "who did it", this answers
  "who is it about". One query, `subject_user_id=<user>`, returns the rows about that user across
  the tenant's log, one row per transition. It is accepted on the tenant route and on both
  platform routes, because it reveals no withheld field. **Cut-over:** a row written before
  `V29` has no subject and is not backfilled, so this filter does not find it; ADR 0031 lists the
  older keys those rows can still be found by. A tenant log holds the tenant's rows only: the
  platform user lifecycle rows (`user_account.suspend`, `.reactivate`, `.start_deactivation`,
  `.complete_deactivation`) are written under the reserved PLATFORM organisation, so they are
  found on the platform log, not here; the onboarding rows (`.submit`, `.start_idp_provisioning`,
  `.invite`, `.activate`) are tenant rows.
- `sort_dir`: `DESC` (default, newest first) or `ASC`, on `occurred_at`, then the id.

`outcome`, `severity`, `min_severity`, `actor_type` and `sort_dir` are case-insensitive; the
upper-case form is canonical and is the enum the OpenAPI document publishes.

- **`q` is bounded.** It needs `occurred_from`, at most 31 days before `occurred_to` (or now, when
  `occurred_to` is absent): the substring match has no index, so the window is what bounds its cost.
- **400, never 500.** A value outside its set or its length bounds, `severity` together with
  `min_severity`, `q` without a window of at most 31 days, a malformed `branch_id` or
  `subject_user_id`, or `actor_subject` on a platform route answers `400 invalid_parameter` with
  one violation naming the parameter. The message never repeats the rejected value.
- **No side channel to withheld fields.** There is no filter over `before_json`, `after_json`,
  `metadata_json`, `user_agent` or `ip_address`, and the platform searches refuse `actor_subject`
  because they withhold `actor_external_subject`.
- `branch_id` only narrows: `audit.view` is checked tenant-wide, as before, and the filter adds no
  way to see rows the caller could not already read. A row's `branch_id` is the branch the event is
  about, never the branch the caller has selected: a branch's own events, its assignments and the
  branch-scoped role assignments name that branch, and tenant-wide events carry none. Rows written
  before #186 may carry the selected branch, and are not rewritten
  (`docs/architecture/audit-logging.md`).
- **Behaviour change:** the audit searches used to ignore `sort_dir`; a value other than `ASC` or
  `DESC` is now a 400. `action` stays an exact match.

#### Audit export (CSV)

`GET /api/v1/tenant/audit-events/export` streams the tenant audit log as CSV (#167, [ADR
0039](../adr/0039-global-search-and-audit-export.md)). It is for taking a bounded slice of the log
out of the system, so it is bounded on every side and it is **audited**.

- **Filters.** Every filter of the search above, with the same meaning (it is the same code), and
  no `page` or `size`: `entity_type`, `entity_id`, `actor_id`, `subject_user_id`, `action`,
  `action_prefix`, `occurred_from`, `occurred_to`, `outcome`, `severity`, `min_severity`,
  `branch_id`, `q`, `actor_type`, `actor_subject`, `sort_dir`.
- **`occurred_from` is required** (`400 invalid_parameter`, violation on `occurred_from`), and the
  window from `occurred_from` to `occurred_to` (to the request instant when absent, and a later
  value is clamped to it too, so the end is fixed for the whole export and never in the future) is
  **at most 31 days**; `occurred_from` after the end is the same `400`.
- **Cap: 10,000 rows, refused, never truncated.** When more than 10,000 events match, the answer
  is `400` with problem code `audit.export_too_large` (its message says to narrow the window or add
  filters, and gives no count), before any byte of the file is sent. Exactly 10,000 exports in full.
  A matching row that appears after that count and pushes the export past 10,000 aborts the transfer
  (an incomplete response, and a `FAILURE` `audit.export` audit row) rather than ending a short file
  cleanly.
- **Permission.** `audit.export` **and** its view `audit.view` (ADR 0030): a caller missing one
  gets `403` `forbidden` naming the first missing code, `Missing permission: audit.export.`, then
  `Missing permission: audit.view.`. The check runs **before** the filter is validated, so an
  unauthorised caller gets the `403` even for a request that is also invalid. (A value Spring cannot
  bind at all, such as a malformed UUID or timestamp, is a `400` before the handler runs, as on
  every route.) The route carries no coarse `@PreAuthorize`, so the refusal always names the code.
  The seeded `TENANT_AUDITOR` holds `audit.view` and **cannot export** until an administrator
  grants `audit.export`.
- **Response.** `200`, `Content-Type: text/csv; charset=UTF-8`, `Content-Disposition: attachment;
  filename="audit-events-<dd-MM-yyyy>.csv"` (the request's UTC date) and `Cache-Control:
  no-store`. RFC 4180: a header row, then one row per event, records ended by CRLF, no byte-order
  mark, streamed in keyset batches of 1,000 rows.
- **Columns, in this order.** `occurred_at`, `action`, `outcome`, `severity`, `actor_type`,
  `actor_user_id`, `branch_id`, `subject_user_id`, `entity_type`, `entity_id`, `request_id`. A
  missing id or request id is an empty cell. `occurred_at` is the same ISO-8601 UTC instant the
  JSON API's `occurred_at` carries (`2026-07-25T08:12:00Z`, with fractional seconds when the event
  has them). **Never exported:** the address, user agent, actor subject, the before, after and
  metadata JSON, the reason, the correlation id and the event id.
- **Formula injection.** A cell whose first character is `=`, `+`, `-`, `@`, TAB or CR is prefixed
  with a single quote (`'`), so a spreadsheet shows it as text. This is a lossy change: a
  programmatic consumer must strip one leading `'` from such a cell. `request_id` is the practical
  vector, since a caller can choose it. A cell with a comma, a double quote, CR or LF is wrapped in
  double quotes with inner quotes doubled.
- **A stream that fails.** Once the first bytes are sent the status is `200` and cannot change, so a
  failure after that (a read error, a lost database connection, or the two-minute request timeout)
  **aborts the transfer** and no problem document is appended to the CSV. On the embedded Tomcat
  the tests run against, the client sees an incomplete transfer (a premature end of the chunked
  body, for example an `IOException` in `java.net.http`), never a complete-looking file. That is
  what the server does, not a guarantee of every path: an intermediary that buffers the response (a
  proxy or a CDN) may behave differently. There is **no trailer or checksum in v1**, so a client
  that needs integrity must treat a transfer that did not end cleanly as a failed export, and may
  compare the data rows with the `row_count` of the `audit.export` row (which records the rows
  written, `FAILURE` on an abort). A refusal (`400`, `403`, `429`) is always a real status, because
  the checks and the count run before the first byte.
- **One audit row per request.** Action `audit.export`, resource type `AUDIT_EVENT`, no resource id.
  `SUCCESS` (severity `MEDIUM`) when the last row has been written, `FAILURE` (`HIGH`) for an
  aborted stream or the too-large refusal. Its metadata is `{ filters, row_count }` plus
  `error_class` (a simple class name, never a message) on an aborted stream; `filters` holds the
  parameters the caller sent, as sent, except `q` and `actor_subject`, which are stored as
  `[redacted]`. It never holds a cell or an event id. A `403` writes only the usual
  `api.access_denied` row, and a `400` for a bad filter writes none. The row is written after the
  stream, so it is not in the file it describes; find it with `action=audit.export`.
- **Rate limit.** Its own `tenant-export` policy, 5 a minute per user and tenant by default
  (`FINAXIS_RATE_LIMIT_TENANT_EXPORT_*`), not the 600-a-minute `tenant-read`.
- **Logs.** The HTTP access log records this route's query string as `query="[redacted]"`, as it
  does for the global search, because `q` may be an email address and `actor_subject` is an
  identity subject.

| Status | Code                     | When                                                          |
|--------|--------------------------|---------------------------------------------------------------|
| 200    |                          | The CSV                                                       |
| 400    | `invalid_parameter`      | `occurred_from` missing, after the end or over 31 days back; a bad filter value |
| 400    | `audit.export_too_large` | More than 10,000 events match                                 |
| 401    |                          | Unauthenticated                                               |
| 403    | `forbidden`              | `audit.export` or `audit.view` missing (the first is named)    |
| 429    | `rate_limit_exceeded`    | Over the `tenant-export` limit                                |

#### Configuration change log

`GET /api/v1/tenant/configuration-changes` lists the configuration changes of the active tenant
(#504, [ADR 0060](../adr/0060-regulatory-packs-and-market-policy.md) decision 9), newest first,
one row per changed column. It is a separate log from `audit_event`: a row holds the old and new
value of the column, so the audit search and export never carry one. Requires
`config_change.view` (`MEDIUM`, granted to the administrators only); the service checks it
against the database, so a refusal is a 403 naming the code (`Missing permission:
config_change.view.`).

- **Filters** (all optional, combined with AND): `occurred_from` (inclusive), `occurred_to`
  (exclusive), `entity_type` (an identifier of 1 to 128 characters, such as `POSTING_RULE`),
  `entity_id`, `actor_id` (the user who made the change). `occurred_to` before `occurred_from` is
  a 400 on `occurred_to`; an `entity_type` that is not an identifier is a 400 on `entity_type`.
- **Paging:** `page` (zero-based, default `0`) and `size` (default `25`, 1 to 100), as the other
  lists. The response is `items` plus `page` metadata with `total_items`.
- **Item fields:** `id`, `occurred_at`, `actor_type` (`USER` or `SYSTEM`), `actor_user_id`,
  `approved_by` (set on a change written by an approval, equal to the approving user), `branch_id`,
  `module`, `entity_type`, `entity_id`, `table_affected`, `column_affected` (a physical column
  name; a rule's leg set is `legs`), `change_kind` (`ADD`, `MODIFY` or `DELETE`), `old_value_json`
  and `new_value_json` (JSON text of each side; `null` where the kind has no such side),
  `value_masked` and `request_id`.
- **Masking.** A catalogue-sensitive value is served as the mask `"***REDACTED***"` on every
  side that is present, with `value_masked` set to `true`. Other configuration text (account and
  rule names, narratives) is served in clear to the administrators who can read the log.
- **Scope.** Only the caller's organisation is searched; another tenant's changes never appear.
  Rows written for the `PLATFORM` organisation are not served by this route.

| Status | Code                     | When                                                          |
|--------|--------------------------|---------------------------------------------------------------|
| 200    |                          | The page of changes, newest first                             |
| 400    | `validation_failed`      | `page` below 0, `size` outside 1-100, `occurred_to` before `occurred_from` (on `occurred_to`), or an `entity_type` that is not an identifier (on `entity_type`); the `violations` name the field |
| 401    |                          | Unauthenticated                                               |
| 403    | `forbidden`              | `config_change.view` missing (named in the detail)            |
| 403    | `tenant_context_required`| A platform active context, even one that holds `config_change.view`; the route is tenant-only |

#### Platform audit events

Platform operators read audit logs through `/api/v1/platform/**`; the tenant routes above stay
tenant-only and answer a platform context with 403. Both platform search routes accept the same
filters and `page`/`size` bounds (`size` 1-100) as the tenant search, except `actor_subject`
(a 400 there), and return the same page and item shapes; the detail route returns the audit event
shape below.

| Method | Path                                                | Permission   | Shape |
|--------|-----------------------------------------------------|--------------|-------|
| GET    | `/api/v1/platform/audit-events`                     | `audit.view` | page  |
| GET    | `/api/v1/platform/audit-events/{event_id}`          | `audit.view` | item  |
| GET    | `/api/v1/platform/tenants/{tenant_id}/audit-events` | `audit.view` | page  |

`audit.view` is checked in the reserved **platform** organisation (held by `PLATFORM_SUPER_ADMIN`
and `PLATFORM_SUPPORT`), not in the tenant. The platform log holds the rows written for platform
actions (for example platform user lifecycle changes); a tenant's log also holds the rows platform
operators wrote against it. A tenant user (or a platform user without the permission) gets 403.
`/platform/audit-events/{event_id}` answers 404 for any event outside the platform log, and an
unknown `tenant_id` yields an empty page. Platform reads fall under the `platform-read` rate-limit
policy.

#### Audit event shape

A search item and a detail response carry **the same fields under the same names** (#187), so
a client can render a page row and a detail view from one type. Example (the tenant approval:
the FSM transition `ACTIVATE` on the organisation, written by a platform checker):

```json
{
  "id": "bbbbbbbb-bbbb-7bbb-8bbb-bbbbbbbbbbbb",
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "occurred_at": "2026-07-25T08:12:00Z",
  "actor_type": "USER",
  "actor_id": "44444444-4444-7444-8444-444444444444",
  "actor_user_id": "44444444-4444-7444-8444-444444444444",
  "subject_user_id": null,
  "actor_external_subject": "6f1c2a9e-0d4b-4c3e-9a51-2b7d8e4f1a03",
  "branch_id": null,
  "event_type": "organisation.activate",
  "action": "organisation.activate",
  "resource_type": "ORGANISATION",
  "resource_id": "11111111-1111-7111-8111-111111111111",
  "entity_type": "ORGANISATION",
  "entity_id": "11111111-1111-7111-8111-111111111111",
  "outcome": "SUCCESS",
  "severity": "INFO",
  "reason": "Approved for onboarding.",
  "ip_address": null,
  "user_agent": "curl/8.0",
  "correlation_id": "019f7d42-8db9-7ef7-9f5e-53211981bb54",
  "request_id": "019f7d42-8db9-7ef7-9f5e-53211981bb54",
  "before_json": null,
  "after_json": null,
  "metadata_json": "{\"to\": \"ACTIVE\", \"from\": \"PENDING_APPROVAL\"}"
}
```

- **`event_type`** is the domain event name of the row: its `action`. A lifecycle transition is
  `<aggregate>.<transition>` in lower case (`organisation.activate`, `branch.suspend`); any other
  audited operation uses its own action (`user.invite`, `settings.update`, `journal.approve`).
  Rows written before this release carry the resource type (the `entity_type` value) here
  instead; they are not rewritten. **Behaviour change:** `event_type` used to repeat
  `entity_type` on every row.
- **Deprecated aliases.** `resource_type`, `resource_id` and `actor_id` are kept so existing
  clients keep working, and always hold the same value as `entity_type`, `entity_id` (as a string)
  and `actor_user_id`. Read the canonical names in new code; the aliases are marked deprecated in
  the OpenAPI document and may be dropped by a later API version. The search filters keep their
  names (`entity_type`, `entity_id`, `actor_id`); `actor_id` filters on `actor_user_id`.
- **`entity_id` holds UUIDs only.** A resource id that is not a UUID (a tenant-setting audit row
  is keyed by the setting key, for example) is not stored, so such a row reads `null` in both
  `entity_id` and `resource_id`; its `entity_type`, `action` and `before_json`/`after_json` still
  identify it. There is no text column for it and none is planned in this change.
- **`subject_user_id`** is the user the row is about (#186), a UUID, or `null` for an event about
  no user (an organisation, a branch, a tenant setting) and for a row written before `V29`, which
  is not backfilled. It is the same on the tenant and the platform routes, because a user id is
  not a withheld field (as `actor_user_id` is not). Subject and actor are different questions: an
  administrator who revokes a membership is the `actor_user_id` of that row, and the member is its
  `subject_user_id`; the actor-only search (`actor_id`) finds the first and the subject search finds
  the second.
- `actor_user_id` (and `actor_id`) is `null` when a system process acted (`actor_type`
  `SYSTEM`). `ip_address` is the client address of the request that wrote the row (personal
  data, #185): the direct peer, or the `X-Forwarded-For` client only when the peer is a configured
  trusted proxy (`finaxis.security.client-ip.trusted-proxies`, empty by default). IPv4 dotted
  quad or RFC 5952 IPv6, at most 39 characters; `null` for rows written outside an HTTP request
  and for rows written before #185. `user_agent` is stored as sent, silently cut to 512
  characters; it never fails the request.
- `before_json`, `after_json` and `metadata_json` are JSON documents as strings, after redaction.
- The tenant search (`/api/v1/tenant/audit-events`) and both platform searches return this shape
  in `items`; `GET .../{event_id}` returns it as the body.
- **Withheld on the platform pages (owner decision).** In the items of both platform searches
  (`/api/v1/platform/audit-events` and `/api/v1/platform/tenants/{tenant_id}/audit-events`),
  `before_json`, `after_json`, `metadata_json`, `user_agent`, `ip_address` and
  `actor_external_subject` are always `null`, even when the row holds values, until the owner
  decides otherwise. The keys stay, so the shape is the same. Every other field, including
  `organisation_id`, `request_id` and `correlation_id`, is returned. The tenant routes return all
  fields. `GET /api/v1/platform/audit-events/{event_id}` (the platform's own log only) is
  unchanged and returns all fields, as it did before.

### Business Date

Base path: `/api/v1/tenant/business-date`.

| Method | Path            | Summary                    | Permission              | Shape    |
|--------|-----------------|----------------------------|-------------------------|----------|
| GET    | `/`             | Get current business date  | `business_date.view`    | item     |
| GET    | `/history`      | List business date history | `business_date.view`    | page     |
| GET    | `/cob/readiness` | Get close-of-business readiness | `cob.start` + `business_date.view` | item |
| POST   | `/advance`      | Advance business date      | `business_date.advance` + `business_date.view` | mutation |
| POST   | `/cob/start`    | Start close of business    | `cob.start` + `business_date.view` | mutation |
| POST   | `/cob/complete` | Complete close of business | `cob.complete` + `business_date.view` | mutation |
| POST   | `/reopen`       | Reopen business date       | `business_date.reopen` + `business_date.view` | mutation |
| GET    | `/overrides`    | List overrides of unsettled days | `business_date.view` | page |
| GET    | `/overrides/{override_id}` | Read one | `business_date.view` | item |
| POST   | `/overrides` `{reason, new_business_date?}` | Ask to end the open day although a check fails; `new_business_date` when it is to move further than the next day | `cob.start` + `business_date.view` | mutation |
| POST   | `/overrides/{override_id}/approve` | Authorise it | `business_date.override`; not who asked, unless `require_maker_checker_for_end_of_day_overrides` is off | mutation |
| POST   | `/overrides/{override_id}/reject` `{reason}` | Refuse it | `business_date.override`; not who asked | mutation |
| POST   | `/overrides/{override_id}/withdraw` | Take it back | `cob.start`; who asked | mutation |

Every mutation on this base path takes a row lock that postings in flight for the tenant may be
holding, so each can return `409` with `lifecycle.business_date_lock_timeout` when it cannot acquire
it within the configured bound. That is retryable and is not the same as the plain `conflict` an
optimistic-lock clash produces. See
[business date and COB status](../operations/business-date.md).

Close-of-business readiness (#168, [ADR 0038](../adr/0038-cob-readiness-and-approval-counts.md)):
`GET /cob/readiness` reports whether the tenant is ready to start close-of-business. It is one
object, so it is not paginated, and a snapshot read without a lock. **`cob/start` and `advance` read
the same checks again under the business date's lock and are refused while a `BLOCKING` one fails**
(#582, ADR 0067 M14): `409 lifecycle.end_of_day_blocked`, whose detail names the checks, unless an
authorised override of the day covers every failure. `cob/complete` checks nothing more. `ready` is
`true` when no `BLOCKING` check failed. A `BLOCKING` check can `FAIL`, an `ADVISORY` check can only
`WARN`, and a check that finds nothing is `PASS`. `count` is present on the three accounting checks
(`0` when they pass) and omitted on the two lifecycle checks. It needs `cob.start` and the
`business_date.view` it implies (a missing code is the named 403), tenant-wide. A tenant with no
accounting data, no fiscal calendar and no approved GL account is `ready` with every check `PASS`:
the calendar check below is not applicable to it.

```json
{
  "business_date": "25-07-2026",
  "status": "OPEN",
  "ready": false,
  "checks": [
    {"code": "business_date_open", "severity": "BLOCKING", "status": "PASS",
     "detail": "The business date is OPEN."},
    {"code": "organisation_active", "severity": "BLOCKING", "status": "PASS",
     "detail": "The organisation is ACTIVE."},
    {"code": "manual_journals_pending_approval", "severity": "BLOCKING", "status": "FAIL",
     "detail": "2 manual journal(s) await approval; decide them before closing.", "count": 2},
    {"code": "manual_journals_draft", "severity": "ADVISORY", "status": "WARN",
     "detail": "1 draft manual journal(s) are not yet submitted.", "count": 1},
    {"code": "reconciliation_breaks", "severity": "ADVISORY", "status": "PASS",
     "detail": "No control account's latest reconciliation run is a break.", "count": 0},
    {"code": "reconciliation_tolerance_matches", "severity": "ADVISORY", "status": "PASS",
     "detail": "No control account's latest reconciliation run passed on a tolerance.",
     "count": 0},
    {"code": "next_business_date_period_open", "severity": "BLOCKING", "status": "PASS",
     "detail": "Accounting is not in use; the next business date's period is not checked."}
  ]
}
```

`reconciliation_breaks` counts a control account when its **latest run in any one scope** (the whole
tenant, or one branch) is a `BREAK`; a break a later run of the same scope superseded, or a resolved
one, does not count, and a run of another scope does not supersede it (#362). An account counts
once.
`reconciliation_tolerance_matches` counts a control account whose latest run in any scope is a
`MATCHED` whose two balances differ, which can only be because the deployment's configured tolerance
covered the difference (#362); it is advice that a non-zero difference is being accepted, and never
blocks. `next_business_date_period_open` (#363) is `BLOCKING`. For a tenant that **has a fiscal
calendar** (at least one fiscal year) or **an approved chart of accounts** (an `ACTIVE` or
`INACTIVE` GL account, #437; without a year, no period covers the date) it fails unless an `OPEN`
fiscal period covers the day after the business date (the detail says whether no period covers it,
it is not yet opened, or it is closed), because advancing onto a day nothing can post on leaves
every current-dated posting refused; the scheduled advance holds back on it too. For a tenant with
**no fiscal year and no approved GL account** it is not applicable and `PASS`es with a detail
saying accounting is not in use: such a tenant has not adopted accounting and is not protected
until it has.

Payments adds its own checks (#582), all `PASS` for a tenant without tills, settlement accounts or
check-off: `tills_closed`, `vaults_closed`, `till_variances_decided`, `till_cash_returned`,
`cash_transfers_decided`, `payout_batches_decided`, `checkoff_credited`, `statements_imported`,
`suspense_resolved`, `reconciliation_resolved` and `receipts_cleared` (`BLOCKING`), and
`floats_within_limits` (`ADVISORY`). A missing statement, and unidentified money or a statement
difference past its last day, passes once its reason is carried forward (below). There is
deliberately no check for pending posting requests (none is ever committed `PENDING`) and none for
background jobs or the audit stream (no signal).

Advance request and response:

```json
{
  "new_business_date": "26-07-2026",
  "reason": "Start next operating day."
}
```

```json
{
  "organisation_id": "11111111-1111-7111-8111-111111111111",
  "previous_business_date": "25-07-2026",
  "new_business_date": "26-07-2026"
}
```

**An override** (#582) is for the open day and for the checks that fail when it is asked
(`failed_checks`); one that fails later is not covered. It is `PENDING`, then `APPROVED`, `REJECTED`
or `WITHDRAWN`, and `USED` once a day ended under it. Whoever authorised it may not end the day
under it, unless the tenant's switch is off. A mutation answers without the reasons.

| Status | Code | When |
| --- | --- | --- |
| `403` | `lifecycle.end_of_day_operator_authorised` | Who ends the day authorised the override |
| `403` | `lifecycle.end_of_day_override_self_decision`, `lifecycle.end_of_day_override_not_requester` | The caller asked for it, or did not |
| `409` | `lifecycle.end_of_day_blocked` | A blocking check fails and no authorised override covers it |
| `409` | `lifecycle.end_of_day_nothing_to_override` | No blocking check fails |
| `409` | `lifecycle.end_of_day_override_open` | A request waits for the day, or one already covers what fails |
| `409` | `lifecycle.end_of_day_override_not_pending`, `lifecycle.end_of_day_override_stale` | It was decided, or its day is over |

### What stays open over the end of a day (#582)

| Method and path | Permission | Answer |
| --- | --- | --- |
| `GET /api/v1/day-end-carry-forwards?business_date&page&size` | `statement.view` | `200` page, newest first |
| `POST /api/v1/day-end-carry-forwards` | `day_end.carry_forward` | `201` |

The body names exactly one of `settlement_account_id` (its statement is missing), `suspense_item_id`
and `reconciliation_exception_id`, with a `reason` of 1 to 500 characters. It holds for the open
business day only, so what is still open the next day is explained again.

| Status | Code | When |
| --- | --- | --- |
| `404` | `not_found` | Nothing has the id in the tenant |
| `409` | `payments.carry_forward_not_needed` | It does not stop the day, or its reason was given already |
| `409` | `payments.business_day_not_open` | The day is not open |
| `422` | `payments.carry_forward_subject_invalid` | None or more than one is named |

### Accounting Approvals

Everything accounting asks a second person to approve, in one list (ADR 0038, amended). A decision
is still taken on the record's own route.

| Method | Path | Summary | Permission | Shape |
| --- | --- | --- | --- | --- |
| GET | `/api/v1/accounting/approvals` | What awaits the caller's approval, oldest submission first (`type`, `page`, `size`) | any approve code below | offset page |
| GET | `/api/v1/accounting/approvals/pending-count` | How many, in all and by type | any approve code below | item |

```json
{
  "type": "MANUAL_JOURNAL",
  "record_id": "019a0000-0000-7000-8000-000000000001",
  "parent_record_id": null,
  "label": "Rent accrual December",
  "submitted_by": { "id": "019a0000-0000-7000-8000-000000000002", "display_name": "Asha M." },
  "submitted_at": "2026-12-22T09:14:03Z",
  "branch_id": null
}
```

```json
{ "total": 7, "by_type": { "MANUAL_JOURNAL": 5, "EXCHANGE_RATE": 2, "GL_ACCOUNT": 0 } }
```

| `type` | Permission | `label` |
| --- | --- | --- |
| `GL_ACCOUNT` | `gl_account.approve` | code and name |
| `MANUAL_JOURNAL` | `journal.approve` | title |
| `FISCAL_PERIOD_CLOSE` | `fiscal_period.close` | year code and period name |
| `POSTING_RULE_VERSION` | `posting_rule.approve` | rule code and version |
| `EXCHANGE_RATE` | `exchange_rate.approve` | currency, rate type and date |
| `EXCHANGE_RATE_TOLERANCE` | `exchange_rate_tolerance.approve` | currency, or `Default` |
| `ACCOUNT_MAPPING_SET` | `account_mapping.approve` | code and name |
| `OPENING_BALANCE` | `opening_balance.approve` | opening date |
| `CHART_TEMPLATE_ADOPTION` | `chart_template.approve` | template code and version |
| `SURPLUS_APPROPRIATION` | `appropriation.approve` | year end |
| `BALANCE_WATCH_THRESHOLD` | `balance_watch_threshold.approve` | `Suspense` or `Clearing` |

- A type the caller may not approve (tenant-wide, with the views its code implies) is absent from
  the list and from `by_type`; one the caller may approve with nothing waiting is `0`. Holding none
  of them, or asking for a `type` one may not approve, is the named `403`.
- **The caller's own work is left out**: what they made or last submitted.
- `parent_record_id` is the record whose page shows this one: the fiscal period of a
  `FISCAL_PERIOD_CLOSE`, the rule of a `POSTING_RULE_VERSION`, and `null` for the other types.
- A `label` is never built from an amount, and a date in one is `dd-MM-yyyy`. `submitted_by` is `null` for
  someone outside the tenant. `branch_id` is a manual journal's branch, and `null` otherwise.
- The count is the list's total, and an **upper bound**: an authority limit, a journal of another
  branch, or having approved the exchange-rate tolerance being replaced can still refuse the approval
  itself.
- An unknown `type`, a negative `page` or a `size` outside `1..100` is `400`.

### Approval Counts

Two small reads for an approvals badge (#169, [ADR 0038](../adr/0038-cob-readiness-and-approval-counts.md)).
They are **not an inbox**: one bounded count per resource, no list, no item ids, and no new
permission code. Accounting has [its own list and counts](#accounting-approvals). Each is one object,
so neither is paginated; list the resource itself (for example
`GET /api/v1/branches?status=PENDING_APPROVAL`) for the items.

| Method | Path                                    | Summary                          | Permission                  | Shape |
|--------|-----------------------------------------|----------------------------------|-----------------------------|-------|
| GET    | `/api/v1/tenant/approvals/pending-count`   | Count pending memberships and branches | `user.approve` and/or `branch.approve` | item |
| GET    | `/api/v1/platform/approvals/pending-count` | Count pending tenants            | `tenant.approve` (platform) | item  |

```json
{ "memberships": 3, "branches": 1 }
```

```json
{ "tenants": 2 }
```

- `memberships` is present for a caller holding `user.approve` (and the `membership.view` it
  implies); `branches` for a caller holding `branch.approve` **tenant-wide** (and `branch.view`). A
  key the caller may not act on is **omitted**, never `0`, so a caller learns nothing about a
  resource it cannot approve. A tenant caller who holds neither is refused with the named 403.
- Branch approval is tenant-wide only: a branch-scope grant counts only while its branch is
  `ACTIVE`, and a `PENDING_APPROVAL` branch has none, so a branch-scoped holder sees no `branches`.
- `tenants` is counted across tenants for a `tenant.approve` holder (with `tenant.view`) in the
  platform organisation. A tenant context calling it is refused (403).
- **Counts exclude what the caller made** (memberships it invited, branches it created, tenants it
  requested or last submitted), and are an **upper bound** on what the caller can approve: a branch
  or tenant the caller amended, the platform checker's bootstrap-only window and an organisation
  that is not `ACTIVE` can still refuse an approval the count included. A tenant that switched its
  maker-checker control off (ADR 0032) counts the caller's own items too, since they are approvable.
- Accounting approvals (manual journals, posting rules) are not included.

### Global Search

One call for the tenant directory (#167, [ADR 0039](../adr/0039-global-search-and-audit-export.md)).
It is a fan-out read over four types, not a paginated list: **one bounded page per type**, no
`page`, `size` or sort parameter, and no cross-type paging.

| Method | Path                       | Summary                        | Permission                                   | Shape |
|--------|----------------------------|--------------------------------|----------------------------------------------|-------|
| GET    | `/api/v1/tenant/search?q=` | Search the tenant directory    | any of `user.view`, `branch.view`, `role.view`, `membership.view` | item  |

`q` is required, trimmed, and 2 to 64 characters after trimming, with no control character
(NUL, newline, DEL and the like); a missing, blank, out-of-range or control-bearing value is `400`
`invalid_parameter` with a violation on `q` (the message never echoes the value). It is checked
**before** permissions, so it is a `400` for every caller. It is plain text matched
case-insensitively anywhere in the columns below: `%`, `_` and `\` match themselves (the
per-resource `q` filters still treat `%` and `_` as wildcards). `q` is not written to the
application log by the search, and the HTTP access log (`http_access`) records the route's query
string as `query="[redacted]"` for every spelling of the route that is routed to the search
handler (the path is compared decoded, so `/api/v1/tenant/%73earch` is covered); it can still
appear in the request data an error monitor such as Sentry attaches to a failed request, so treat
it as personal data.

```json
{
  "users": [
    { "id": "...", "label": "Alice Mwangi", "status": "ACTIVE", "email": "alice@acme.test" }
  ],
  "branches": [
    { "id": "...", "label": "Nairobi Main", "status": "ACTIVE", "branch_code": "NBO-01" }
  ],
  "roles": [
    { "id": "...", "label": "Teller", "status": "ACTIVE", "role_code": "TELLER" }
  ],
  "memberships": [
    { "id": "...", "label": "Alice Mwangi", "status": "ACTIVE", "membership_type": "STAFF" }
  ]
}
```

| Key           | Permission        | Matches on                                  | `id`          | `label`        | `status`            | Secondary         |
|---------------|-------------------|---------------------------------------------|---------------|----------------|---------------------|-------------------|
| `users`       | `user.view`       | username, email, display name               | user id       | `display_name` | `user_status`       | `email`           |
| `branches`    | `branch.view`     | branch code, branch name                    | branch id     | `branch_name`  | `status`            | `branch_code`     |
| `roles`       | `role.view`       | role code, role name                        | role id       | `role_name`    | `status`            | `role_code`       |
| `memberships` | `membership.view` | username, email, display name               | membership id | `display_name` | `membership_status` | `membership_type` |

- Each array holds **at most 10 hits**, in the order that type's own list returns by default
  (newest first, no relevance ranking). There is **no count and no `has_more`**: ten hits means ten
  shown, and a caller who wants more uses that resource's own list with the same `q`.
- A type the caller may not view has **no key**. An empty array always means "viewable, no match",
  so a refused type never looks permitted and the caller learns nothing it did not know.
- Each type keeps the scope rule of its own list: `user.view`, `role.view` and `membership.view`
  tenant-wide; `branch.view` target-aware, so a branch-scoped caller gets only the branches it holds
  `branch.view` on while they are `ACTIVE` (and no `branches` key when it holds none). Archived
  roles are never hits.
- A caller who may view **none** of the four types gets `403` `forbidden`, detail `Missing
  permission: user.view.` (the first code in the order users, branches, roles, memberships),
  audited as `api.access_denied` like any other refusal. A caller who may view at least one type
  never gets a `403`, and the omitted types write no audit row.
- A user and a membership of the same person are two hits with two different ids.
- The route carries no `@PreAuthorize` (no single authority gates it), writes no audit row for an
  answered search, and runs under the existing `tenant-read` rate-limit policy.

### Tenant Settings

Base path: `/api/v1/tenant/settings`. List filters: `page`, `size`.

Every setting carries `label`, `description` and `group` (all `null` for a stored key outside the
catalogue) and `is_default`: `true` when `value` is the catalogue default because nothing is
stored, so an unset and an explicitly stored value are told apart. A description says what the
setting does. Every catalogue setting is now applied: the maker-checker switches (ADR 0032, ADR 0066),
`default_timezone` (#276), `business_date_auto_advance_enabled` (#277, ADR 0041) and
`audit_retention_days` (#278, ADR 0042); the last two act only once the operator turns their job on.
The member-number settings `member_number_prefix`, `member_number_padding` and
`member_number_includes_branch_code` (#532, ADR 0062) are read when a member is admitted.
`member_exited_retention_years` (#542, 7 to 100, no default) is how long a former member's records
are kept before they may be erased.

**Platform route (#273).** `/api/v1/platform/tenants/{tenant_id}/settings` (`GET /`, `GET /{key}`,
`PUT /{key}`, `DELETE /{key}`) lets a platform administrator who is no member of the tenant read and
change the platform-only keys (`audit_retention_days`). It requires `tenant_setting.manage_platform`
in the platform organisation, checked first (403, never 404 for an unknown tenant), then answers
`404` for an unknown tenant and `422 invalid_operation` for a key that is not platform-only. Writes
need an `ACTIVE` tenant (`409` otherwise), are idempotent, and are audited as `settings.update`
with the platform administrator as actor. `GET /` lists only the platform-only keys.
`audit_retention_days` must be an integer from 2555 (seven years) to 36500; anything else is
`422 invalid_operation` and nothing is written (#278). The retention job that applies it is off
unless the deployment turns it on; see
[audit logging](../architecture/audit-logging.md#the-retention-job-278).

| Method | Path     | Summary                         | Permission                    | Shape    |
|--------|----------|---------------------------------|-------------------------------|----------|
| GET    | `/`      | List tenant settings            | per-key service authorization | page     |
| GET    | `/{key}` | Get tenant setting              | per-key service authorization | item     |
| PUT    | `/{key}` | Create or update tenant setting | per-key service authorization | mutation |
| DELETE | `/{key}` | Deactivate tenant setting       | per-key service authorization | mutation |

A write to a catalogue setting requires `settings.update` and its view `settings.view`; a read
requires `settings.view`. A platform-only key (`audit_retention_days`) is checked instead against
`tenant_setting.manage_platform` in the platform organisation, for both reads and writes, and that
code is a context code with no view. Storing `true` in `business_date_auto_advance_enabled` also
requires `business_date.advance` (#277, `403` without it, nothing written); `false` and `DELETE` do
not. `GET /` masks a set platform-only value as `***REDACTED***`
for a caller without that permission, and reports an unset one as `null`.
`GET /{key}` authorises per key before it reads the stored row: an unknown key without
`settings.view` answers 403 (it was 400 before ADR 0030 step 7), the same refusal as a known key,
so it reveals nothing; with the permission it is `422 invalid_operation`.

**Sensitive values and unreadable envelopes.** A sensitive stored value
is kept as an envelope under the tenant's data key and is decrypted only to be masked. On both
`GET /` and `GET /{key}` it is served as the mask `***REDACTED***` with `sensitive` set to `true`,
and the response never carries the value, the envelope or its key material. When the envelope
cannot be read, both routes answer `409 data_keys.unavailable` (the code of the tenant data key
routes' error table): a tampered envelope (it does not authenticate),
a stored sensitive row that is not an envelope (malformed), an envelope under a destroyed key
version, or a key-encryption key that is not configured. The list is all or nothing: one
unreadable row fails the whole `GET /` page, and no partial page is returned. The body names no
key, tenant, reference or value; the failure is logged at `ERROR` by exception class. The code is
not a retryable answer for a read: it persists until an operator restores the key configuration
or repairs the row (see
[tenant data keys](../operations/tenant-data-keys.md#sensitive-setting-reads)).
No catalogue key is sensitive today: a sensitive row exists only for a value stored under a key
that the catalogue marked sensitive when it was written, and the stored flag keeps it masked. The
platform route (`/api/v1/platform/tenants/{tenant_id}/settings`) is outside this contract; it
serves platform-only keys, none of them sensitive. It is not silent about a tampered row, though:
its list decodes every current row of the tenant (`currentSettingsList`), so it answers the same
`409 data_keys.unavailable` for an unreadable tenant-sensitive row.

`base_currency` is a **read-only mirror** of the organisation's `base_currency_code`, the column the
ledger reads. Reads report that column; `PUT /{key}` and `DELETE /{key}` for it answer
`422 invalid_operation` with the detail `base_currency is derived from the organisation's base
currency and cannot be changed here.`, before anything is written. The base currency is set at
draft creation and amended only while the tenant is a draft, so a tenant that has posted cannot
change it.

`settings.operational` is an internal marker the platform writes at approval. It is not a tenant
setting: `GET /` leaves it out, and `GET /settings.operational` is refused as an unknown key is,
after the `settings.view` check (403 without it, `422 invalid_operation` with it). A `PUT` of that
key is `422 invalid_operation` before any permission check. After approval the list totals the
catalogue's ten keys.

Setting update request and response:

```json
{
  "value": "Africa/Nairobi",
  "reason": "Align the operating timezone with head office."
}
```

```json
{
  "key": "default_timezone",
  "value": "Africa/Nairobi",
  "value_type": "TIMEZONE",
  "sensitive": false,
  "platform_admin_only": false
}
```

### Accounting

Base path: `/api/v1/accounting/gl-accounts` (the chart of accounts, #52, first of the
accounting routes; [ADR 0051](../adr/0051-accounting-rest-api-surface.md)). Every route is
tenant-only: a request whose active organisation is the reserved `PLATFORM` organisation is
`403` with `tenant_context_required`, the answer every other tenant route gives. The caller is
always the active context; no body carries an actor, an organisation or an id.

| Method | Path               | Summary                          | Permission                      | Shape    |
|--------|--------------------|----------------------------------|---------------------------------|----------|
| GET    | `/`                | Chart in code order, filtered | `gl_account.view` | keyset page |
| GET    | `/{id}`            | Get one account                  | `gl_account.view`               | item     |
| GET    | `/{id}/ancestry`   | Ancestors, root first            | `gl_account.view`               | `{"items": [...]}` |
| GET    | `/{id}/balance`    | Balance as of the business date (see Reports) | `accounting_report.view`, branch-aware | item |
| POST   | `/`                | Create a `DRAFT` account (201)   | `gl_account.create`             | mutation |
| PATCH  | `/{id}`            | Amend an account                 | `gl_account.update`             | mutation |
| POST   | `/{id}/submit`     | Submit a draft for approval      | `gl_account.submit`             | mutation |
| POST   | `/{id}/approve`    | Approve (becomes `ACTIVE`)       | `gl_account.approve`            | mutation |
| POST   | `/{id}/reject`     | Reject back to `DRAFT`, reason   | `gl_account.approve`            | mutation |
| POST   | `/{id}/deactivate` | Withdraw an `ACTIVE` account, reason | `gl_account.deactivate`     | mutation |
| POST   | `/{id}/cancel`     | Cancel a stranded draft, reason (break-glass) | `accounting_draft.cancel` | mutation |

A mutation permission also needs the views the catalogue pairs with it (ADR 0030), tenant-wide;
a missing code is the named `403`. The service checks that, not only the route's authority.

**People.** A record that names people by a bare id (`created_by`, `proposed_by`, `requested_by`,
`submitted_by`, `decided_by`, `retired_by`, `reversed_by`, `run_by`, `resolved_by`, `amended_by`, a
rebuild's `actor_id`) also carries `people`: `[{"id", "display_name"}]`, each person once, on every
read of it, in a list or alone. Someone who is not a member of the tenant (the system, or platform
staff) is left out, and `people` is `null` on the answer of a write. It is on opening batches,
mapping sets, close requests, template adoptions, appropriations, revaluation runs, balance watch
thresholds, exchange rates and tolerances, reconciliation runs, daily-balance rebuilds and
manual-journal revisions. The other accounting records name people as `{"id", "display_name"}`
in the field itself.

**What was read.** Submitting, approving, rejecting or returning an opening batch, a surplus
appropriation, a mapping set or a posting-rule version takes an optional `row_version`, and so do
the cancellation and retirement of the last two. When it is given and the record has changed since,
the act is refused with that record's `_stale` code (409) and nothing moves; without it the act is
not checked, as before. Send it, so nobody approves lines they have not seen.

**Keyset page.** The list is `{"items": [...], "next_cursor": "1020", "page_size": 25}`, in
account-code order. `next_cursor` is the last code returned (a code is public and stateless, so
it is not sealed) and is `null` on the last page; send it back as `cursor`. `size` defaults to
and is capped by `finaxis.pagination.default-page-size` and `max-page-size`; a size outside
`1..max` is `400 invalid_parameter`. A `cursor` that is not an account code is
`400 invalid_parameter`. Cancelled drafts are not listed. **Control accounts** are this list with
`control=true` (the accounts a reconciliation run names, ADR 0051 Q6, no separate route);
`control=false` lists the others and an absent `control` every account. A value that is not a
boolean is `400 invalid_parameter`, and the keyset stays the account code. **Search** with
`q=cash`: it keeps the accounts whose code starts with the text or whose name contains it, ignoring
case (`%` and `_` are ordinary characters). It is trimmed and is then 1 to 100 characters, or
`400 invalid_parameter`. **Filters:** `status`
(`CANCELLED` matches none), `account_class`, `account_usage`, `currency_code` and `balance_watch`
(`SUSPENSE` or `CLEARING`) each keep the accounts that have the value; an unknown value of an
enumeration is `400 invalid_parameter`. Every filter given must match; send the same ones with
every page.

**Account.** snake_case: `id`, `code`, `name`, `account_class`, `usage`, `status`,
`normal_balance`, `parent_account_id`, `description`, `is_contra_account`,
`manual_posting_allowed`, `is_control_account`, `control_subledger_kind`, `currency_code`,
`designation` (`null` when none), `status_reason`, `row_version` and `created_by`, `submitted_by`
and `approved_by` (see [Makers](#makers)). A create takes `code` (letters,
digits, `.`, `-`, `_`, at most 32), `name` (at most 200), `account_class`, `usage` and optionally
`parent_account_id`, `description` (at most 1000, a blank one is none), `is_contra_account`,
`manual_posting_allowed`, `is_control_account`, `control_subledger_kind`, `currency_code` (three
capital letters; omitted is the organisation's functional currency, an explicit one must be an
ISO 4217 settlement currency), `is_monetary` (an asset or a liability only; omitted takes the
class default, `true` for an asset or a liability, and the period-end revaluation revalues only
the accounts that carry it) and `designation` (`FX_ROUNDING`, `FX_REVALUATION`, `FX_REALISED`,
`RETAINED_EARNINGS`, `INTER_BRANCH`,
`STATUTORY_RESERVE`, `RECEIPTS_CLEARING`, `PAYOUTS_CLEARING` or
`CASH_OVER_SHORT`; at most one live account holds each,
and an `FX_REVALUATION` account is a functional income or expense account that takes no manual journal
and no posting rule). An `INTER_BRANCH` account (`V70`, ADR 0061 A1) is an asset or liability
account, postable, not manual, not monetary and not watched, in the functional currency. It carries
the balancing line of a posting across branches and is never deactivated (409
`accounting.inter_branch_account_in_use`). A `STATUTORY_RESERVE` account (`V74`, ADR 0061 D11) is
a postable, non-contra equity account in the functional currency that takes no manual journal; only
a surplus appropriation, an opening and a reversal post to it (422
`accounting.statutory_reserve_account_restricted`), and it is never deactivated (409
`accounting.statutory_reserve_account_in_use`). The `RETAINED_EARNINGS` account likewise takes
only a year-end close, an appropriation, an opening or a reversal (422
`accounting.retained_earnings_account_restricted`). The `RECEIPTS_CLEARING` and `PAYOUTS_CLEARING`
accounts (`V113`, ADR 0067 M2) are postable, non-contra, non-control asset or liability accounts
with the `CLEARING` balance watch, and `CASH_OVER_SHORT` is such an income or expense account
without one; all three are in the functional currency, take no manual journal and are never
deactivated (409 `accounting.receipts_clearing_account_in_use`,
`accounting.payouts_clearing_account_in_use`, `accounting.cash_over_short_account_in_use`).
A PATCH carries any of `code`, `name`,
`description`, `usage`, `parent_account_id`,
`manual_posting_allowed`, `is_control_account`, `control_subledger_kind`, `currency_code`,
`is_monetary` and `designation`: an absent field is unchanged and an explicit `null` clears
`description`,
`parent_account_id` (moving the account to the root), `control_subledger_kind` or `designation`.
`currency_code` cannot be cleared (an explicit `null` is `400 validation_failed`). Both
`currency_code` and `designation` change only while the account is a `DRAFT`
(`409 gl_account_not_amendable` otherwise; restating the current value is a no-op). `is_monetary`
is the one denomination field an `ACTIVE` account may still correct, until a revaluation line
references it (`409 accounting.gl_account_monetary_flag_fixed`); `422
accounting.gl_account_monetary_class_invalid` refuses it on an equity, income or expense account,
and `GlAccountResponse` always carries `is_monetary`. `balance_watch` (`SUSPENSE`, `CLEARING` or
absent/`null`, #449) tags an `ASSET` or `LIABILITY`, postable, non-control account for the
scheduled balance watch (422 `accounting.gl_account_balance_watch_invalid` otherwise); it may be
set or cleared on a `DRAFT` or an `ACTIVE` account, and `GlAccountResponse` always carries it. A
malformed
currency is `400 validation_failed`, an unknown one or one with no minor unit (`XXX`, the metals)
`422 currency_invalid`, and an unknown designation `400 invalid_json`.
An empty PATCH is `400 validation_failed`. A lifecycle body is `{"reason": "..."}`, optional on
the wire; the service says which acts need one (`reject`, `deactivate`, `cancel`). Any reason,
required or optional, is bounded to 500 characters: a longer one is
`422 accounting.reason_too_long` (`accounting.draft_cancel_reason_too_long` for the stranded-draft
`cancel`), recorded `DENIED`.

**Idempotency.** Every mutation is a `TENANT`-scope idempotent route that runs at `SERIALIZABLE`
(ADR 0025): a replay with the same `Idempotency-Key` and body returns the original response with
`Idempotency-Replayed: true`, the same key with a different body is `409 idempotency_key_reused`,
and a request that loses the serialization race on every retry is
`409 accounting.posting_retries_exhausted`.

Main problem codes (all `accounting.`): `gl_account_not_found` (404; another tenant's id reads
as unknown), `gl_account_duplicate_code` (409), `gl_account_stale` (409, edited concurrently),
`gl_account_not_amendable` and `gl_account_structurally_immutable` (409),
`gl_account_header_not_postable`, `gl_account_invalid_parent`, `gl_account_parent_not_active`,
`gl_account_hierarchy_cycle` and `gl_account_hierarchy_too_deep` (placement),
`gl_account_self_approval` and `gl_account_not_the_maker` (403, separation of duties),
`gl_account_reason_required`, `draft_cancel_reason_required`, `reason_too_long` and
`draft_cancel_reason_too_long` (422), `context_mismatch` (403), `currency_invalid` (422),
`gl_account_designation_invalid` and
`profit_and_loss_account_currency_not_functional` (422, ADR 0050), and
`gl_account_designation_taken` (409, another live account holds it) and
`functional_currency_unavailable` (409).

#### Fiscal calendar and period close

Base paths `/api/v1/accounting/fiscal-years`, `/fiscal-periods` and
`/fiscal-period-close-requests` (ADR 0051 and
[ADR 0048](../adr/0048-period-close-request-and-approval.md)).
The same tenant-only, caller-from-context and idempotency rules as the chart apply. The listings
are small bounded configuration lists, so they use the offset `ApiPage`
(`{"items": [...], "page": {"number", "size", "total_items", ...}}` with `page` and `size`), not
the keyset envelope.

| Method | Path                                          | Summary                                    | Permission              |
|--------|-----------------------------------------------|--------------------------------------------|-------------------------|
| GET    | `/fiscal-years`                               | List years, newest first                   | `fiscal_period.view`    |
| GET    | `/fiscal-years/{id}`                          | One year with its derived status           | `fiscal_period.view`    |
| POST   | `/fiscal-years`                               | Create a year from a layout (201)          | `fiscal_period.open`    |
| POST   | `/fiscal-years/{id}/periods`                  | Append one period (201)                    | `fiscal_period.open`    |
| GET    | `/fiscal-periods`                             | List periods (`fiscal_year_id`, `status`)  | `fiscal_period.view`    |
| GET    | `/fiscal-periods/{id}`                        | Period state: dates, status and `closed_by` | `fiscal_period.view`    |
| GET    | `/fiscal-years/{id}/close-preview`            | What closing the final period would post  | `fiscal_period.view`    |
| GET    | `/fiscal-periods/{id}/close-evidence`         | What the latest close proved (204 if none) | `fiscal_period.view`    |
| GET    | `/fiscal-periods/{id}/close-readiness`        | What would refuse its close now            | `fiscal_period.view`    |
| POST   | `/fiscal-periods/{id}/open`                   | `FUTURE` to `OPEN`                         | `fiscal_period.open`    |
| POST   | `/fiscal-periods/{id}/close`                  | Direct close, reason                       | `fiscal_period.close`   |
| POST   | `/fiscal-periods/{id}/reopen`                 | Reopen, reason (break-glass)               | `fiscal_period.reopen`  |
| POST   | `/fiscal-periods/{id}/lock`                   | Lock for good, reason (break-glass)        | `fiscal_period.lock`    |
| POST   | `/fiscal-periods/{id}/close-requests`         | Ask for a close, reason (201)              | `fiscal_period.close`   |
| GET    | `/fiscal-periods/{id}/close-requests`         | The period's requests, newest first        | `fiscal_period.view`    |
| GET    | `/fiscal-period-close-requests/{id}`          | One close request                          | `fiscal_period.view`    |
| POST   | `/fiscal-period-close-requests/{id}/approve`  | Approve, which is the close                | `fiscal_period.close`   |
| POST   | `/fiscal-period-close-requests/{id}/reject`   | Reject, reason                             | `fiscal_period.close`   |
| POST   | `/fiscal-period-close-requests/{id}/withdraw` | Withdraw (requester only)                  | `fiscal_period.close`   |

**Create a year.** `{"code": "FY2027", "name": "...", "layout": {...}}` (`code` at most 32,
`name` at most 100). `layout.kind` decides the other fields, and a field the kind does not use is
`400 validation_failed`, as is a missing one:

| `kind`            | Fields                                                           | Result              |
|-------------------|------------------------------------------------------------------|---------------------|
| `CALENDAR_MONTHS` | `start_year` (1900-2200), `start_month` (1-12)                   | 12 calendar months  |
| `WEEK_PATTERN`    | `start_date`, `pattern` (`FOUR_FOUR_FIVE`, `THIRTEEN_FOUR_WEEK`), `fifty_third_week` (optional) | 52 or 53 weeks |
| `EXPLICIT`        | `periods`: up to 53 of `{start_date, end_date, name?}`           | the listed periods  |
| `UNDIVIDED`       | `start_date`, `end_date`                                         | a year with no periods |

Dates are `dd-MM-yyyy`. Every period starts `FUTURE`; open one with `/open`. An `UNDIVIDED`
year is tiled with `POST /fiscal-years/{id}/periods` (`name`, `start_date`, `end_date`), each
beginning the day after the last ends. A year reads as `id`, `code`, `name`, `start_date`,
`end_date` and `status` (`period_count`, `covered_days`, `year_days`, `fully_divided`, `closed`,
`locked`, `periods_by_status`), derived from its periods and never stored. A period, in a
listing, its detail and every act's answer, is `id`, `fiscal_year_id`, `number`, `name`,
`start_date`, `end_date`, `status` and `closed_by` (`{"id", "display_name"}`, who last closed it and
so may neither reopen nor lock it; `null` when nobody has, or they are not a member of the tenant).

**Acts.** `close` and `close-requests` take `{"reason": "...", "close_before_period_end": false}`;
`reopen`, `lock` and `reject` take `{"reason": "..."}`. Every body is optional on the wire: the
service owns which acts need a reason and records a missing one as a `DENIED` audit row, so the
reason has no DTO constraint. Every accounting reason, required or optional, is bounded to 500
characters, and an over-long one is recorded as a `DENIED` audit row (`accounting.reason_too_long`,
422; a close request's and a rejection's keep `fiscal_period_close_reason_too_long`). `close` is refused with
`409 accounting.fiscal_period_close_requires_approval` when the tenant's
`require_maker_checker_for_period_close` setting is `true`, and with
`409 accounting.fiscal_period_close_request_pending` while a request is pending.
`close-evidence` carries `period_start`, `period_end`, `business_date`, `debit_total` and
`credit_total` (decimal strings, never rescaled; `204` when never closed), `accounts_moved`, `period_end_overridden` and
`accounts_revalued` (the monetary foreign accounts the close confirmed at the approved closing rate, `0` when the
tenant has none; ADR 0055). A close is also refused with `409 accounting.fx_revaluation_not_current` while a
monetary foreign position is not carried at the closing rate of the period's last day, and with
`409 accounting.fx_revaluation_closing_rate_missing` while that day has no approved `CLOSING` rate for a currency
holding a position (run the revaluation, see below).
`close-readiness` answers `{"ready", "problems": [{"code", "detail"}]}` for an `OPEN` period (409
`fiscal_period_transition_not_allowed` for any other): every readiness refusal the close would meet as the books
stand, in the order it asks. `?before_period_end=true` judges a close asked for before the period has ended. It
stops nobody from asking for the close, and the close judges the same conditions again under the period's lock.
A close request reads as `id`, `fiscal_period_id`, `status` (`PENDING`, `APPROVED`, `REJECTED`,
`WITHDRAWN`), `close_before_period_end`, `request_reason`, `requested_by`, `requested_at`,
`decided_by`, `decided_at`, `decision_reason` and `row_version`.

Main problem codes (all `accounting.`): `fiscal_period_not_found` (404, also for another
tenant's year or period), `fiscal_period_close_request_not_found` (404),
`fiscal_year_code_taken`, `fiscal_year_overlaps`, `fiscal_calendar_conflict`,
`fiscal_period_transition_not_allowed`, `fiscal_period_locked`, `fiscal_period_already_in_state`,
`fiscal_period_close_request_not_pending` and the readiness refusals (`fiscal_period_not_ended`,
`fiscal_period_previous_not_closed`, `fiscal_period_pending_manual_journals`,
`fiscal_period_reconciliation_break`, `fiscal_period_trial_balance_unbalanced`) (409);
`fiscal_period_self_approval`, `fiscal_period_close_self_approval` and
`fiscal_period_close_not_the_requester` (403, separation of duties);
`fiscal_period_reason_required`, `fiscal_period_close_reason_too_long`, `reason_too_long`,
`fiscal_year_identity_invalid`, `fiscal_year_too_long`, `fiscal_calendar_bounds_invalid`,
`fiscal_calendar_period_count_invalid`, `fiscal_period_name_invalid`,
`fiscal_period_not_contiguous`, `fiscal_period_outside_year`, `fiscal_calendar_page_invalid` and
`fiscal_year_not_statutory` (422: the new year does not fit the `financial_year_start` of the
tenant's regulatory pack) (rule refusals). Reading that pack, `POST /fiscal-years` can also answer
409 `regulatory.pack_version_missing` (the bound pack has no version in force on the check date) or
`regulatory.pack_version_content_mismatch` (the version's content does not match its approval).

**Year-end close (#370, ADR 0059).** There is no route to close a year: closing a year's **final
period** (the one ending on the year's last day) through the close, or a close request's approval,
**is** the year-end close. In the same transaction it posts one functional `CLOSING` journal per
branch scope that holds an income or expense balance, dated the year's last day, clearing each
account into the tenant's `RETAINED_EARNINGS` account (a line only when the scope's net is not
zero); the `CLOSE` log row's metadata lists the journals (ids and counts) and the audit row carries
`journals_posted`. `GET /fiscal-years/{id}/close-preview` returns what that close would post per
scope (`scopes[]`: `branch_id`, `accounts_cleared`, `net_earnings`, `retained_earnings_side`), plus
`retained_earnings_designated` and `as_of`; it posts and writes nothing and is indicative. The final
period never takes `close_before_period_end`. Reopening is ordered: a period of a closed year is
reopened only after the final period (`fiscal_year_closed`), and the final period only while no
later year has a closed period (`fiscal_year_followed_by_closed_year`); reopening reverses nothing,
and a re-close posts only the difference. A `CLOSING` journal is never reversed
(`closing_journal_not_reversible`, 422). Further 409 refusals:
`fiscal_period_work_outstanding` (a module has still to post into the period, such as the interest
of savings for its last day; it posts once the business date has moved past it, #592),
`fiscal_year_has_open_period`, `retained_earnings_account_missing`,
`retained_earnings_account_in_use` (deactivating the designated account) and
`year_end_close_scope_too_large` (a scope of more than 2,000 accounts). The trial balance takes
`exclude_closing_journals` (default `false`, post-closing); the income statement never includes a
`CLOSING` journal.

#### Posting rules

Base paths `/api/v1/accounting/posting-rules` and `/api/v1/accounting/posting-rule-versions`
(ADR 0051). A rule is the selector (`event_code`, optional `product_class` and `currency_code`)
and has no status of its own. Its versions carry the legs and a status: `DRAFT`,
`PENDING_APPROVAL`, `ACTIVE`, `SUPERSEDED`, `RETIRED` or `CANCELLED`. A rejection returns the
version to `DRAFT`, and `cancel` withdraws a `DRAFT` only.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| GET   | `/posting-rules`                      | Rules by code (`event_code`, `cursor`, `size`) | `posting_rule.view` |
| POST  | `/posting-rules`                      | Add a rule (201)                          | `posting_rule.create` |
| GET   | `/posting-rules/{id}`                 | One rule                                  | `posting_rule.view` |
| GET   | `/posting-rules/{id}/versions`        | Versions, newest first (`cursor`, `size`) | `posting_rule.view` |
| POST  | `/posting-rules/{id}/versions`        | Add the next `DRAFT` with its legs (201)  | `posting_rule.update` |
| POST  | `/posting-rules/dry-run`              | What a posting of these facts would do    | `posting_rule.view` |
| GET   | `/posting-rule-versions/{id}`         | One version, legs inline                  | `posting_rule.view` |
| PATCH | `/posting-rule-versions/{id}`         | Amend a `DRAFT` (`row_version` required)  | `posting_rule.update` |
| POST  | `/posting-rule-versions/{id}/submit`  | Submit, with `preview_facts`              | `posting_rule.submit` |
| POST  | `/posting-rule-versions/{id}/approve` | Approve (a second person)                 | `posting_rule.approve` |
| POST  | `/posting-rule-versions/{id}/reject`  | Reject, reason                            | `posting_rule.approve` |
| POST  | `/posting-rule-versions/{id}/cancel`  | Withdraw a draft, reason                  | `.update` or `.approve` |
| POST  | `/posting-rule-versions/{id}/retire`  | Retire the head (`effective_to`), reason  | `posting_rule.approve` |
| POST  | `/posting-rule-versions/{id}/preview` | Preview the legs against sample facts     | `posting_rule.view` |

**Account-role legs (#518).** A leg names exactly one of `account_id` (a fixed account) and
`account_role` (one of the 18 `AccountRole` names, resolved by the posting's mapping set, ADR 0061
D2). Neither or both is a 400 `validation_failed`, and a rounding leg takes `account_id` only (422
`accounting.posting_rule_legs_invalid`). A leg response carries `account_role` beside `account_id`,
and one of them is null. Submit, preview and dry run take an optional `mapping_set_id` (R4): without
one, a version or dry run with role legs reports `accounting.mapping_set_required` (an empty `legs`
list; 422 in `STRICT` mode). With one, it must be `APPROVED`.

The two read-only POSTs (`dry-run`, `preview`) carry facts a GET cannot, and are gated by the
view code alone.

A fact may carry `branch_id` (`V70`, ADR 0061 D3): absent or the request's own branch is the
origin, and a fact of another branch puts its legs in that branch. A leg in a response carries
`branch_id` too (null is the origin). A posting whose legs span branches writes one journal per
branch through the tenant's `INTER_BRANCH` account. A dry run or a preview does not show those
balancing lines. A branch that is not the tenant's is 422 `accounting.branch_not_in_organisation` on a dry run or a
preview. A posting refuses the same branch with 409 `accounting.branch_not_postable`, after its lock.

Both lists are **keyset** pages, like the chart of accounts: `{items, next_cursor, page_size}`.
The cursor of the rule list is the last rule `code` and the versions' is the lowest
`version_number`; `next_cursor` is null on a short page, and a malformed `cursor`, an `event_code`
that is not an event code or a `size` outside `1..100` is `400 invalid_parameter`. Dates are
`dd-MM-yyyy`. A leg is `side` (`DEBIT` or `CREDIT`), `account_id`, `amount_source` (a fact code),
`amount_percentage` (a decimal string in (0, 100], default `100`), `is_residual` and `narrative`,
numbered by position. A leg also carries `settles_at_carrying` (ADR 0058, `V57`, default `false`;
on a request it asks the engine to restate that foreign leg at its account's carrying value and
book the realised gain or loss, refused on a rounding leg and, at submission and approval, when the
tenant has no `FX_REALISED` account: `422 accounting.fx_realised_account_missing`). Two such
legs may name one account only when they draw on different facts (`422
accounting.posting_rule_legs_invalid` otherwise), so that two branches can settle it; a posting
that puts both facts in one branch is `422 accounting.settlement_lines_not_combined`. A leg in a
response also carries `is_rounding` (ADR 0057, `V55`): on the
rounding leg `side` and `amount_source` are `null`. A request declares that leg with `"rounding":
true` and an `account_id` only, which must be the tenant's `FX_ROUNDING` account; `side`,
`amount_source`, `amount_percentage` and `is_residual` are then absent, and a request carrying any
of them is `422 accounting.posting_rule_legs_invalid`, as is a second rounding leg in a version. An
ordinary leg still needs `side` and `amount_source` (`400 validation_failed` otherwise). The
account is checked against the chart at submission and approval, where a rounding leg on any other
account is the same 422 and a fact whose legs sit on accounts of two currencies is
`422 accounting.posting_rule_fact_currency_conflict`. The worked example is in
`docs/architecture/accounting-foundation.md` ("Posting Across Currencies"). A fact is `code`, `amount` (a decimal string, never a JSON number),
`currency_code`, an optional `position_reference` and an optional `functional_per_unit_rate`; a
`null` element of `legs` or `facts` is `400 invalid_json`.

The rate (ADR 0050 decisions 3, 4 and 8) is a plain decimal **string**: functional units per one
unit of the fact's currency (`1 USD = 129.5 KES` in a KES tenant is `"129.5"`), positive, with at
most 10 integer and 10 fractional digits. A malformed one (zero, negative, an exponent, a comma, too
many digits) is `400 validation_failed`; a well-formed one the engine refuses is a
named 422 below, never a 500. It is required for a fact outside the tenant's functional currency
and is converted into every leg the rule derives from the fact. The selector's `currency_code` is
judged against the currency the facts share, or the functional currency when they are mixed
(decision 7). A leg in a dry run or preview answers `functional_per_unit_rate` and
`functional_amount`, both plain decimal strings and both `null` when the fact declared no rate (a
leg in the functional currency may declare none and then converts at par); amounts are never
rescaled, so the rate prints as the fact declared it (`"129.5"`). The rule engine trusts a fact's
declared rate and converts each leg from it, so these routes never answer
`functional_amount_mismatch`; that check belongs to a manual journal's declared pair. The preview
answers `selector_matches_facts_currency`: true when the rule's selector currency is the currency
the previewed facts share, or the functional currency when they are mixed or absent. It judges that one dimension and is not a
reachability verdict.

`PATCH` tells absent from null: an absent field is unchanged, `legs` replaces the whole leg set,
and only `description` may be an explicit `null` (it clears it). An explicit `null` for
`effective_from`, `legs` or `row_version` is a `400`, and so is an empty body. A description-only
`PATCH` re-validates the carried-over legs, so it is refused if a leg's account is no longer
usable. Every POST and the PATCH take an `Idempotency-Key`, the dry run and the preview included:
a retry replays the stored answer, and neither writes a rule or a journal. `mode` is `STRICT`
(the dry run's default: a defect is the error a posting would raise) or `REPORT_PROBLEM` (the
preview's default: the first defect is returned as `problem`). The maker never approves, and a
second person approves, rejects or retires. The caller and tenant come from the request context.

Main problem codes (all `accounting.`): `posting_rule_not_found` and
`posting_rule_version_not_found` (404, also for another tenant's id; a dry run that resolves no
rule is a 422 `posting_rule_not_found`); `posting_rule_duplicate`,
`posting_rule_version_in_progress`, `posting_rule_version_not_editable`,
`posting_rule_version_stale`, `posting_rule_transition_not_allowed`,
`posting_rule_selector_overlap` and `posting_rule_ambiguous` (409);
`posting_rule_self_approval` and `posting_rule_not_the_maker` (403, separation of duties);
`posting_rule_preview_required`, `posting_rule_reason_required`,
`posting_rule_effective_to_required`, `posting_rule_legs_invalid`, `posting_rule_legs_one_sided`,
`posting_rule_legs_never_balance`, `posting_rule_split_without_residual`,
`posting_rule_fact_missing`, `posting_rule_fact_unused`, `posting_rule_fact_duplicated` and
`posting_rule_fact_currency_conflict` (422, a fact whose legs sit on accounts of two currencies,
refused at submission and approval, ADR 0057);
`posting_rule_window_invalid` (409 or 422, by the defect). A create or a draft patch whose legs
are not numbered `1..n`, or that mark two residual legs for one fact on one side, is
`posting_rule_legs_invalid` before anything is stored.

A dry run, a preview and a submission's preview run the posting engine's own leg and conversion
checks, so they can also answer these codes (422 in `STRICT` mode, `problem.code` in
`REPORT_PROBLEM`; a submission is always refused): `leg_currency_not_account_currency` (a leg is
in a currency its account does not hold), `exchange_rate_required` (a fact outside the functional
currency declares no rate), `exchange_rate_invalid` (a rate that is not exactly `1` on a
functional-currency fact; a malformed rate is a 400 before it), `functional_amount_rounds_to_zero`
(a leg whose converted amount rounds to nothing at the functional minor unit) and
`fx_rounding_line_invalid` (a line on the `FX_ROUNDING` account that is not a rounding residue).
For a tenant with an approved default tolerance they also answer, for a foreign-currency fact, the
two reference-rate codes of #444 (422): `exchange_rate_outside_tolerance` (the fact's declared rate
is outside the band around the approved `DAILY` reference) and `exchange_rate_reference_missing`
(no approved reference within the maximum age before the date; the dry run dates it by `posting_date`,
a version preview and a submission by the current business date).

#### Manual journals

Base path `/api/v1/accounting/manual-journals` (ADR 0051). A manual journal is a `DRAFT`
(amended by its maker only), `PENDING_APPROVAL`, `POSTED`, or `CANCELLED`; `reject` returns a
submitted journal to `DRAFT` and approval posts exactly one journal through the posting engine.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| GET | `/` | Newest first (`status`, `from`, `to`, `branch_id`, `q`, `cursor`, `size`) | `journal.view` |
| GET | `/{id}` | One journal with its lines and the `functional_currency_code` | `journal.view` |
| GET | `/{id}/revisions` | Versions an amendment replaced (`page`, `size`) | `journal.view` |
| GET | `/{id}/preview` | What a `DRAFT` or waiting journal would post now, or what refuses it | `journal.view` |
| POST | `/` | Create a `DRAFT` (201, `Location`) | `journal.create_manual` |
| PATCH | `/{id}` | Amend a `DRAFT` (`row_version` required) | `journal.create_manual` |
| POST | `/{id}/submit` | Submit for approval | `journal.submit` |
| POST | `/{id}/approve` | Approve and post (a second person) | `journal.approve` |
| POST | `/{id}/reject` | Reject back to `DRAFT`, reason | `journal.approve` |
| POST | `/{id}/cancel` | Withdraw a `DRAFT` (its maker) | `journal.create_manual` |
| POST | `/{id}/cancel-stranded` | Administrator cancel, reason | `accounting_draft.cancel` |

The list is a **keyset** page, `{items, next_cursor, page_size}`: newest first by the
time-ordered id, the cursor is the last id of the page (not sealed: an id carries nothing a
caller may not see and every query is tenant-filtered), `next_cursor` is null on a short page,
and a malformed `cursor`, an unknown `status`, a `from` or `to` that is not `dd-MM-yyyy` or a
`size` outside `1..100` is `400 invalid_parameter`. `from` and `to` (#438) bound the draft's
`posting_date`, both ends inclusive and either alone; **a draft with no `posting_date` is
excluded whenever either is given** and included when neither is; `to` before `from` is
`422 accounting.report_range_invalid`. `branch_id` keeps the journals that name that branch, and
`q` those whose title contains the text or whose external reference starts with it, ignoring case,
under the rules of the chart's `q`. Every filter given must match.

`preview` answers `{"functional_currency_code", "lines", "total_debit_functional", "total_credit_functional",
"problems": [{"code", "detail"}]}` and posts nothing. The lines are settled with the engine's own rules: a settlement
line shows its carrying value as `functional_amount` and its value at the declared rate as `market_functional_amount`,
and the realised gain or loss is a line with `added_on_posting` `true`. At most two problems are told at once: one about
the dates, period or branch it would post in, and the first one about its lines. With a problem about the lines they
are the journal's own and the totals are `null`. A posted or cancelled journal is a 409
`manual_journal_transition_not_allowed`.

`revisions` is an offset page (`page`, `size`), a size outside `1..100` or a negative page is `400 invalid_parameter` too (the platform's page
interceptor answers before the service's own `422` can). Reads are tenant-wide `journal.view`.

Create takes `title` (at most 200 characters), `narrative` (at most 500), optional
`external_reference`, `branch_id`, `transaction_date`, `value_date` and `posting_date`
(`dd-MM-yyyy`) and `lines` (1 to 200). A line is `side` (`DEBIT` or `CREDIT`), `account_id`,
`amount` (a decimal string with at most 6 decimals, never a JSON number), `currency_code` and
`narrative`, numbered by position; a `null` element of `lines` is `400 invalid_json`. Amounts are
returned as stored, to six decimals (`"100.000000"`), never rescaled. A returned line, a replaced
revision's included, also carries its account's `account_code` and present `account_name`, which
need no `gl_account.view`. A journal, listed or read, carries `created_by`, `submitted_by` and
`approved_by` (see [Makers](#makers)); after a rejection the submitter stays the latest one.

A line also takes an optional conversion (ADR 0050 decision 8), the **pair**
`functional_per_unit_rate` (functional units per one unit of the line's currency, so `1 USD = 129.5
KES` is `"129.5"`: positive, at most 10 integer and 10 fractional digits) and `functional_amount`
(the line's amount in the tenant's functional currency: positive, at most 17 integer and 6
fractional digits), both decimal strings. A malformed one (zero, negative, an exponent, a comma, too
many digits) is `400 validation_failed`. Create and `PATCH` read an account's currency from the
account, which holds exactly one: a line in another is `422
accounting.leg_currency_not_account_currency`. A line in the functional currency omits both and is
stored with rate `1` and its own amount. A line in another currency may omit both while the journal
is a `DRAFT`; `submit` (and approval) refuses it with `422 accounting.exchange_rate_required`, and
so is a line that declares one of the pair without the other, at any step. A pair that disagrees
with `amount` is `422 accounting.functional_amount_mismatch` (the functional amount is `amount x
rate` rounded half-even at the functional currency's minor unit, so a rate written the other way
round is refused here). A manual line may also carry `settles_at_carrying` (ADR 0058, `V57`,
default `false`, returned and kept in `revisions`): the engine then restates that foreign line at its account's carrying
value and books the realised gain or loss on the tenant's `FX_REALISED` account. It is refused on
a line that is not a reduction of a foreign monetary balance (`422
accounting.settlement_not_reducing`), on two flagged lines of one account
(`accounting.settlement_lines_not_combined`), when the carried value rounds to zero
(`accounting.settlement_carrying_value_zero`) and with no realised account
(`accounting.fx_realised_account_missing`). A line is returned with both fields, the rate at its
storage scale
(`"1.0000000000"`), `null` for both on a draft foreign line that has none yet; the `revisions` lines
carry them as the replaced version held them. The other conversion codes of `PostingErrorCodes`
apply to these routes as to a posting: `exchange_rate_invalid` (a rate that is not exactly `1` on a
functional-currency line), `functional_amount_rounds_to_zero` and `fx_rounding_line_invalid` (a line
on the `FX_ROUNDING` account that is not a rounding residue), all 422.
`PATCH` tells absent from
null: an absent field is unchanged, `lines` replaces the whole set, and only
`external_reference`, `branch_id` and the three dates may be an explicit `null` (they clear).
An explicit `null` for `title`, `narrative`, `lines` or `row_version` is a `400`, and so is an
empty body. Every mutation takes an `Idempotency-Key` and runs `SERIALIZABLE`: a replay of
`approve` returns the stored answer and posts once, the key reused for another request is `409`,
and an exhausted retry is `409 accounting.posting_retries_exhausted`. `approve` answers
`{manual_journal, journal_entry_id, entry_number, business_date, line_count}`.

A draft may name a branch that has since closed: approval then answers
`409 accounting.branch_not_postable`. **Approve from a session selected on the journal's
branch** (selecting a branch needs a branch assignment), as a reversal is: a tenant-wide or
other-branch session is `403 accounting.manual_journal_branch_mismatch`, and a journal that
names no branch is approved from any session. The caller and tenant come from the request
context. Main problem codes (all `accounting.`):
`manual_journal_not_found` (404, also for another tenant's id); `manual_journal_stale`,
`manual_journal_not_editable` and `manual_journal_transition_not_allowed` (409);
`manual_journal_self_approval` and `manual_journal_not_the_maker` (403, separation of duties);
`manual_journal_branch_mismatch` (403);
`manual_journal_lines_invalid`, `manual_journal_external_reference_invalid`,
`manual_journal_reason_required`, `draft_cancel_reason_required`,
`branch_not_in_organisation`, `leg_currency_not_account_currency`, `exchange_rate_required`,
`exchange_rate_invalid`, `functional_amount_mismatch`, `functional_amount_rounds_to_zero`,
`fx_rounding_line_invalid`, `exchange_rate_outside_tolerance` and `exchange_rate_reference_missing`
(422; the last two when the tenant enforces rates, at submission and again at approval).

#### Journals

Base path `/api/v1/accounting/journals` (ADR 0051). The posted, immutable ledger: search, read and
reverse. Money is a plain decimal **string** (`amount`, `functional_amount`,
`functional_per_unit_rate`, `total_functional_amount`), never rescaled; each line carries its own
`currency_code` and `functional_currency_code`. A line is in its account's currency, which may
differ from the journal's, and `functional_per_unit_rate` is functional units per one unit of the
line's `currency_code` (`1 USD = 129.5 KES` is `"129.5"`), the one name and direction the whole
accounting API uses, on a manual-journal line, a posting-rule fact and a leg alike; it is `1` on a
line in the functional currency. Each line also carries its account's `account_code` and present
`account_name`, which need no `gl_account.view`. Responses never carry the posting request's
fingerprint or facts.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| GET | `/` | Search a posting-date window, newest first | `journal.view` |
| GET | `/{id}` | One journal with its lines | `journal.view` |
| GET | `/by-number/{entry_number}` | The same, by the gapless number | `journal.view` |
| GET | `/{id}/lineage` | The journal, its posting request, the journal it reverses or was reversed by | `journal.view` |
| POST | `/{id}/reversal` | Reverse a journal (201 and `Location`; 200 when the engine replays) | `journal.reverse` |

A journal, listed or read, carries `posted_by`, `prepared_by` and `submitted_by` (see
[Makers](#makers)). The last two are of the manual journal it was posted from, and `null` for any
other journal, a reversal of a manual one included. One journal also carries `posting_journals`
(`[{journal_entry_id, entry_number, branch_id}]`, every journal of its posting that the caller may
see, the primary first: more than one for a posting across branches, which is reversed whole) and
`reversed_only_by` (the product module that alone reverses it, such as `shares`; `null` when
`journal.reverse` corrects it). Both are `null` on the answer of a reversal.

**Search.** `from` and `to` are required, strict `dd-MM-yyyy` (`31-02-2026` and ISO dates are 400
`invalid_parameter`, a missing one 400 `missing_parameter`), both included, at most 366 days
(422 `accounting.report_range_too_wide`; `to` before `from` is 422 `accounting.report_range_invalid`).
Optional `branch_id` (422 `accounting.branch_not_in_organisation` when it is not the tenant's),
`fiscal_period_id` and `entry_type` (such as `CLOSING`, the journals of a year-end close). The page is `{items, next_cursor, page_size}` with `size` 1 to the platform
maximum; `cursor` is the `next_cursor` of the previous page, a keyset position
(`<posting date>.<id>`) on `idx_journal_entry_posting_date`, never an offset. A malformed cursor is
400 `invalid_parameter`. Items are summaries without lines. A branch-scoped caller must pass
`branch_id`.

**Visibility.** `journal.view` is branch-aware, not a route authority: tenant-wide it sees every
journal (404 `accounting.journal_not_found` for an unknown id or number); at a branch it sees that
branch's journals while the branch is `ACTIVE`, and an unknown id, another branch's journal, a
suspended branch and an unfiltered search are one identical 403 (see
`docs/security/accounting-authorization.md`).

**Reversal.** Body `{"reason": "...", "posting_date": "dd-MM-yyyy"}`; `reason` is required (at most
500 characters, 422 `accounting.reversal_reason_required` / `accounting.reversal_reason_too_long`,
each audited `DENIED`) and `posting_date` optional. The body names no actor, organisation or
tolerance, and an unknown field is 400 `invalid_json`. Refusals: `accounting.journal_self_reversal`
(403, the poster or preparer), `accounting.reversal_branch_mismatch` (403, the session branch is
not the journal's), `accounting.reversal_date_before_original` (422),
`accounting.reversal_not_reversible` (422, a reversal is not reversed),
`accounting.module_journal_not_reversible` (422, a share journal is reversed through
`/share-movements/{id}/reversals`), and
`accounting.journal_already_reversed` (409). The route is `@IdempotentMutation(SERIALIZABLE)`: a
retry of the same key replays the stored answer (`Idempotency-Replayed: true`), the same reversal
under a new key answers the original with `replayed: true`, and a transaction that loses every
serialization retry is 409 `accounting.posting_retries_exhausted`.

**Group reversal (`V70`, ADR 0061 B2).** A posting across branches is one group of journals, one
per branch. Naming any of them reverses the whole group in one transaction, and the answer is the
same whichever is named. The response's `reversed_journal_entry_id` is the primary's id, and its
`journals` lists every journal the reversal wrote, primary first: `journal_entry_id`,
`entry_number` (as text) and `branch_id` (null is the origin). The sibling ids appear only in this
response. A group needs `journal.post_inter_branch` in the primary's branch (a named 403 when it is
missing), and a group with an already reversed journal is 409 `accounting.journal_already_reversed`.
A single-journal reversal answers with one element in `journals`.

#### Reconciliation

Routes `/api/v1/accounting/control-accounts/{id}/reconciliation-runs`,
`/api/v1/accounting/reconciliation-runs/{id}/resolve` and
`/api/v1/accounting/daily-balance-rebuilds` (ADR 0051). The detective control of `INV-14`: a run
proves a control account's general-ledger balance against the owning module's sub-ledger aggregate
and records the evidence. Everything is **tenant-wide** (reconciliation is not branch-aware).

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| POST | `/control-accounts/{id}/reconciliation-runs` | Prove one control account, 201 | `reconciliation.run` |
| GET | `/control-accounts/{id}/reconciliation-runs` | The account's runs, newest first | `reconciliation.view` |
| POST | `/reconciliation-runs/{id}/resolve` | Sign a `BREAK` off | `reconciliation.resolve` |
| GET | `/daily-balance-rebuilds?account_id=` | An account's projection-rebuild evidence | `reconciliation.view` |

**Run.** Body `{"as_of_date": "dd-MM-yyyy", "branch_id": "<uuid>"}`: `as_of_date` is required and
not after the business date (422 `accounting.reconciliation_date_in_future`); `branch_id` is
optional (absent proves the whole tenant; an unknown one is 422
`accounting.branch_not_in_organisation`). **There is no tolerance field and no identity field**
(ADR 0046, ADR 0051 decision 10): the tolerance is the deployment's
`finaxis.accounting.reconciliation-tolerance`, zero by default, and an unknown field, `tolerance`
included, is 400 `invalid_json`. The response is the evidence row: `id`, `account_id`, `branch_id`,
`subledger_kind`, `as_of_date`, `currency_code`, `status` (`MATCHED`, `BREAK` or `RESOLVED`),
`gl_balance`, `subledger_balance`, `difference` and `tolerance` as plain decimal **strings**,
`tolerance_source` (`EXACT` or `CONFIGURED`, read-only output), `provider`, `position_count`,
`snapshot_id`, `gl_checkpoint_date`, `gl_projection_watermark`, `detail` (the provider's
drill-down, bounded by the sub-ledger contract to identifiers, counts, flags and dates; a decimal in
it is an exact string, and its keys are the provider's identifiers as returned, not snake_cased), `resolution_reason`, `resolved_by`, `resolved_at`, `run_by` and `run_at`.
Refusals: 404 `accounting.gl_account_not_found` for an account the tenant does not have (another
tenant's reads as unknown), 422 `accounting.not_a_control_account`. The route is `@IdempotentMutation(SERIALIZABLE)`: the run joins
the boundary's transaction, so the evidence row and the key commit together, a replay of the key
returns the stored answer with `Idempotency-Replayed: true` and records no second run, and a
transaction that loses every serialization retry is 409 `accounting.posting_retries_exhausted`.
Readiness is unchanged: a break counts per account and scope (the whole tenant or one branch) in the
close-of-business and period-close checks, and a run of another scope never clears it.

**Runs.** The keyset page is `{items, next_cursor, page_size}`, newest first; `cursor` is the last
run id returned (a public uuidv7, unsealed, ADR 0051 section 6; anything else is 400
`invalid_parameter`) and `size` is bounded by the platform's pagination properties. An unknown
account is 404 `accounting.gl_account_not_found` and an account that is not a control account is
422 `accounting.not_a_control_account`, as for a run.

**Resolve.** Body `{"reason": "..."}`, required at the service (a missing or blank one is 422
`accounting.reconciliation_reason_required`, one over 500 characters 422 `accounting.reason_too_long`,
each audited `DENIED` with its code and no text). Only a `BREAK` resolves (409
`accounting.reconciliation_not_a_break` otherwise), never by the actor who ran it or by a system
actor (403 `accounting.reconciliation_self_resolution`, audited `DENIED`), and an unknown run is
404 `accounting.reconciliation_run_not_found`. The ledger is not touched: a correction is an
ordinary posting that a later run proves. Idempotent and `SERIALIZABLE` like the run.

**Rebuild history.** `GET /daily-balance-rebuilds?account_id=<uuid>&page=0&size=25` is the operator
evidence of an account's daily-balance projection rebuilds: `account_id`, `branch_id` (`null` is
every series), `from_date`, `reason`, `series_rebuilt`, `built_for_business_date`, `actor_id` and
`rebuilt_at`, newest first. It is an offset `{items, page}` page (a per-aggregate history is exempt
from the keyset rule, ADR 0051 section 6). An `account_id` the tenant does not have is a 200 with an
empty page, unlike the runs listing: it is evidence history over an existing gated service, and
nothing of another tenant is ever returned. The rebuild itself has no route.

#### Period-end FX revaluation

Routes `/api/v1/accounting/fx-revaluations` (ADR 0055, #445). A run rolls every monetary foreign
account's functional balance, per branch scope, to the approved `CLOSING` rate dated the period's last
day (`target = round(F x rate, functional minor unit, HALF_EVEN)`, `adjustment = target - functional
balance`) and posts one `REVALUATION` journal per branch scope with an adjustment, dated that day. It needs
no `journal.post_prior_period`. A repeat posts only the difference a later posting made. The run's
evidence (balances, rate, target, adjustment, journal) lives in `fx_revaluation_run` and
`fx_revaluation_line`; the audit row holds identifiers and counts only. Every amount is a plain decimal
string. The run is idempotent and `SERIALIZABLE`; the caller is the request context.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| GET | `/fx-revaluations/preview?fiscal_period_id=` | What a run would do; writes nothing | `fx_revaluation.view` |
| POST | `/fx-revaluations` | Run the revaluation of a period, 201 | `fx_revaluation.run` |
| GET | `/fx-revaluations` | Offset page of runs, filter `fiscal_period_id` | `fx_revaluation.view` |
| GET | `/fx-revaluations/{id}` | One run with a page of its lines (`page`, `size`) | `fx_revaluation.view` |

`POST` takes `{"fiscal_period_id": "..."}` and answers `{run, lines, page, page_size, total_lines}`; a
run reads `id`, `fiscal_period_id`, `run_number`, `revaluation_date`, `functional_currency_code`,
`lines_considered`, `lines_adjusted`, `journals_posted`, `created_at`, `created_by`, and a line
`account_id`, `branch_id`, `currency_code`, `foreign_balance`, `functional_balance`, `closing_rate`,
`target_functional`, `adjustment_functional`, `journal_entry_id` (null when nothing was adjusted). The
preview answers `revaluation_date`, `applicable`, `missing_rate_currencies`, `lines_considered`,
`lines_adjusted` and the lines. Every line also has the account's `account_code` and present
`account_name`. A period that does not exist (or is another
tenant's) is 404 `accounting.fiscal_period_not_found`; one that is `CLOSED`, `LOCKED`, not yet open or
whose last day is after the business date is 409 (`accounting.fiscal_period_closed`,
`accounting.fiscal_period_locked`, `accounting.fiscal_period_not_yet_open`,
`accounting.fx_revaluation_period_not_ended`); a currency with a position and no approved `CLOSING` rate
for the day is 409 `accounting.fx_revaluation_closing_rate_missing`; an adjustment with no `FX_REVALUATION`
account is 422 `accounting.fx_revaluation_account_missing`; an unknown run is 404
`accounting.fx_revaluation_run_not_found`. A position in a suspended or closed branch, or on an account deactivated after the
period ended, is revalued like any other: a `REVALUATION` journal alone is admitted there, and every
ordinary posting still refuses (409 `accounting.branch_not_postable`, 422 `accounting.account_not_postable`).

#### Reference exchange rates and tolerance

Routes `/api/v1/accounting/exchange-rates` and `/api/v1/accounting/exchange-rate-tolerances`
(ADR 0054, #444). A reference rate (a foreign currency, a `DAILY` or `CLOSING` type, a date and the
functional units per one unit) and the approved band a declared rate may differ from it by are each
a request that a second person approves or rejects; only the proposer withdraws, and an approved
rate is never edited (a correction supersedes it). Everything is **tenant-wide**. Every mutation is
idempotent and `SERIALIZABLE`; the caller is the request context, and a body naming an `id`, an
actor or an organisation is 400 `invalid_json`.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| POST | `/exchange-rates` | Propose 1 to 100 rates, all or none, 201; a refusal about one names it as `rates[n]` in `violations` | `exchange_rate.propose` |
| POST | `/exchange-rates/{id}/approve` | Approve; supersedes the rate in force | `exchange_rate.approve` |
| POST | `/exchange-rates/{id}/reject` | Reject with a reason | `exchange_rate.approve` |
| POST | `/exchange-rates/approve` | Approve 1 to 100 pending rates, all or none | `exchange_rate.approve` |
| POST | `/exchange-rates/reject` | Reject 1 to 100 pending rates for one reason, all or none | `exchange_rate.approve` |
| POST | `/exchange-rates/{id}/revoke` | Take an approved rate out of force, with a reason; not by its approver | `exchange_rate.approve` |
| POST | `/exchange-rates/{id}/withdraw` | Withdraw (proposer only) | `exchange_rate.propose` |
| GET | `/exchange-rates` | Offset page, filterable | `exchange_rate.view` |
| GET | `/exchange-rates/{id}` | One rate | `exchange_rate.view` |
| POST | `/exchange-rate-tolerances` | Propose a band, 201 | `exchange_rate_tolerance.propose` |
| POST | `/exchange-rate-tolerances/{id}/approve` | Approve; retires the band in force | `exchange_rate_tolerance.approve` |
| POST | `/exchange-rate-tolerances/{id}/reject` | Reject with a reason | `exchange_rate_tolerance.approve` |
| POST | `/exchange-rate-tolerances/{id}/withdraw` | Withdraw (proposer only) | `exchange_rate_tolerance.propose` |
| POST | `/exchange-rate-tolerances/{id}/retire` | Retire an approved band, with a reason; not by its approver | `exchange_rate_tolerance.approve` |
| GET | `/exchange-rate-tolerances` | Offset page, filter `status` | `exchange_rate.view` |
| GET | `/exchange-rate-tolerances/{id}` | One band | `exchange_rate.view` |

A mutation also needs the views the catalogue pairs with it (a 403 naming the first missing code).

**Balance watch thresholds (#449).** `/api/v1/accounting/balance-watch-thresholds`: the amount, in
the functional currency, above which a tagged suspense or clearing account's balance is counted by
the proof sweep. Same maker-checker shape and idempotent `SERIALIZABLE` mutations as above.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| POST | `/balance-watch-thresholds` | Propose `{"watch_kind", "threshold_amount"}`, 201 | `balance_watch_threshold.propose` |
| POST | `/balance-watch-thresholds/{id}/approve` | Approve; supersedes the one in force | `balance_watch_threshold.approve` |
| POST | `/balance-watch-thresholds/{id}/reject` | Reject with a reason | `balance_watch_threshold.approve` |
| POST | `/balance-watch-thresholds/{id}/withdraw` | Withdraw (proposer only) | `balance_watch_threshold.propose` |
| GET | `/balance-watch-thresholds` | Offset page, filter `status` | `gl_account.view` |
| GET | `/balance-watch-thresholds/{id}` | One threshold | `gl_account.view` |

**Account mapping sets (#518).** `/api/v1/accounting/account-mapping-sets`: a named map from each
account role to one GL account, which a posting names to resolve its rule's role legs (ADR 0061 D2).
A set is proposed as a `DRAFT` with one to 18 mappings, each role at most once. Its author submits
it, a second person approves it, and an approved set is immutable: a change is a new set. Return,
cancel and retire need a reason. Mutations are idempotent `SERIALIZABLE` routes.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| POST | `/account-mapping-sets` | Propose `{"code", "name", "description", "mappings": [{"account_role", "account_id"}]}`, 201 | `account_mapping.propose` |
| PATCH | `/account-mapping-sets/{id}` | Amend a `DRAFT` by its author (`row_version` required; `mappings` replaces all) | `account_mapping.propose` |
| POST | `/account-mapping-sets/{id}/submit` | Submit a `DRAFT`, by its author | `account_mapping.propose` |
| POST | `/account-mapping-sets/{id}/approve` | Approve; not by its creator or submitter | `account_mapping.approve` |
| POST | `/account-mapping-sets/{id}/return` | Return a pending set to draft, with a reason | `account_mapping.approve` |
| POST | `/account-mapping-sets/{id}/cancel` | Withdraw a draft, with a reason (its author, or an approver) | `account_mapping.propose` or `account_mapping.approve` |
| POST | `/account-mapping-sets/{id}/retire` | Retire an approved set, with a reason; not by its approver | `account_mapping.approve` |
| GET | `/account-mapping-sets` | Offset page, filter `status` | `account_mapping.view` |
| GET | `/account-mapping-sets/{id}` | One set | `account_mapping.view` |
| GET | `/account-mapping-sets/{id}/mappings` | The set's role-to-account pairs, each with the account's code and name, offset page | `account_mapping.view` |

**Propose rates.** Body `{"rates": [{"currency_code": "USD", "rate_type": "DAILY", "rate_date":
"dd-MM-yyyy", "rate": "129.5"}]}`: `rate` is a plain decimal **string**, positive, at most 10
integer and 10 fractional digits, never rounded (400 otherwise); at most 100 rates, each for a
different currency, type and date (422 `accounting.exchange_rate_batch_invalid`); the functional
currency has no rate to itself (422 `accounting.exchange_rate_currency_functional`); a second
`PENDING` rate for a key is 409 `accounting.exchange_rate_pending`. The 201 body is `{items}`, one
rate per request item in order: `id`, `currency_code`, `functional_currency_code`, `rate_type`,
`rate_date`, `rate`, `source`, `status` (`PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`,
`SUPERSEDED`, `REVOKED`), `proposed_by`, `proposed_at`, `decided_by`, `decided_at`,
`decision_reason`, `superseded_by_rate_id` (the correction that replaced a superseded rate; null for
one replaced before `V125`), `revoked_by`, `revoked_at`, `revocation_reason` and `row_version`.

**Decide.** `approve` and `withdraw` take no body; `reject` takes `{"reason": "..."}`, required and
at most 500 characters (422 `accounting.exchange_rate_reason_required` /
`..._reason_too_long`), kept on the rate and never in the audit trail. The proposer approving or
rejecting is 403 `accounting.exchange_rate_self_approval`; anyone but the proposer withdrawing is
403 `accounting.exchange_rate_not_the_proposer`; a rate already decided is 409
`accounting.exchange_rate_not_pending`; another tenant's id is 404
`accounting.exchange_rate_not_found`.

**Decide several.** `POST /exchange-rates/approve` takes `{"rate_ids": ["..."]}` and `/reject`
`{"rate_ids": ["..."], "reason": "..."}`: 1 to 100 ids (400 otherwise), each once (422
`accounting.exchange_rate_batch_invalid`). All are decided or none is, and the answer is `{items}` in
the order asked. The rules are the single act's, and a refusal about one rate names it as
`rate_ids[n]` in `violations`.

**Revoke.** `POST /exchange-rates/{id}/revoke` takes `{"reason": "..."}`, required and bounded as a
rejection's. Only an `APPROVED` rate is revoked (409 `accounting.exchange_rate_not_approved`), never
by the person who approved it (403 `accounting.exchange_rate_revoker_is_approver`). Nothing replaces
it: a foreign posting dated that day may then find no reference, and a period whose `CLOSING` rate
was revoked cannot close until another is approved. Journals already posted do not change.

**List.** `GET /exchange-rates?page=0&size=25` newest proposal first, with optional
`currency_code`, `rate_type`, `status` and `from`/`to` (`dd-MM-yyyy`, inclusive, on `rate_date`,
either bound alone; `to` before `from` is 422 `accounting.report_range_invalid`). A malformed
filter is 400 `invalid_parameter`; a page or size out of range is refused.

**Tolerance.** Body `{"currency_code": "USD", "band_bps": 250, "max_rate_age_days": 3}`:
`currency_code` absent or `null` is the tenant default, whose approval turns the posting check on;
`band_bps` is required, 0 to 10000, and `max_rate_age_days` 0 to 31 (default 0), else 422
`accounting.exchange_rate_tolerance_invalid`. The response carries `id`, `currency_code`,
`band_bps`, `max_rate_age_days`, `status` (`PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`,
`RETIRED`), `proposed_by`, `proposed_at`, `decided_by`, `decided_at`, `decision_reason`,
`retired_by`, `retired_at`, `retirement_reason` (null for a band its successor replaced) and
`row_version`. `retire` takes `{"reason": "..."}`, required (422
`accounting.exchange_rate_tolerance_reason_required`). The second-person rules are the rates' with the
`accounting.exchange_rate_tolerance_*` codes, and the person who approved a band cannot retire it or
approve its replacement (403 `accounting.exchange_rate_tolerance_retirer_is_approver`); retiring a
band that is not approved is 409 `accounting.exchange_rate_tolerance_not_approved`. **No non-admin
role holds a tolerance code.**

**Chart templates (#523).** A pack offers a chart of accounts; a tenant adopts one once, before
its chart has an account, by maker-checker. Materialise the fiscal calendar first: approved
accounts with no fiscal year block the business-date advance. See
`docs/operations/chart-template-adoption.md`.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| GET | `/chart-templates` | Offset page of the active, effective templates of the tenant's pack | `gl_account.view` |
| GET | `/chart-templates/{id}/accounts` | Preview, `language_code` required, offset page; another pack's template is 404 | `gl_account.view` |
| GET | `/chart-template-adoptions` | Offset page of the tenant's requests, filter `status` | `gl_account.view` |
| GET | `/chart-template-adoptions/{id}` | One request | `gl_account.view` |
| POST | `/chart-template-adoptions` | Request: `{"chart_template_id", "language_code"}`; 201 | `chart_template.adopt` |
| POST | `/chart-template-adoptions/{id}/approve` | Create the whole chart in one transaction; the answer carries `account_count` | `chart_template.approve` |
| POST | `/chart-template-adoptions/{id}/reject` | `{"reason"}` | `chart_template.approve` |
| POST | `/chart-template-adoptions/{id}/withdraw` | Requester only | `chart_template.adopt` |

The platform reads the global reference data of every pack, from the platform context, under
`regulatory_pack.view`: `GET /api/v1/platform/chart-templates` (`pack_id`, `status`), `.../{id}`,
`.../{id}/accounts` (every language) and `GET /api/v1/platform/reporting-lines` (`pack_id`
required, `scheme`, `statement_code`, `as_of`). Templates have no write route.

Refusals: 409 `accounting.chart_template_not_active`, `accounting.chart_template_too_large`,
`accounting.chart_not_empty`, `accounting.chart_template_adoption_exists`,
`accounting.chart_template_adoption_not_pending`, `accounting.chart_template_line_missing`; 422
`accounting.chart_template_not_in_pack`, `accounting.chart_template_language_unavailable`,
`accounting.gl_account_unclassified`; 403
`accounting.chart_template_adoption_self_approval` and `..._not_the_maker`.

**Account classification (#521).** An account is classified to the reporting lines of the tenant's
pack in force, under the schemes `CASH_FLOW`, `EQUITY_COMPONENT` and `RETURN_LINE` (one row per
scheme and return form, ADR 0061 D6). A tenant with no pack in force gets empty pages.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| GET | `/gl-accounts/{id}/classifications` | Offset page of the account's rows, each with `line_code`, `labels` and `in_force` | `gl_account.view` |
| PUT | `/gl-accounts/{id}/classifications` | Replace the whole set: `{"classifications": [{"scheme", "statement_code", "reporting_line_id"}], "expected_reporting_line_ids"?}` | `gl_account.update` |
| GET | `/classifications/reporting-lines` | Offset page of the pack's lines, filters `scheme`, `statement_code` | `gl_account.view` |
| GET | `/classifications/requirements` | `{"pack_bound", "required_schemes"}` | `gl_account.view` |
| GET | `/classifications/incomplete` | Offset page of postable live accounts lacking a line, filter `scheme` | `gl_account.view` |

A draft is classified by its author; a submitted or cancelled account answers 409
`accounting.gl_account_not_amendable`, and a non-empty set for a tenant with no pack 409
`accounting.classification_pack_missing` (an empty set still clears the rows). A line that is not
the pack's is 422 `accounting.classification_line_invalid`, a scheme that does not apply to the
account, or an equity account on a cash and cash equivalents line, 422
`accounting.classification_not_applicable`, a repeated scheme and statement code 422
`accounting.classification_invalid` (more than 50 items is a 400), and a missing required scheme,
here or at the account's submission or approval, 422 `accounting.gl_account_unclassified`.

`expected_reporting_line_ids` lists the `reporting_line_id` of every row the account was read with (empty for none).
When the rows are no longer those, the set is refused with 409 `accounting.gl_account_classifications_changed`, so
two people never overwrite each other. Without it the set replaces whatever is there.

A classification of a replaced line is read as its replacement: `reporting_line_id`, `line_code`
and `labels` are those of the row with the same pack, scheme, statement code and line code in force
today, and the report and the approval check count it. With no such row, the stored line is shown
with `in_force` false and the account is unclassified. A migration that changes or merges line
codes repoints the classifications itself.

#### Opening balances (#520)

`/api/v1/accounting/opening-balances` opens a tenant's books at go-live (ADR 0061 D4, W3). A maker
prepares one batch per tenant, by lines or by CSV. A second person's approval posts one `OPENING`
journal per branch, dated the batch's `opening_date`, and the batch is `POSTED`. A batch is refused
once any other journal exists for the tenant. Only a reversal before trading undoes it, through the
break-glass `opening_balance.reverse`. Mutations are idempotent `SERIALIZABLE` routes. The list and
the lines are offset pages. Dates are `dd-MM-yyyy`; amounts and rates are plain decimal strings.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| GET | `/opening-balances` | Offset page, filter `status` | `opening_balance.view` |
| GET | `/opening-balances/{id}` | One batch with `total_debit`, `total_credit`, `line_count` and the `journals` its approval posted | `opening_balance.view` |
| GET | `/opening-balances/{id}/readiness` | What submitting a `DRAFT`, or approving a waiting batch, would refuse now: `{"ready", "problems": [{"code", "detail", "line_number"}]}`; 409 for any other batch | `opening_balance.view` |
| GET | `/opening-balances/{id}/lines` | The batch's lines, each with the account's code and name, offset page | `opening_balance.view` |
| POST | `/opening-balances` | Create a `DRAFT` `{"opening_date"?, "description"?}`, 201 | `opening_balance.prepare` |
| PATCH | `/opening-balances/{id}` | Amend a `DRAFT` by its maker: `{"row_version", "opening_date"?, "description"?}` | `opening_balance.prepare` |
| PUT | `/opening-balances/{id}/lines` | Replace a `DRAFT`'s lines: `{"row_version", "lines": [...]}` (1 to 2,000 lines) | `opening_balance.prepare` |
| POST | `/opening-balances/{id}/import` | Replace a `DRAFT`'s lines from a CSV: `{"row_version", "csv"}` (at most 524,288 characters) | `opening_balance.prepare` |
| POST | `/opening-balances/{id}/submit` | Submit a `DRAFT` by its maker; the batch is judged now | `opening_balance.prepare` |
| POST | `/opening-balances/{id}/approve` | Approve by a second person; posts the journals, 200 with `journals` | `opening_balance.approve` |
| POST | `/opening-balances/{id}/reject` | Return a pending batch to `DRAFT`: `{"reason"}`, required | `opening_balance.approve` |
| POST | `/opening-balances/{id}/withdraw` | Take a waiting batch back to `DRAFT` by its maker: `{"row_version"?}` | `opening_balance.prepare` |
| POST | `/opening-balances/{id}/cancel` | Withdraw a `DRAFT` by its maker: `{"reason"?}` | `opening_balance.prepare` |
| POST | `/opening-balances/{id}/cancel-stranded` | Cancel a `DRAFT` whose maker can no longer act: `{"reason"}`, break-glass | `accounting_draft.cancel`, `opening_balance.view` |
| POST | `/opening-balances/{id}/reverse` | Reverse a `POSTED` batch before trading: `{"reason"}`, break-glass; 200 with `journals` | `opening_balance.reverse` |

**A line.** `{"branch_id"?, "account_id", "currency", "side": "DEBIT" | "CREDIT", "amount",
"exchange_rate"?, "subledger_item_count"?}`. An absent `branch_id` is head office. The account is
`ACTIVE`, postable, and admits the `OPENING` entry type: `INTER_BRANCH` does not. A functional
line's rate is one. A line's currency is its account's. A batch names each account once per
branch.

**The CSV.** The first line is exactly `account_code,branch_code,currency,direction,amount,
exchange_rate,subledger_item_count`. An empty `branch_code` is head office and an empty rate is one.
The file is a JSON string field, so a double quote anywhere is refused rather than read. Row 1 is
the header, and any row error refuses the whole file, naming the rows and codes, never the cell.

**The batch.** The response is `{id, opening_date, description, functional_currency_code, status,
status_reason, created_by, submitted_by, submitted_at, decided_by, decided_at, posting_request_id, reversed_by,
reversed_at, reversal_posting_request_id, row_version, total_debit, total_credit, line_count}`, with
`journals` (each `journal_entry_id`, `entry_number` and `branch_id`) on approve and reverse.
`total_debit` and `total_credit` are strings, in the functional currency, computed from the lines.

**Errors.** Each refusal carries a stable `code` and a detail with no amount, cell or reason text.

| Status | Code | When |
| --- | --- | --- |
| 404 | `accounting.opening_batch_not_found` | An unknown id, or another tenant's |
| 409 | `accounting.opening_batch_exists` | The tenant already has a `DRAFT`, `PENDING_APPROVAL` or `POSTED` batch |
| 409 | `accounting.opening_batch_stale` | `row_version` is not the batch's |
| 409 | `accounting.opening_batch_not_editable` | The batch is not a `DRAFT` (amend, lines, import, submit) |
| 409 | `accounting.opening_after_first_journal` | Another journal exists for the tenant, at submission, at approval or at reversal |
| 409 | `accounting.opening_currency_changed` | The functional currency changed under the batch |
| 422 | `accounting.opening_lines_invalid` | A line is refused; the detail names rows and codes |
| 422 | `accounting.opening_import_invalid` | A CSV row is refused; the detail names rows and codes |
| 422 | `accounting.opening_batch_too_large` | More than 2,000 lines (a CSV; a JSON body is a 400 `validation_failed`) |
| 422 | `accounting.opening_batch_empty`, `accounting.opening_batch_unbalanced` | Fewer than two lines; functional totals differ |
| 422 | `accounting.opening_date_not_before_business_date` | The date is not strictly before the business date |
| 422 | `accounting.opening_subledger_detail_unavailable` | A control account whose product detail provider does not exist yet (ADR 0061 B5) |
| 422 | `accounting.opening_subledger_detail_mismatch` | Control-account lines differ from the owner's totals |
| 422 | `accounting.opening_reject_reason_required`, `accounting.opening_reversal_reason_required` | A reason is missing |
| 422 | `accounting.opening_journal_not_reversible` | An `OPENING` journal reversed on its own, through the generic route |
| 403 | `accounting.opening_batch_not_the_maker` | A maker act by another person |
| 403 | `accounting.opening_batch_self_approval` | The maker or the submitter approves or rejects |
| 403 | `accounting.opening_batch_self_reversal` | The approver reverses the batch |

#### Surplus appropriations (#524)

`/api/v1/accounting/surplus-appropriations` appropriates a closed year's surplus after the AGM
(ADR 0061 D11, W5). A maker prepares and submits a request; another person approves it, which
posts one head-office `APPROPRIATION` journal debiting retained earnings and crediting each line's
account. Every mutation is `@IdempotentMutation(SERIALIZABLE)`.

| Method | Path | Purpose | Permission |
| --- | --- | --- | --- |
| GET | `/surplus-appropriations` | Offset page, filter `status`, without lines | `appropriation.view` |
| GET | `/surplus-appropriations/{id}` | One, with its `lines` (each with the account's code and name), the `journal` its approval posted and, until it is posted, its `limits` | `appropriation.view` |
| POST | `/surplus-appropriations` | Prepare a `DRAFT`, 201; `dividend` (`gl_account_id`, `amount`) sets money aside for the members' dividend (#559) | `appropriation.prepare` |
| PUT | `/surplus-appropriations/{id}` | Replace a `DRAFT` by its maker (`row_version`) | `appropriation.prepare` |
| POST | `/surplus-appropriations/{id}/submit` | Submit a `DRAFT` by its maker | `appropriation.prepare` |
| POST | `/surplus-appropriations/{id}/cancel` | Withdraw a `DRAFT`, `{"reason"?}` | `appropriation.prepare` |
| POST | `/surplus-appropriations/{id}/cancel-stranded` | Cancel a `DRAFT` whose maker can no longer act: `{"reason"}`, break-glass | `accounting_draft.cancel`, `appropriation.view` |
| POST | `/surplus-appropriations/{id}/approve` | Approve and post, `{"reason"?}` | `appropriation.approve` |
| POST | `/surplus-appropriations/{id}/reject` | Back to `DRAFT`, `{"reason"}` | `appropriation.approve` |
| POST | `/surplus-appropriations/{id}/reverse` | Reverse, `{"reason", "posting_date"?}`; 409 `accounting.appropriation_has_dividend` while a dividend rests on it | `journal.reverse`, `appropriation.view` |

The body of a draft is `{"year_end_date", "agm_date", "posting_date", "surplus_source",
"declared_net_surplus"?, "statutory_reserve_amount"?, "transfers"?: [{"gl_account_id",
"amount"}], "narrative"?}` (dates `dd-MM-yyyy`, amounts decimal strings, at most 20 transfers).
`surplus_source` is `LEDGER` (read from the year-end close) or `DECLARED` (only for a year on or
before the opening balances' date; `declared_net_surplus` may be negative). The answer adds
`net_surplus`, `status`, `lines`, `minimum_percent` and `pack_version_id` (both null until
posted), and `journal` on approve and reverse. `limits`, on a detail read of a draft or a pending
one, is `{"minimum_percent", "minimum_reserve", "retained_earnings"}` as things stand now: the
least the statutory reserve must take of the surplus the ledger now holds, which may differ from the
saved `net_surplus`, and the most all lines may take together. A figure nobody can give yet is
`null` (the pack sets no minimum on the posting date, or no account is designated).

**Errors.** Each refusal carries a stable `code` and a detail with no amount or reason text.

| Status | Code | When |
| --- | --- | --- |
| 404 | `accounting.appropriation_not_found` | An unknown id, or another tenant's |
| 409 | `accounting.appropriation_year_not_closed` | The year is not closed, or a date in the fiscal calendar is not a year's last day |
| 409 | `accounting.appropriation_surplus_not_in_ledger` | `LEDGER` for a year the opening balances cover and the ledger posted no closing journal for |
| 409 | `accounting.appropriation_surplus_changed` | The year's surplus changed since submission |
| 409 | `accounting.appropriation_declared_year_overlaps` | A `DECLARED` year end outside the fiscal calendar is less than twelve months from a posted appropriation's |
| 409 | `accounting.appropriation_exists` | The year already has a posted appropriation |
| 409 | `accounting.appropriation_has_dividend` | A dividend that is not cancelled or reversed rests on it (#559) |
| 409 | `accounting.appropriation_exceeds_retained_earnings` | The lines exceed retained earnings |
| 409 | `accounting.appropriation_stale`, `accounting.appropriation_transition_not_allowed` | `row_version` or status does not fit |
| 409 | `regulatory.binding_missing`, `regulatory.pack_version_missing`, `regulatory.parameter_missing`, `regulatory.pack_version_content_mismatch` | No verified pack value on the posting date |
| 409 | `accounting.statutory_reserve_account_missing`, `accounting.retained_earnings_account_missing` | No account is designated |
| 409 | `accounting.business_date_unavailable`, `accounting.functional_currency_unavailable` | The tenant is not set up |
| 404 | `accounting.gl_account_not_found` | A transfer names no account of the tenant |
| 422 | `accounting.reserve_transfer_below_minimum` | The statutory line is below the pack's minimum |
| 422 | `accounting.appropriation_dates_invalid`, `_lines_invalid`, `_surplus_source_invalid`, `_declared_surplus_not_allowed`, `_narrative_too_long` | The request does not fit |
| 422 | `accounting.appropriation_reject_reason_required`, `_reversal_reason_required`, `accounting.reason_too_long`, `accounting.reversal_date_before_original` | A reason is missing or too long, or the date precedes the journal |
| 422 | `accounting.appropriation_journal_not_reversible` | The journal reversed through the generic route |
| 403 | `accounting.appropriation_not_the_maker`, `_self_approval`, `_self_reversal`, `accounting.authority_limit_exceeded`, `accounting.system_actor_refused` | |

A year with a posted appropriation cannot be reopened (409
`accounting.fiscal_year_appropriated`).

#### Reports

Base path `/api/v1/accounting/reports` (ADR 0051, decision 9). Read-only, `accounting_report.view`,
and **branch-aware**: with `branch_id` the caller needs the view at that branch, without it
tenant-wide, and the check runs before the branch is looked up, so a branch-scoped caller gets one
identical 403 (`Missing permission: accounting_report.view.`) for an unknown branch, another
branch, a suspended branch and the unfiltered report; only a tenant-wide caller learns, as 422
`accounting.branch_not_in_organisation`, that a branch is not the tenant's. The seeded
`BRANCH_MANAGER` holds the view at its own branch, so it reads its own `ACTIVE` branch's reports.
The routes carry no `@PreAuthorize` gate, and the caller is always the active context.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/trial-balance` | Every account with a balance over a period or a window |
| GET | `/gl-accounts/{id}/ledger` | One account's lines, oldest first, with running balances |
| GET | `/account-rollup` | The chart beneath a root with each node's own and subtree movement |
| GET | `/balance-sheet` | Assets, liabilities, equity and current earnings as of a date |
| GET | `/income-statement` | Income, expenses and net income over a period or a window |
| GET | `/cash-flow-statement` | Indirect-method cash flow over a period or a window (#526) |
| GET | `/changes-in-equity` | Equity by component over a period or a window (#526) |

A **balance-sheet** line adds `account_currency_code`, `account_currency_signed_amount` and
`account_currency_amount` (ADR 0053): the account's balance in its own currency, signed and as the
statement presents it, equal to `signed_amount` and `amount` for a functional-currency account, and
the sheet names its `functional_currency_code`. A line is shown when **either** its functional or
its own-currency balance is non-zero, so a foreign account whose functional balance has revalued
to nil still appears; the section totals, `current_earnings` and the balanced proof stay
functional. An **income-statement** line has none of these fields: a statement of performance
stays functional, in the `functional_currency_code` it names. The roll-up is
`{functional_currency_code, branch_id, fiscal_period_id, from_date, to_date, items}`: the window it
was read over, which a named period's caller may not otherwise know.

##### Account balance

`GET /api/v1/accounting/gl-accounts/{id}/balance` (ADR 0053 decision 9) returns one account's
signed balance as of the tenant's **business date** (never a caller's date):
`{account_id, branch_id, as_of_date, functional_currency_code, balance_signed,
account_currency_code, account_currency_balance_signed}`, both figures plain decimal strings from
one checkpoint-plus-delta read in one snapshot. It needs `accounting_report.view`, branch-aware
like the reports (tenant-wide without `branch_id`, at that branch with one, asked before the branch
is looked up, so an unknown and a forbidden branch are the same 403); an unknown account (or
another tenant's) is 404 `accounting.gl_account_not_found` and a branch that is not the tenant's
422 `accounting.branch_not_in_organisation`, both for a caller the view already admits. An account
the chart holds in any state, a header or a `CANCELLED` draft included, reads a zero balance, as
the account ledger does, not a 404. A business date that is not initialised is 409
`accounting.business_date_unavailable`. It is not a
field of the chart's `gl_account.view` detail, carries no `@PreAuthorize` gate, adds no permission
code, and is rate-limited by `tenant-read`.

**Cash flow and changes in equity** (#526). Both take the window of the income statement, plus
`branch_id`, `language_code` (one of the pack's languages; the pack's default when omitted, else
422 `accounting.statement_language_unavailable`, also when a line has no label in it) and
`comparative`. Lines are the reporting lines of the tenant's pack in force, every line shown (the
line's sign is not used); the response names `pack_version_id` and `language_code`, not accounts.

- **Cash flow:** `opening_cash`, `net_income` (equal to the income statement's),
  `opened_earnings` (income less expense that arrived in `OPENING` journals), `net_surplus`, the
  unrealised exchange differences, the `operating`, `investing` and `financing` sections,
  `exchange_effect_on_cash`, `net_change_in_cash` and `closing_cash`. An inflow is positive.
- **Changes in equity:** one column per `EQUITY_COMPONENT` line, `unclosed_earnings` and `total`,
  each with `opening`, `surplus`, `year_end_close`, `appropriation`, `other_movements` and
  `closing`; `total.closing` is assets less liabilities.
- `covers_from` is the first date the movements cover: `from`, or the day after a posted opening
  balance dated inside the window. It is null when no day is left: the books opened on the window's
  last day or after it, or the window is empty. `books_opened_on` is that batch's date.
- Refusals: 409 `accounting.classification_pack_missing` (no pack); 422
  `accounting.statement_accounts_unclassified`, naming up to 50 codes (see
  `GET /accounting/classifications/incomplete`); 422 `accounting.classification_not_applicable`
  on the cash flow, naming the codes, when an equity account with figures is stored on a cash line
  (classification refuses it; reclassify the account); 409 `accounting.cash_flow_unreconciled` or
  `accounting.changes_in_equity_unreconciled` when the figures do not tie out.
- **Limits.** The layout follows no instrument read for this release (unverified). Realised
  exchange differences and disposal results stay in operating activities; a manual non-cash
  journal between accounts of two sections shows as an outflow of one and an inflow of the other;
  interest and dividends are not disclosed separately. An open period's figures still change, and
  a comparative and a past window use the **current** classification, so reclassifying an account
  changes past statements. A comparative is the same calendar dates a year earlier, which a 4-4-5
  or 13 x 4-week fiscal year does not end on: its comparative window can then miss the prior year's
  close and a day of its activity.

**Comparatives** (#526). `comparative=true` on the balance sheet, the income statement and the two
statements above adds `comparative`, the same figures a year earlier: a balance sheet at the same
date a year earlier (a month-end stays a month-end), a window from the day after the date a year
before its eve to the date a year before its end, which may be empty (nil figures). It names no
fiscal period. Before go-live it is nil, and `books_opened_on` (the date of the posted opening
balances, null when there are none) says why on all four; those over a window also carry
`covers_from`, its first day the books cover, null when they cover none of it.

**Windows and dates.** Dates are strict `dd-MM-yyyy` (an ISO or impossible date is 400
`invalid_parameter`, a missing required one 400 `missing_parameter`). The trial balance, roll-up
and income statement take **either** `fiscal_period_id` **or** `from` and `to`, never both and not
neither (422 `accounting.report_scope_invalid`; an unknown period is 404
`accounting.fiscal_period_not_found`); a window is both ends included and at most 366 days,
however it is named (422 `accounting.report_range_too_wide`; `to` before `from` is 422
`accounting.report_range_invalid`). The ledger requires `from` and `to`; the balance sheet takes
`as_of`. All take an optional `branch_id`; the roll-up also an optional `root_account_id` (404
`accounting.gl_account_not_found` for one the tenant does not have).

**Money.** Every amount is a plain decimal **string**, typed `string` in the OpenAPI document,
exactly as computed and never rescaled (`"-125.500000"`). Every amount is in the functional
currency except the `account_currency_*` fields beside them (ADR 0053): the same figure in the
account's own currency, named by the line's or page's `account_currency_code`, always present and
equal to the functional figure for a functional-currency account. A report that has such fields
also names its `functional_currency_code`, and its totals stay functional only (no total adds two
currencies). `*_signed` fields are signed, debit positive and credit negative;
`debit_movement`, `credit_movement`, `closing_debit` and `closing_credit` are not. The trial balance and the balance sheet are proven
balanced before they are returned (`balanced` is always `true`; an unbalanced ledger is refused,
409 `accounting.trial_balance_unbalanced` for the trial balance and
`accounting.balance_sheet_unbalanced` for the sheet). Amounts keep the ledger's stored scale and
a zero may print as `"0"`, so a client parses decimals and never compares strings. The balance
sheet's `current_earnings` is
**profit since the last year-end close** (#370): a closed year's income and expense sit in the
retained-earnings equity account, so only what has been earned since is current earnings, and a
tenant that has never closed a year reports its profit since inception. The roll-up and the
statements are single documents sized by the tenant's chart (itself listed by the paginated
`/gl-accounts`), not listings, so they carry no page.

**Trial balance.** The report adds `functional_currency_code`, and each line adds
`account_currency_code`, `account_currency_opening_signed`, `account_currency_debit_movement`,
`account_currency_credit_movement` and `account_currency_closing_signed`, the same four figures in
the account's own currency (always present; equal to the functional ones for a functional-currency
account). `total_debit` and `total_credit` stay functional: no total adds two currencies. A line is
left out only when **both** openings are zero and it did not move, so a foreign account holding its
currency at a zero functional balance is still listed.

**Ledger walk.** The page is `{account_id, account_code, account_name, account_class, branch_id,
from_date, to_date,
functional_currency_code, account_currency_code, opening_signed, account_currency_opening_signed,
movements, closing_signed, account_currency_closing_signed, next_cursor}` with `size` 1 to the
platform maximum (anything else is 400 `invalid_parameter`, from the platform's pagination check).
A movement adds `account_currency_debit` and `account_currency_credit` (its amount in the
account's own currency on its side, `"0"` on the other) and
`account_currency_running_balance_signed`. `next_cursor` is **opaque and HMAC-sealed**
(`finaxis.accounting.ledger-cursor.secret`): it carries both running balances, so a client never
supplies one, and it is bound to the caller, the account, the branch and the window. Its format
changed with the own-currency balance (purpose label `finaxis.accounting.ledger-cursor.v2`): a
cursor issued before that release is 422 `accounting.report_cursor_invalid`, answered by
restarting from the first page. A cursor that
is forged, expired or issued to another actor or for another account, branch or window is 422
`accounting.report_cursor_invalid`; a walk the ledger outran (a line recorded behind the cursor
since the previous page read) is 422 `accounting.report_cursor_stale`, and either is answered by
restarting from the first page. Each page seals its own snapshot, and the refusals never echo the
token.

**Rate limit.** The reports and the journal search (`GET /api/v1/accounting/journals`, the search
only; a journal's detail and lineage stay `tenant-read`) share the `accounting-report` policy, 60 a
minute per user and tenant by default (`FINAXIS_RATE_LIMIT_ACCOUNTING_REPORT_*`), ordered before
`GET /api/v1/**`: see [rate limiting](../architecture/rate-limiting.md).

##### Trial-balance export

`GET /api/v1/accounting/reports/trial-balance/export` (ADR 0051, owner decision Q4; the only
accounting export) takes exactly the trial balance's parameters (`fiscal_period_id`, or `from` and
`to`, and an optional `branch_id` and `exclude_closing_journals`) and returns the same report as
`text/csv; charset=UTF-8` (RFC 4180, CRLF records, a header row, `Content-Disposition: attachment;
filename="trial-balance-<from>-<to>.csv"` with `dd-MM-yyyy` dates, `Cache-Control: no-store`).
Columns, in order: `account_id`, `account_code`, `account_name`, `account_class`,
`opening_signed`, `debit_movement`, `credit_movement`, `closing_signed`, `closing_debit`,
`closing_credit`, then, appended (ADR 0053), `account_currency_code`,
`account_currency_opening_signed`, `account_currency_debit_movement`,
`account_currency_credit_movement` and `account_currency_closing_signed`; amounts are the JSON
report's plain decimal strings, never rescaled: six functional amounts (`opening_signed` to
`closing_credit`) and four own-currency amounts (the last four columns). The file has no
report-level fields, so the functional currency is named by the JSON report's
`functional_currency_code`. The row cap and the audit row are unchanged. A text cell (code, name)
starting with `=`, `+`, `-`, `@`, TAB or CR is prefixed with a single quote, and one holding a
comma, quote or line break is RFC 4180 quoted.

It needs **`accounting_report.export`**, which `accounting_report.view` does not imply, and the
view the catalogue pairs with it, checked first and branch-aware like the reports (with `branch_id`
at that branch, otherwise tenant-wide; one identical 403 `Missing permission:
accounting_report.export.` for a branch-scoped caller for an unknown branch, another branch and the
unfiltered export). The `PLATFORM` organisation is refused. A trial balance with more accounts than
`finaxis.accounting.report-export-max-rows` (`FINAXIS_ACCOUNTING_REPORT_EXPORT_MAX_ROWS`, default
10,000, at most 100,000) is refused whole with 400 `accounting.report_export_too_large` before any
body is written, never truncated; the 366-day window and the other refusals are the report's. Each
export writes one `accounting_report.export` audit row (`MEDIUM`; `fromDate`, `endDate`,
`lineCount`, never a cell); a permission or scope refusal writes none, while an over-cap refusal
writes one `FAILURE` row of the same action (with the actual `lineCount`). The route always
answers `text/csv` whatever the `Accept` header says, and an error is
`application/problem+json`. Name a `branch_id` to shrink an over-cap export: a narrower window
seldom removes rows, since every account with an opening balance appears. It is rate-limited by `tenant-export` (5 a
minute), ordered before the reports rule.

## Maker-Checker Tenant Onboarding

Tenant onboarding is a platform workflow:

1. A maker creates a draft with `POST /api/v1/platform/tenants`.
2. The maker submits it with `POST /api/v1/platform/tenants/{tenant_id}/submit`.
3. A different checker approves, rejects, or returns it for changes. A returned tenant is a draft
   again: the maker amends it with `PATCH` and resubmits it, and the checker's reason is readable
   as `status_reason` on the tenant detail (see
   [Return tenant for changes](#return-tenant-for-changes)). A rejected tenant stays rejected:
   `REJECTED` is terminal and its tenant code stays reserved (#172, ADR 0037).
4. Approval returns 202 and queues asynchronous initial-administrator bootstrap.
5. Failed bootstrap can be retried with
   `POST /api/v1/platform/tenants/{tenant_id}/bootstrap/retry`.

The maker-checker rule is enforced by the application service: the actor who requested or
submitted a tenant draft cannot approve, reject or return it
(`lifecycle.approver_is_tenant_maker`), anyone who amended the draft can neither approve nor
reject it (`lifecycle.approver_is_tenant_modifier`), and neither can the platform user whose own
account the draft names (by email) as its initial administrator, because the bootstrap approves that
administrator's membership in the approver's name and nobody may approve their own membership. That
refusal is 403 with code `lifecycle.approver_is_initial_administrator`, returned before any state
change (the tenant stays `PENDING_APPROVAL`), and writes a `DENIED`, `HIGH` audit row (action
`organisation.approve`, reason the code) in its own transaction like the other tenant refusals (#156); if
no account exists yet for the administrator email there is nothing to compare. Self-approval
returns 403:

```json
{
  "type": "urn:finaxis:problem:lifecycle.approver_is_tenant_maker",
  "title": "Forbidden",
  "status": 403,
  "detail": "The checker cannot be the tenant's requester or submitter.",
  "instance": "/api/v1/platform/tenants/11111111-1111-7111-8111-111111111111/approve",
  "code": "lifecycle.approver_is_tenant_maker",
  "request_id": "019f7d45-f87d-7b55-9a68-208779281375"
}
```

### Platform checker while a tenant has no approvers of its own

The bootstrap administrator is the maker of every invitation and branch the new tenant creates, so
nobody inside it can approve them. A platform administrator can, as an audited checker
([ADR 0028](../adr/0028-platform-checker-for-first-tenant-approvals.md)):

1. the tenant administrator creates and submits a branch (`POST /api/v1/branches`,
   `POST /api/v1/branches/{branch_id}/submit`);
2. a platform administrator activates it
   (`POST /api/v1/platform/tenants/{tenant_id}/branches/{branch_id}/activate`);
3. the tenant administrator invites the second person (`POST /api/v1/tenant/users`);
4. a platform administrator approves the invitation
   (`POST /api/v1/platform/tenants/{tenant_id}/memberships/{membership_id}/activate`).

There are two separate bounds, one per kind of item, and each answers **409
`lifecycle.platform_checker_closed`** without changing anything once exceeded:

- **membership activate** works only while the tenant has no `ACTIVE` membership that the system
  actor did not create (the bootstrap administrator does not count);
- **branch submit, activate and return as a checker** work only while the tenant has no `ACTIVE`
  branch that the system actor did not create (the bootstrap head office does not count). A
  platform **withdrawal** of one's own pending branch is not bounded.

The two do not depend on each other, so the four steps above all pass: step 2 does not close the
membership bound, and step 4 does not need a branch bound. Only `ACTIVE` rows count, so suspending
or revoking them reopens the route; a membership approved for a user with no Keycloak identity
stays `PENDING_APPROVAL` (202) until the identity job activates it, during which the bound is still
open. Creating a branch draft through the platform route and the tenant's own approvers are not
bounded. If a tenant loses its only approver while its own members stay `ACTIVE`, that is a support
matter.

Tenant users still cannot approve their own invitations or activate their own branches (403). A
platform administrator cannot approve what it created, its own membership, or a branch it
submitted. The approval is attributed to the platform actor in the tenant's audit log, with
`checkerScope = PLATFORM` in the `user.approve` metadata and, for a branch, a
`branch.submit_as_platform_checker` row on submission, a `branch.activate_as_platform_checker` row
on activation and a `branch.return_for_changes_as_platform_checker` row for a branch it returned. A
membership approved this way raises the same activation event as a tenant approval.

Approval creates the durable tenant prerequisites atomically and queues the bootstrap. The
bootstrap state is exposed on `TenantDetailResponse.bootstrap_status`:

```text
DRAFT -> PENDING_ACTIVATION -> QUEUED -> PROVISIONING_IDENTITY -> COMPLETED
```

`FAILED` records a `bootstrap_failure_code` and allows retry through
`tenant.bootstrap_retry`. Only the bootstrap administrator's own failure sets it: another
invitee's failed Keycloak job fails that user's dispatch alone, and a `COMPLETED` record is never
overwritten by a `FAILED` write. Records the earlier behaviour wrongly failed are found with
[the false-FAILED report](../operations/bootstrap-false-failed-report.md).

`bootstrap_failure_code` is a **closed code**, never free text: `null` when no attempt failed,
otherwise one of `IDENTITY_PROVIDER_FAILED` (the identity provider could not be reached, refused the
call or is not enabled), `CONFLICT` (a username already in use, a membership already held, a state
conflict), `NOT_FOUND` (a record the bootstrap needs is missing), `INVALID_STATE` (an internal
invariant or precondition failed, such as a rejected transition or state), `DATABASE_ERROR` (the
database refused a read or write) or `UNEXPECTED` (anything else). The code is chosen from the
exception's type, never its message, and a database `CHECK` (`V24`) refuses any other value. It is
published as an `enum` in the OpenAPI schema. Tenant members holding `tenant.view` read it on
`GET /tenant`, and platform operators on the platform tenant routes, so the exception text (which
can carry SQL, identity-provider output or an email address) is deliberately in no response. The
`ERROR` log line the recorder writes holds the organisation id, the code, the exception and
root-cause class names and the stack frames, never an exception message; the job handlers hand
JobRunr, for the failures they catch, only the closed code or the exception class name (no message;
no cause but a message-free `InterruptedException` where the original had one) and
`ApiExceptionHandler` logs the class and frames only. A failed Keycloak or invite job stores the
closed code and the exception class name in `identity_dispatch_log.last_error`, never the message.
Rows written before that change keep the raw message; no API returns either. A failed
`tenant.bootstrap_retry` also writes an audit row with the code and the exception class name only
(never the message); the failed `user.keycloak_provisioning` audit row carries the exception class
name but no code. See [tenant provisioning](../operations/tenant-provisioning.md).

Successful initial-administrator bootstrap durably creates or resolves:

- the initial administrator application user record;
- a Keycloak user provisioning request with `send_keycloak_invite = true`;
- an optional application-invite dispatch when `send_application_invite = true`;
- the head-office branch assignment;
- the `TENANT_ADMIN` role assignment.

The mechanics follow the reference FSM and event pipeline:
`eventFactory -> outbox -> JobRunr`. See the
[transactional outbox](../architecture/transactional-outbox.md).

## Safe Error Disclosure

Public error details must be safe, stable, and non-sensitive. They may identify validation
fields, public problem codes, invalid state transitions, missing active context, and retry
guidance. They must not disclose bearer tokens, signed context tokens, session cookies, raw
authorization headers, password-like values, Keycloak admin details, or internal SQL
errors.

Tenant and branch isolation takes precedence over diagnostic precision. Cross-tenant and
cross-branch resource lookups should use the existing `ResourceNotFoundException` pattern where
confirming existence would leak data. A caller who lacks permission to operate on a resource gets
a safe 403; a caller who should not know the resource exists gets a safe 404.

## Deeper References

- [API governance](../architecture/api-governance.md)
- [API versioning](../architecture/api-versioning.md)
- [Rate limiting](../architecture/rate-limiting.md)
- [Audit logging](../architecture/audit-logging.md)
- [FSM transitions](../architecture/fsm-transitions.md)
- [Active organisation context](../security/active-organisation-context.md)
- [Production hardening](../security/production-hardening.md)
- [ADR 0001: active organisation context](../adr/0001-active-organisation-context-transport.md)
- [ADR 0003](../adr/0003-api-governance-rate-limiting-versioning-pagination.md)
- [ADR 0004](../adr/0004-membership-activation-notification-pipeline.md)
- [ADR 0009: tenant settings auth boundary](../adr/0009-tenant-settings-scope-and-authn-boundary.md)
