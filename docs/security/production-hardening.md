# Production Hardening

The production profile is activated with `SPRING_PROFILES_ACTIVE=production`. It keeps browser
security decisions explicit while preserving bearer-JWT authentication for every client type.

## CORS

CORS is a browser policy, not a bearer-token authentication mechanism. It is disabled by default
and enabled in production with explicit origins from `FINAXIS_CORS_ALLOWED_ORIGINS`. It never
affects native or mobile clients that send bearer tokens directly. A request the firewall refuses
before `CorsFilter` runs (a `400` `request_rejected`, see "Cookies and headers") gets the same
policy applied by its handler, through the same `CorsConfigurationSource` and Spring's
`DefaultCorsProcessor`: an allowed origin gets its `Access-Control-*` headers and `Vary: Origin`,
any other origin none, and the problem stays a `400` either way.

## CSRF and session context

CSRF remains disabled. Authentication is bearer JWT, while the Redis-backed session carries only
the selected active-organisation context and never authentication state. Spring Security therefore
runs `STATELESS`, so it neither stores a caller in the session nor reads one from it
(`SessionNeverAuthenticatesIntegrationTests`).

## Cookies and headers

Production session cookies are `Secure` and `SameSite=Strict`.

The application always sends content-type-options, frame-options, and referrer-policy headers.
Production additionally enables HSTS and CSP. HSTS (`Strict-Transport-Security`) is written only on
a response to a request the application sees as secure: one that arrived over HTTPS, or, when TLS
is terminated upstream (Coolify's Traefik), one a **listed** trusted proxy forwarded with
`X-Forwarded-Proto: https`. Behind an unlisted proxy no response carries it (see "Forwarded
headers").

## Forwarded headers

`server.request.header.forwarded.strategy` is `web-server` (#256; Spring Boot 4.2's name for the
deprecated `server.forward-headers-strategy: native`): Tomcat's `RemoteIpValve` rewrites the remote
address, scheme, host and port from `X-Forwarded-For`, `X-Forwarded-Proto`, `X-Forwarded-Host` and
`X-Forwarded-Port`, and it does so **only when the direct peer is listed in
`finaxis.security.client-ip.trusted-proxies`** (`FINAXIS_CLIENT_IP_TRUSTED_PROXIES`:
comma-separated addresses or CIDR ranges, IPv4 or IPv6). `TrustedProxyValveCustomizer` builds the
valve's internal-proxies pattern from that list, replacing Tomcat's default (which trusts every
private range, `127.0.0.0/8` included) and pinning the four header names, so the
`server.tomcat.remoteip.*` properties cannot widen it. The pattern is a regular expression, never
Tomcat's CIDR form, which resolves each header entry through DNS.

- **Empty list (the default): no forwarded header is believed from anyone.** `getRemoteAddr()` is
  the peer and scheme, host and port are what the connector saw. Everything that reads them is
  then correct by construction for a directly reached application: the access log's
  `remoteAddress` and MDC `client.address`, the anonymous rate-limit key
  (`rate-limit:<policy>:anon:<remoteAddr>`), and every absolute URL built from the request (the
  `resource_metadata` of the `401` challenge, the OpenAPI server URL, any `Location`).
- **Listed peer:** the client is the right-most `X-Forwarded-For` entry that is not itself a listed
  proxy (listed hops are skipped; all listed gives the left-most), and the scheme, host and port
  come from the other three headers.
- **Never read, from anyone:** the RFC 7239 `Forwarded` header and `X-Forwarded-Prefix`. A proxy
  that strips a path prefix is not supported by this setting. This holds for today's
  configuration: enabling springdoc's swagger-ui would bring back a reader of both
  (`ForwardedHeaderUtils`), Sentry's user information (`sentry.data-collection.user-info`, on by owner decision, see
  "Sentry user information") can record the left-most, client-chosen `X-Forwarded-For` as the
  user's address, and a separate `management.server.port`
  builds a second Tomcat this customizer is not proven to narrow. Re-check before turning any on.
- **Every strategy but `web-server` is refused at startup**, unset included; the message names
  `server.request.header.forwarded.strategy` and the required `web-server`. `framework` installs
  Spring's `ForwardedHeaderFilter`, which has no trusted-proxy list and believes all of these
  headers, `Forwarded` first, from any peer, so any client could choose its rate-limit bucket, its
  logged address and the scheme and host of the URLs the application builds. `none` (and unset)
  installs no valve, so the list would no longer govern `getRemoteAddr()`, scheme, host, port, HSTS
  or the anonymous rate-limit key while the audit resolver still applied it: inconsistent data.
  Startup also fails if, with `web-server`, Tomcat has no `RemoteIpValve` that trusts exactly the
  list. The checks run when the embedded Tomcat is built, which every deployment does.
- An entry the pattern does not recognise (a port, brackets, `::ffff:a.b.c.d`, text, an empty
  entry) is never trusted: the valve stops there and that entry's text, verbatim, is the remote
  address (and so the access log's address and the anonymous rate-limit key; an empty entry gives
  an empty one). Only an entry to the right of which every entry is a listed hop can be reached.
  A listed IPv6 hop written with a `%zone` is recognised (Tomcat writes a link-local peer that
  way), so the valve passes over it where the audit resolver alone would stop; its address is
  listed either way.

**A deployment behind a reverse proxy (Coolify's Traefik) must list that proxy**, or the client is
the proxy connection:

- every audit row, access-log line and anonymous rate-limit bucket names the proxy's address (all
  anonymous callers then share one bucket);
- URLs the application builds carry the scheme and port Traefik connected with (`http`, `8081`)
  instead of the public `https` ones; the host stays right, since Traefik passes the public `Host`
  through;
- **HSTS is not sent**: no request is secure to the application;
- **a same-origin browser request is refused as CORS** (`403`): the browser's `Origin` is the
  public `https://` one and the application sees `http://…:8081`, so the request counts as
  cross-origin and is refused unless that origin is in `FINAXIS_CORS_ALLOWED_ORIGINS` (the
  docs page's "try it" is such a request). Both are reproduced by
  `ForwardedHeadersIntegrationTests`.

The `production` profile logs one `WARN` at startup when the list is empty
(`TrustedProxyValveCustomizer`); a direct deployment with no proxy stays legal. Set the list
before, or together with, the release that brings this setting.
Pin Traefik's container address (a static IP), or put Traefik and the application on a dedicated
network that only the two of them join and trust that network. Do **not** trust the shared Docker
network Coolify attaches every co-hosted resource to, nor its range: any other container on it
could connect straight to the application with forged headers and be believed, and the range also
holds the bridge gateway, which Docker's userland proxy uses as the source of host-published
traffic. Too wide a list lets a client name any address, scheme or host it likes. A malformed
entry fails startup, and so does a range of every address (`0.0.0.0/0`, `::/0`). The proxy must
append the address it received the request from to `X-Forwarded-For` and set `X-Forwarded-Proto`
and `X-Forwarded-Host`, which Traefik does by default; the application must not be reachable on
`8081` except through it.

A request Spring Security's firewall refuses never reaches the header writer, so its `400`
`request_rejected` problem sets the same headers itself, with a fixed `default-src 'none';
frame-ancestors 'none'` CSP in every profile and HSTS when it is enabled (see
[`foundation-api.md`](../api/foundation-api.md)). The rejection still marks the request's
observation with the firewall's exception, whose message embeds the refused header value or path:
with a trace exporter configured, the span records it.

## Protected-resource metadata

`GET /.well-known/oauth-protected-resource` (#253) is public by design: an OAuth client reads it,
before it holds a token, to learn which authorization server issues tokens for this API (RFC
9728), and the `401` challenge's `resource_metadata` points at it. Spring Security's own filter
serves it ahead of bearer authentication, the active-organisation filter and the rate limiter, so
it is not rate-limited; it is a document from configuration (checked at startup) plus, for a
path-suffixed request, that request's own path (RFC 9728 section 3.3), with no database, Redis or
Keycloak call. It is the only unversioned public route (see
`docs/api/foundation-api.md`).

It exposes nothing secret: the API's own public origin (`resource`), the Keycloak issuer URL
(`authorization_servers`, which every token already carries as `iss`) and `bearer_methods_supported:
["header"]`. Spring's default `tls_client_certificate_bound_access_tokens: true` is removed (the
application does not bind tokens to client certificates), and no scopes are listed.

`resource` comes from `finaxis.security.protected-resource.resource`
(`FINAXIS_PROTECTED_RESOURCE_URL`) when it is set, and its origin is then **never taken from the
request**: a forged `Host` or `X-Forwarded-*` header cannot make the document name another origin,
whatever the trusted-proxy list says. Only the path of a path-suffixed request
(`/.well-known/oauth-protected-resource/api/v1` names `<origin>/api/v1`, as RFC 9728 section 3.3
requires) is taken from the request, parsed as a URI and reflected only when it is already
normalised and has no query or fragment; it is the requester's own path, echoed to the requester.
A set value must be an `http` or `https` origin with no path, query, fragment or user info, or
startup fails; the error names the property and never repeats the value (it may carry user
info). The scheme's default port is dropped (`https://api…:443` is published as
`https://api…`), as in the challenge's URL. Locally it defaults to
`http://localhost:<server.port>`.

**Production: recommended, not required.** Set `FINAXIS_PROTECTED_RESOURCE_URL` to the public
`https` origin clients call (`https://api.finaxis.example`, no path). The `production` profile has
no default; unset, the application still starts, logs one `WARN` naming the property, and the
document's `resource` falls back to Spring's request-derived value: the origin the request arrived
with, scheme, host and port believed from a listed trusted proxy only (see "Forwarded headers").
That value reflects the requester's own `Host` (the response is `no-store`), so it is no cross-user
risk, but it loses the canonical identity. Keep `FINAXIS_KEYCLOAK_ISSUER_URI` the public issuer
URL, since it is published too.

The challenge's `resource_metadata` URL is built from the request's origin (see "Forwarded
headers"), so behind a listed proxy it and `resource` name the same origin when the configured
value is the public host Traefik forwards (a default port is normalised away on both sides). The
route runs after the security-header and CORS filters, so in production a cross-origin browser
`GET` from an origin not in `FINAXIS_CORS_ALLOWED_ORIGINS` is refused like any other; no browser
client discovers through it today.

## Client address behind a reverse proxy

Audit rows record the client address (`audit_event.ip_address`, #185), resolved by
`ClientIpResolver` with the same list (see "Forwarded headers" above for the deployment
requirement). Behind a listed peer the valve has already applied the list; the resolver continues
the same walk and never trusts more, parses strictly and normalises the address. Unset, every audit
row records the proxy's address, not the client's. Each row also keeps the request's `User-Agent`,
cut to 512 characters (`audit_event.user_agent`, #185); see `docs/architecture/audit-logging.md`
("User agent"). The access log, the rate-limit key and the audit
row name the same address for the same request whenever the listed proxy writes plain, canonical
IP literals (Traefik does). When a listed hop writes a port, `::ffff:a.b.c.d`, brackets or
non-canonical text, that text verbatim is the access log's address and the rate-limit key (a port
then makes the anonymous bucket per source port), while the audit row holds the normalised address
the resolver continues to; a proxy that appends ports is unsupported.

## Bootstrap identities

`V3` seeds a demo tenant, `FINAXIS-LOCAL`, with two demo identities, `local.admin` and
`local.checker`, linked to Keycloak subjects. Since `V23` both are **full tenant
administrators** of that tenant: the `local-admin` role they hold carries every `ACTIVE`
tenant-scope permission, `role.assign_permission`, `business_date.reopen` and the accounting
break-glass codes included. They were already powerful (the first administrator and the second
actor that can approve the first's invitations); they now hold everything in the tenant.

**Before a production deployment is exposed, neither identity may hold an `ACTIVE` membership
in any organisation.** Deprovision `FINAXIS-LOCAL`, which revokes every membership of the tenant, or
revoke or suspend each membership, and disable both Keycloak accounts. Rotating the credentials,
deactivating the user or suspending the tenant does **not** satisfy the start-up check below,
because the memberships stay `ACTIVE`. An environment that keeps the identities with rotated
credentials needs the owner's signed waiver and `FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK=WARN`.

The accounting readiness gate (#54) asks for evidence of this, either a recorded query result
showing no `ACTIVE` membership for either identity in each real environment or a signed waiver.
**Neither exists yet.** The owner set the item aside on 2026-12-14, and
[`accounting-readiness-report.md`](../architecture/accounting-readiness-report.md#waived-bootstrap-identities)
carries it as a condition of the GO rather than closing it: do not expose a real environment while
either identity holds an `ACTIVE` membership.

**The start-up check (#477).** The `production` profile refuses to start while either identity holds
an `ACTIVE` membership in any organisation, `PLATFORM` included
(`finaxis.security.bootstrap-identity-check`, `FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK`: `FAIL` in
production, `OFF` elsewhere; `WARN` logs the finding at `ERROR` and starts). It matches the two seeded
user ids, never a username or an email. Only `ACTIVE` counts: a `SUSPENDED`, `REVOKED` or
`PENDING_APPROVAL` membership does not, and neither does the status of the organisation or the user.
The check reads the database only and cannot see Keycloak, so disabling the Keycloak accounts is an
operator step that the query does not prove; the runbook's evidence covers it. Every new production
database refuses its first start, because `V3` and `V4` seed the memberships before the check runs:
the first start is at `WARN` (`docs/operations/country-deployments.md`, section 7, step 4).
The query that lists the memberships is in `docs/operations/country-deployments.md`, section 6.
Deprovisioning needs a platform administrator, which a new database does not have. A start-up
setting creates the first ones (#719, "First platform administrators" below).

Once a platform administrator can sign in, also **deactivate both bootstrap users** after
`FINAXIS-LOCAL` is deprovisioned: `POST /api/v1/platform/users/{id}/deactivate` with a `reason`,
for `11111111-1111-1111-1111-111111111111` and `dddddddd-dddd-dddd-dddd-dddddddddd01`.

## First platform administrators

A new database holds no platform administrator, and every route that makes one needs one. The
setting `finaxis.security.first-platform-administrators.subjects`
(`FINAXIS_SECURITY_FIRST_PLATFORM_ADMINISTRATORS_SUBJECTS`) closes that gap (#719). It holds one or
two Keycloak subjects (the `sub` claim, a lower-case UUID), comma-separated. Empty, the default, is
off. The ordered steps are in `docs/operations/country-deployments.md`, section 7.

At each start, after every start-up check that can refuse the start, the application creates for
each subject that it does not know: a user account (`INVITED`, with a placeholder username, email
and display name), its Keycloak identity link, an `ACTIVE` `PLATFORM` membership and the
`PLATFORM_SUPER_ADMIN` assignment, with one `HIGH` audit row
(`platform_administrator.provision_first`). The first request in a selected organisation makes the
account `ACTIVE`; signing in and selecting `PLATFORM` alone leaves it `INVITED`. Only the `sub`
claim is matched: an email or username claim is never read. Give every container the same value.

**It does nothing while a platform administrator exists.** An administrator counts only with an
`ACTIVE` `PLATFORM_SUPER_ADMIN` assignment, an `ACTIVE` user (so they have made that request), an
`ACTIVE`
`PLATFORM` membership and a live identity link. A bootstrap identity never counts.

While none counts, the setting also corrects itself: a grant it made whose account is still
`INVITED`, and whose subject it no longer names, is withdrawn
(`platform_administrator.withdraw_unclaimed`). A withdrawn subject cannot be named again, so that
person needs a new Keycloak account. Each container acts on its own value: one that still holds an
older value withdraws whatever that value does not name.

**Clearing the setting withdraws nothing, and neither does a refused value.** To withdraw a wrong
grant, restart with only the right subjects named (one or two), before anyone signs in, and confirm
with the query of `docs/operations/country-deployments.md`, section 7, step 5. With no right subject
to name, the database owner ends the grant in SQL.

It never adopts an account the application already knows. If any named subject is a bootstrap
identity, a tenant's user, a suspended or deactivated account, or a withdrawn one, **nothing is
written for any of them**, a `DENIED` audit row is recorded and an `ERROR` line names the outcome.
The setting never refuses a start: a setting that is not one or two subjects, a missing or disabled
role and a database error are all logged and the application starts.

What the setting trusts:

- **Whoever controls the container's environment** can set it. That person already controls the
  database credentials, so this adds no power.
- **The identity provider.** A person cannot choose their `sub` by self-registering, but a realm
  administrator can import a user with a chosen one.
- **One issuer.** The issuer is recorded in the audit row. Changing `FINAXIS_KEYCLOAK_ISSUER_URI`
  re-points every identity link, as it did before this setting.
- **A wrong subject.** A subject from another environment leaves an unused grant that nobody can
  claim; correct the setting. A subject of the wrong real person holds the grant until it is
  corrected or that person uses it, so **compare the subjects before anyone signs in**.
- **A setting left behind** is ignored while an administrator counts. If every administrator is
  suspended or deactivated, it works again, for a new identity only. That is the recovery path.
- **Keycloak is not read.** An account disabled in Keycloak but `ACTIVE` in the database still
  counts. Another administrator deactivates it in the application first, or the owner does so in
  SQL.

Known limits:

1. Once one administrator is `ACTIVE`, the setting cannot correct a wrong second subject, and the
   API cannot deactivate that account while it is `INVITED`. If the subject belongs to a wrong real
   person, **they can still take full platform authority**, and neither the setting nor the API can
   stop it. The database owner ends its role assignment and membership in SQL at once, and records
   that.
2. No route replaces a second administrator who has left (#748).
3. A provisioned account keeps its placeholder email, because no route edits an email. An
   invitation of the same Keycloak account to a tenant under its real email, and its approval,
   succeed; the later Keycloak provisioning job fails ("linked to another user") and leaves the
   invitee unprovisioned. So an administrator uses a dedicated account.

## Database roles

The application does not connect as the role that owns the schema (`V42`, #359): PostgreSQL never
applies a `REVOKE` to a table's owner, so an owner-connected application could rewrite committed
journal rows whatever the migrations revoke. The pool connects as an ordinary LOGIN member of the
NOLOGIN group role `finaxis_app` (`FINAXIS_DATASOURCE_USERNAME` and `FINAXIS_DATASOURCE_PASSWORD`;
the group role's name can be changed through `FINAXIS_DATABASE_APP_ROLE`), and Flyway migrates as
the owner (`FINAXIS_FLYWAY_USERNAME` and `FINAXIS_FLYWAY_PASSWORD`), both on
`FINAXIS_DATASOURCE_URL`. The defaults in `application.yaml` are local-development values, so the
`production` profile gives all five no default (#397): a production start without any of them,
or with one blank, fails fast at startup (the datasource or migration is refused;
`ProductionDatabaseStartupTests`).
`DatabaseApplicationRoleCheck` refuses to start a pool whose role owns `journal_line`, is a member
of its owner, is a superuser, or holds on a table `V42` narrows more than `V42` leaves it (`UPDATE`,
`DELETE` or `TRUNCATE`, or a column-level `UPDATE` beyond the documented columns)
(`finaxis.database.application-role-check`, `FINAXIS_DATABASE_APPLICATION_ROLE_CHECK`: `FAIL` by
default; never relax it in a deployment). Starter-managed tables still in `public` (#391) never
stop the start: the same check logs them at `ERROR`, with the operator step, in every mode but
`OFF`. The
tables the starters create themselves (JobRunr, the Namastack outbox, Spring Modulith's
`event_publication`) live in the `platform_runtime` schema, first on the pool's search path. The
one-time operator steps and the upgrade warning are in
`docs/operations/coolify-deployment.md` ("Database roles").

## Documentation and required secret

The OpenAPI document (`/v3/api-docs`) and the Scalar UI (`/scalar`) are **off in the `production`
profile by default**: a request for either is refused (`401`, or `403` once authenticated) whatever
it presents, and the strict CSP configured for the deployment stays in force on every response.
Three switches in `finaxis.security.api-docs`, enforced in `SecurityConfiguration.securityFilterChain`,
decide it:

| Variable | Property | Production default | Effect |
| --- | --- | --- | --- |
| `FINAXIS_API_DOCS_ENABLED` | `enabled` | `false` | Serves the document as JSON (`/v3/api-docs`) and YAML (`/v3/api-docs.yaml`) |
| `FINAXIS_SCALAR_ENABLED` | `scalar-enabled` | the value of `FINAXIS_API_DOCS_ENABLED` | Serves `/scalar/**`; needs the document, so it is served only while `enabled` is too |
| `FINAXIS_API_DOCS_PUBLIC_ACCESS_ENABLED` | `public-access-enabled` | the value of `FINAXIS_API_DOCS_ENABLED` | What is served needs no authentication |

**To turn the documentation on in production, set `FINAXIS_API_DOCS_ENABLED=true` and restart the
container.** That serves the document and Scalar, both public, and Scalar renders. No rebuild is
needed. Each switch can still be set on its own: for the document without the UI, also set
`FINAXIS_SCALAR_ENABLED=false`; to require a bearer token, set
`FINAXIS_API_DOCS_PUBLIC_ACCESS_ENABLED=false`, which serves the document to a caller that sends a
token and leaves Scalar unrenderable in a browser (a browser cannot attach a bearer token to a
page). The base and `local` profiles serve all three, as before.

They are switches in the security layer, not springdoc's `springdoc.api-docs.enabled` or
`scalar.enabled`, because Spring AOT freezes a `@ConditionalOnProperty` bean when the image is
built and a container's environment could then not change it. springdoc and Scalar therefore stay
registered in every profile, both stateless and side-effect-free; a switch takes effect at the next
container start, with no rebuild
(`docs/superpowers/specs/2026-09-06-production-readiness-coolify-deployment-design.md`). The
production profile also disables development tooling and Docker Compose support.

Scalar's HTML carries an inline `<script>` initializer with no nonce hook, and fetches the OpenAPI
document itself, both blocked outright by production's configured `default-src 'none'` CSP. While
Scalar is **served publicly**, `SecurityConfiguration` therefore serves a docs-compatible CSP
(`script-src`/`style-src 'self' 'unsafe-inline'`, `connect-src 'self'`) in place of the configured
one, on every response and not only `/scalar/**`. That is the honest cost of exposing the UI, not an
oversight; with the UI off, or not public, the strict policy is back everywhere. The page also asks
for no font: Scalar's default fonts are fetched from `fonts.scalar.com`, which that CSP's
`font-src 'self' data:` refuses, so `scalar.with-default-fonts` is `false` and the page uses system
fonts. `docs/development/openapi-lint.md` is the procedure for checking the document and the page.

**A release note, not a bug:** before this change production served the document and Scalar publicly
by default. A deployment that relied on that sets `FINAXIS_API_DOCS_ENABLED=true`.

The active-organisation HMAC secret has no production default. Startup fails fast unless
`FINAXIS_ACTIVE_ORGANISATION_CONTEXT_SECRET` is configured. The general-ledger page cursor's HMAC
key (`finaxis.accounting.ledger-cursor.secret`, BAL-04) has none either: startup fails fast unless
`FINAXIS_ACCOUNTING_LEDGER_CURSOR_SECRET` is configured, at least 32 characters. It is a key of its
own, so rotating either secret does not touch the other, and a token of one kind can never verify
as the other. The idempotency request fingerprint's HMAC key
(`finaxis.api.idempotency.fingerprint-secret`, ADR 0062 P11) has none either: startup fails fast
unless `FINAXIS_API_IDEMPOTENCY_FINGERPRINT_SECRET` is configured, at least 32 characters. The
per-tenant data-key KEK (`FINAXIS_DATA_KEYS_KEK_ID` and `FINAXIS_DATA_KEYS_KEK`,
#505) has none either: startup fails fast unless both are configured. The deployment's markets
(`FINAXIS_DEPLOYMENT_MARKETS`, ADR 0060 D8, #512) have none either: `finaxis.deployment.markets` is
bound from `${FINAXIS_DEPLOYMENT_MARKETS}` with no default in `application-production.yaml`, so an
instance that does not name its markets does not start.
`FINAXIS_PROTECTED_RESOURCE_URL` has no production default either but is recommended, not required:
unset, startup logs a `WARN` (see "Protected-resource metadata").

This document is linked from `CLAUDE.md`.

## Sentry user information

Owner decision: `sentry.data-collection.user-info` is `true` by default
(`FINAXIS_SENTRY_DATA_COLLECTION_USER_INFO`), so an event Sentry reports for a request carries the
authenticated user and the client address. This is the fine-grained replacement for the deprecated
`send-default-pii`, which the repository never set. It only matters while Sentry is enabled
(`FINAXIS_SENTRY_ENABLED`, `sentry.dsn`); it is off in local development.

- **Sent:** the authenticated principal's name (the JWT subject, an opaque identifier rather than
  an email or a name) and the client IP address. The SDK may read that address from
  `X-Forwarded-For`, whose left-most entry is client-chosen, so treat it as indicative only, not as
  the trusted address `TrustedProxyValveCustomizer` resolves.
- **Not sent:** bearer tokens, cookies, request and response bodies, database query data, file
  paths and GraphQL documents and variables. Only user information is collected. Every other
  category is pinned off **explicitly** in `application.yaml` (`database-query-data`,
  `file-paths`, `cookies.mode: off`, `http-bodies: []`, `graphql.document` and `.variables`)
  because of the SDK's explicit-mode defaults: setting any `data-collection` field makes
  `DataCollection.isExplicitlyConfigured()` true, and `DataCollectionResolver` then resolves
  every unset category to **on** instead of following `send-default-pii` (false). URL query
  parameters and HTTP headers are left unset: their unset value (an empty deny-list, filtered by
  the SDK's own sensitive-name rules) is the same in both modes. `SentryConfigurationTests`
  compares every method of the effective resolver with a `send-default-pii=false` baseline and
  allows only `isUserInfo` to differ, so a category a later SDK adds fails the build until it is
  pinned. The audit log and the application's own logs are unchanged.
- **Turn it off** with `FINAXIS_SENTRY_DATA_COLLECTION_USER_INFO=false`, no rebuild.

An event logged while a request is handled also carries the tags `requestId` and `traceId`
(`sentry.context-tags`): search the traces by `traceId`, which finds one only when it was sampled
(`FINAXIS_TRACING_SAMPLING_PROBABILITY`). Errors, traces and logs name the same environment,
`FINAXIS_DEPLOYMENT_ENVIRONMENT`, `production` by default under that profile. Stack traces show
source only when it was uploaded: a build with `SENTRY_AUTH_TOKEN`, `SENTRY_ORG` and
`SENTRY_PROJECT` set bundles it, and `assemble` uploads it (`bootBuildImage` alone does not). A
build without the token does neither.

Cache tracing wraps the Spring `CacheManager` and its caches, so code must never test the
manager's type to find a Redis cache: `EffectivePermissionCacheNamespaceSweeper` reads the cache's
native cache instead (`EffectivePermissionCacheNamespaceIntegrationTests` pins it).

Two related options default on, each with its own switch: `FINAXIS_SENTRY_ENABLE_CACHE_TRACING`
(spans for Spring Cache operations) and `FINAXIS_SENTRY_USE_GIT_COMMIT_ID_AS_RELEASE` (the release
is `git.commit.id` from the `git.properties` the build generates into the jar). A build with no
`.git` directory has no `git.properties`, so the release is then unset: set `SENTRY_RELEASE` (or
`sentry.release`) there. The image is built by `bootBuildImage` from the CI checkout's jar, which
carries the file.
