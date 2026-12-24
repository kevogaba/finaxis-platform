# Configuration: Properties First

Framework and library behaviour is configured through **properties** (`application*.yaml` and the
environment variables it names) wherever a property exists: Spring Boot, Spring Modulith,
Namastack, JobRunr, springdoc, Resilience4j and the rest. A property is read where the next
maintainer looks for it, is documented by its library, changes with the library's upgrade notes,
and can be set per environment without a rebuild. Code that does the same job has none of that.

## The rule

1. **Look for the property first.** Before writing a `@Bean`, a `*Customizer`, a `*Configurer` or
   a `WebServerFactoryCustomizer`, search the library's configuration metadata and reference
   documentation (below).
2. **Write custom configuration only when it is absolutely necessary**: no property exists, or
   the one that exists cannot express the requirement.
3. **Justify it with evidence.** The code's KDoc names the property you looked for and why it
   does not fit (it does not exist in the library's metadata, it takes a different shape, it
   applies to more than it should). Add the code to the inventory below in the same change.
4. **Re-check on upgrade.** A framework or library upgrade can add the property that was
   missing. Every upgrade goes through the inventory and replaces what a new property now covers,
   as the Spring Boot 4.2 and Namastack 2.0 upgrade did (see "Replaced by properties" below).

A reviewer asks for the evidence; "it was easier in code" is not.

## Finding a property

- **Configuration metadata in the jar.** Every Spring Boot module and most starters ship
  `META-INF/spring-configuration-metadata.json`: every key, its type, its default and its
  deprecation. To list a library's keys from the Gradle cache:

  ```bash
  unzip -p "$(find ~/.gradle/caches -name 'namastack-outbox-core-2.0.0.jar' | head -1)" \
    META-INF/spring-configuration-metadata.json | jq -r '.properties[].name'
  ```

- **Reference documentation.** Spring Boot's "Common Application Properties" appendix, Spring
  Modulith's appendix, Namastack's configuration reference, each library's own.
- **Release notes and configuration changelogs** of the version being adopted, for new keys and
  changed defaults.
- **Environment variables.** Spring Boot maps `OTEL_*` variables onto `management.*` properties
  ahead of `application.yaml` (`management.opentelemetry.map-environment-variables`), so a
  placeholder that only forwards such a variable is redundant.

## Inventory of custom configuration

Each entry is configuration code that stays because no property can do its job. The "Evidence"
column says what was checked.

| Code | What it does | Evidence that no property fits |
| --- | --- | --- |
| `TrustedProxyValveCustomizer` (`iam.adapter.inbound.security`) | Tomcat's `RemoteIpValve` believes `X-Forwarded-*` only from `finaxis.security.client-ip.trusted-proxies`, with four pinned header names, checked at startup (#256) | `server.tomcat.remoteip.internal-proxies` and `trusted-proxies` take regular expressions; the one CIDR list here also feeds `ClientIpResolver`, so properties would need it twice in two syntaxes, unvalidated |
| `ConfiguredKeyEncryptionKeys` and `DataKeyProperties` (`common.datakeys`) | The deployment key-encryption key that wraps every tenant data key, and the re-key, re-wrap and maintenance bounds (`finaxis.security.data-keys.*`) | No Spring Boot property holds an application encryption key: `spring.ssl.bundle.*` carries TLS key and trust material for connectors, with no AEAD key or retired-key set, and Spring Boot has no envelope-encryption support (#505) |
| `ExternalIntegration` (`common.integration`) | Runs a call to an external service under Resilience4j's circuit breaker, time limiter and bulkhead, all set by `resilience4j.*` properties, and turns its failure into a kind | Spring Cloud CircuitBreaker could apply the bulkhead itself, but does so outside the time limiter, so a call past its limit would give its place back while still running: that is switched off (`spring.cloud.circuitbreaker.bulkhead.resilience4j.enabled`) and the bulkhead is applied around the call. Spring's `@Retryable` is not used: only the job engine retries (ADR 0063, D8) |
| `S3ObjectStorageConfiguration` and `DocumentProperties` (`common.documents`) | The AWS SDK S3 client of the document store (endpoint, region, path style, checksum behaviour, timeouts) and its upload and purge bounds (`finaxis.documents.*`; `max-concurrent-uploads`, default 4, must be below the Hikari pool size or the start is refused) | Spring Boot has no AWS SDK auto-configuration and no property configures an S3 client; Spring Cloud AWS is not a dependency (#535) |
| `SecurityConfiguration` | CORS, security headers, CSP, entry points | Spring Boot has no properties for Spring Security's CORS or response headers; `management.endpoints.web.cors.*` covers the actuator only |
| `EffectivePermissionCacheConfiguration` | Immediate Redis writes and a schema-versioned key prefix for `iam.effective-permissions` | `spring.cache.redis.key-prefix` is a fixed string; no property makes `RedisCacheWriter` write immediately. `spring.cache.redis.time-to-live` is used |
| `EmailConfiguration` | Chooses the email gateway inside the bean method | SMTP itself is `spring.mail.*` only (Boot's `JavaMailSender`: host, port, credentials, auth, STARTTLS, timeouts; `production` adds auth and STARTTLS). `finaxis.email.*` holds what Boot has no property for: the on/off switch, read at run time because Spring AOT freezes `@ConditionalOnProperty` at image build (see the class KDoc), the From address and name, and the app URL in links |
| `ApplicationConfiguration.httpAccessLogFilter` | Access log through SLF4J, and so OpenTelemetry | `server.tomcat.accesslog.*` writes Tomcat's own file only |
| `ApplicationConfiguration.jackson2ObjectMapper` | The Jackson 2 mapper JSONB persistence uses | Spring Boot 4 auto-configures Jackson 3 only; its Jackson 2 support is a deprecated module |
| `WebJsonConfiguration` | snake_case JSON on the HTTP API only | `spring.jackson.*` configures the application `JsonMapper`, which the outbox and Spring Modulith serialise events with in camelCase |
| `KeycloakAdminConfiguration` | The Keycloak admin client, and the identity gateway chosen inside the bean method | Spring Boot has no auto-configuration for it. `finaxis.keycloak.admin.enabled` is read at start, not by `@ConditionalOnProperty`, which Spring AOT freezes at image build; the client is `@Lazy` and is created only while the switch is on |
| `TransitionModuleConfiguration` | Writes only `OutboxEvent`s to the outbox | `@Externalized` would put a Spring Modulith annotation on every event class; no property selects by type |
| `OutboxRetentionJob` (`common.outbox`) | Deletes records completed more than `finaxis.outbox.completed-retention` ago | `namastack.outbox.processing.delete-completed-records` deletes at once or never; no key keeps them for a time |
| `OutboxHandlerStartupCheck` (`common.outbox`) | Refuses to start while a waiting record names a handler that does not exist | No `namastack.outbox.*` key compares the two |
| `SigningKeyConfiguration` | A timeout on the request for Keycloak's signing keys, and the last keys received during an outage | No `spring.security.oauth2.resourceserver.jwt.*` property sets a timeout or tolerates an outage. It customises Boot's decoder through `JwkSetUriJwtDecoderBuilderCustomizer` and does not replace it |
| `RateLimitConfiguration` | The Bucket4j proxy manager, its Redis connection and the rate-limit filter | Bucket4j has no Spring Boot integration. Its Lettuce client is built from the configuration Boot derives from `spring.data.redis.*` (credentials, TLS, topology), so that is its whole connection configuration. It is a client of its own rather than Boot's, because Boot's factory disposes and recreates its client on every context stop and start, which closed the limiter's connection (five integration tests failed when it shared Boot's). Its command timeout is its own property, `finaxis.rate-limit.redis-timeout` (5s), set on its connection: every API request waits on it, Boot has no property for a second client's timeout, and inheriting `spring.data.redis.timeout` (60s) made a Redis stall hold requests for 60 s (flagged by Sentry's review on #353). `finaxis.rate-limit.enabled` is read at start, and the client is `@Lazy`: with the limiter off it opens no connection |
| `ApiVersioningConfiguration` (`common.web.versioning`, a `WebMvcConfigurer`: `configureApiVersioning` and `configurePathMatch`) | Reads the API version from segment 1 of `/api/v1/...`-style paths only, parses it strictly as `v` and a number, and prefixes the controllers that declare a `version` with a `{version}` prefix below `/api` | `spring.mvc.apiversion.use.path-segment` takes only an index and builds a `PathApiVersionResolver` with no `Predicate<RequestPath>`, so `/scalar`, Springdoc's `/v3/api-docs` and a direct `/error` (all `RequestMappingHandlerMapping` handlers) would be refused as an invalid version; `required: true` fails the same paths. No property sets a version parser, and the default `SemanticApiVersionParser` skips leading non-digits, so `V1`, `1` and `x1` would alias `v1`; no property adds a path prefix. `supported`, `detect-supported` and `required` are properties |
| `PaginationConfiguration` | Refuses malformed `page` and `size` with a 400 | `spring.data.web.pageable.*` clamps a bad value silently instead of refusing it, and no endpoint takes a `Pageable` |
| `AccountingObservabilityGuard` (`accounting.config`, a `MeterFilter` bean) | Denies any `finaxis.accounting.*` or `finaxis.lifecycle.business_date.*` meter with a tag key outside the eleven-key allow-list (one WARN per meter name, the key and never a value) and caps each key at 64 distinct values (ADR 0052, decision 2) | No Spring Boot property restricts the tag keys of a meter. `management.metrics.enable.*` switches whole meters by name and `management.metrics.tags.*` adds common tags; neither can express an allow-list. Micrometer's `MeterFilter.maximumAllowableTags` is the cap, composed in the class |
| `FoundationOpenApiConfiguration`, `PermissionRequirementOpenApiConfiguration` | Schemas, header parameters and permission notes computed from code | `springdoc.open-api.*` could hold the static title and description, but they stay beside the computed parts of the same document |
| `OpenApiSharedContractConfiguration` | The correlation headers and `Idempotency-Key`, the `401`, `403`, `429` and `500` of every route, the `400`, `404`, `409`, `413`, `415` and `422` that depend on its shape, the response headers, and the problem media type and schema of every error body (supplied for any error a route leaves without content), applied to every operation; an `OperationCustomizer` marks a `@BodyCarriedRead` `POST` so that it is published as a read (no `Idempotency-Key`, `409` or `422`) | `springdoc.default-produces-media-type` replaces the `*/*` default and is set; `springdoc.override-with-generic-response` applies `@ControllerAdvice` `@ApiResponse` statuses to every operation, but these are conditional per route and carry headers, and no property adds a header, parameter or response body to every operation |
| `ApiDocsJsonAliasConfiguration` (`common.web.api`, a `WebMvcConfigurer` view controller) | Serves the OpenAPI document at `/v3/api-docs.json` by forwarding to `/v3/api-docs`, so tooling and documentation UIs that ask for `.json` get the document; the security chain gates it with the other document paths | Springdoc registers the JSON document at `springdoc.api-docs.path` and the YAML one at `.yaml` of it; `springdoc.api-docs.path` moves the single JSON path and no property adds a second, so the alias is a forward |
| `ConditionalRequestOpenApiConfiguration` (an `OperationCustomizer`) | `If-None-Match`, `ETag` and `304`, or `If-Match`, `412` and `428`, on the routes marked `@ConditionalGet` or `@ConditionalWrite` and on no other | The choice is per handler method, which neither a property nor the document-wide `OpenApiCustomizer` can see; no springdoc property derives a conditional-request contract. Nothing carries a marker yet, so it publishes nothing today |
| `NativeImageProxyConfiguration` and the `*Hints` registrars | GraalVM reachability metadata | Runtime hints are code by design |
| `JobRunrWorkerSupervisor` (`common.jobs`) | Checks every `finaxis.jobs.worker-supervisor.check-interval` (10 s) that this instance's JobRunr worker runs, where it is switched on, and starts it again once the storage answers; reports the instance broken when it will not start (ADR 0063, decision 14) | JobRunr 9.1.1's worker stops itself on storage errors, and no `jobrunr.*` key in its metadata restarts it or tolerates an outage; its error message names database fault tolerance as a JobRunr Pro feature |
| `JobWorkerConfiguration` (`common.jobs`) | A `JobRunrStarter` given the worker only while `jobrunr.background-job-server.enabled` is true and the dashboard only while `jobrunr.dashboard.enabled` is, and a `MeterFilter` that drops `jobrunr.background-job-server.*` meters while the worker or its metrics are off | Those properties are the switches, but JobRunr reads them as `@ConditionalOnProperty`, which Spring AOT freezes at image build: in a container the beans exist and would be started whatever the properties say. `jobrunr.background-job-server.metrics.enabled` is frozen the same way. The starter also refuses a dashboard without a login where `finaxis.jobs.dashboard.login-required` is true: no `jobrunr.dashboard.*` key requires one |
| `JobRetryFilter` (`common.jobs`, given to the worker by `JobWorkerConfiguration`) | Schedules every failed job's retry: `finaxis.jobs.retry.*` (20 retries, tripling from 3 s to at most 6 h, with jitter), by the failure's kind (ADR 0063, decision 8) | `jobrunr.jobs.default-number-of-retries` and `jobrunr.jobs.retry-back-off-time-seed` set a count and a base, but no key caps the delay (the 20th retry would wait for a century), adds jitter or reads a `Retry-After` |
| `JobStateMetrics` (`common.jobs`) | Creates JobRunr's `StorageProviderMetricsBinder` at start where `jobrunr.jobs.metrics.enabled` is true | The starter reads that property as a bean condition, frozen at image build like the ones above |
| `DatabaseApplicationRoleCheck` (`config`) | Refuses to start while the pool's role owns `journal_line`, is a member of its owner, is a superuser or holds on a table `V42` narrows more than `V42` leaves it (table-level `UPDATE`, `DELETE`, `TRUNCATE`, or a column-level `UPDATE` beyond the documented columns; `NarrowedTablePrivileges`), and logs at `ERROR` (never refusing) starter-managed tables left in `public` (#359, #391, `V42`); `finaxis.database.application-role-check` (`FAIL`, `WARN`, `OFF`) | `spring.datasource.*` and `spring.flyway.*` name the two roles, but no key in Spring Boot's, Flyway's or HikariCP's metadata compares the pool's role with a table's owner; Hikari's `connection-test-query`/`connection-init-sql` cannot fail the start with an explanation. The pool's search path itself is a property (`spring.datasource.hikari.data-source-properties[currentSchema]`) |
| `FirstPlatformAdministratorProvisioner` (`iam.adapter.inbound.startup`) | Creates the first platform administrators named by `finaxis.security.first-platform-administrators.subjects`, after every start-up refusal; it never refuses a start (#719) | No Spring Boot, Flyway or Keycloak property writes an application user, membership and role assignment. An `ApplicationRunner`, so that it runs only once every check that can refuse the start has passed. The setting is a `String` (`FirstPlatformAdministratorProperties`), validated when used, so that a bad value cannot fail binding and stop the start |
| `BootstrapIdentityStartupCheck` (`iam.adapter.inbound.startup`) | Refuses to start, under `finaxis.security.bootstrap-identity-check` `FAIL` (the `production` default), or logs at `ERROR` under `WARN`, while the seeded `local.admin` or `local.checker` holds an `ACTIVE` membership in any organisation; `OFF` does not read the database (#477, `V3`, `V4`) | The check compares stored memberships with two seeded user ids, which no Spring Boot, Flyway or HikariCP property can name. The property (`BootstrapIdentityCheckProperties`) chooses the mode; the bean reads through `BootstrapIdentityStore` |
| `DeploymentTenantStartupCheck` (`regulatory.adapter.inbound.startup`) | Refuses to start, or logs at `ERROR` or `WARN`, while a live tenant's country is outside `finaxis.deployment.markets`, or an `ACTIVE` or `SUSPENDED` tenant has no regulatory binding in force; `finaxis.deployment.market-check` (`FAIL`, `WARN`, `OFF`) and `finaxis.deployment.binding-check` (`WARN`, `FAIL`, `OFF`) (#514, ADR 0060 D8, Q13) | No Spring Boot, Flyway or HikariCP property compares the stored tenants with the configured markets. The two properties choose the modes; the bean computes the findings through `DeploymentTenantReport` and its read-only jOOQ store |
| `IdempotentMutationDeclarationCheck` (`common.web.idempotency`) | Refuses to start while an `@IdempotentMutation` route declares a transaction mode no `IdempotencyTransactionBoundary` serves, or a mode other than the boundary of the module it lives in (#388, ADR 0025), or while a boundary's `modulePackage` holds no bean (#405) | No key in Spring Boot's or Spring MVC's metadata relates a handler's annotation to a registered bean; the routes and boundaries are beans, so only a bean can compare them |
| `JdbcAuditingConfiguration`, `AccountingModuleConfiguration`, `AuditConfiguration` | Auditor, clock and use-case wiring | Application wiring, not framework settings |

## Secrets with no production default

`finaxis.api.idempotency.fingerprint-secret` (`FINAXIS_API_IDEMPOTENCY_FINGERPRINT_SECRET`) keys
the stored idempotency request fingerprint (ADR 0062 P11). `application.yaml` holds a local value;
the `production` profile names the variable with no default, so production does not start without
it. It is at least 32 characters. A retry that spans the deployment that introduced it, or a change
of the key, is refused `409 idempotency_key_reused` until the record expires
(`finaxis.api.idempotency.retention`). It is checked in the constructor of
`IdempotencyFingerprintProperties`, because a constraint violation report prints the rejected value.

## Replaced by properties

What the Spring Boot 4.2, Namastack 2.0 and Spring Modulith 2.2 upgrade moved from code or
duplicated configuration to properties:

| Was | Now |
| --- | --- |
| Three per-signal OTLP endpoint placeholders | `management.opentelemetry.otlp.endpoint` (Spring Boot 4.2), each exporter appending its path |
| About 90 lines building a Redis URI from Boot's Redis properties for the rate limiter | Boot's derived Redis configuration, copied onto the limiter's own factory; its timeout `finaxis.rate-limit.redis-timeout` |
| A `PageableHandlerMethodArgumentResolverCustomizer` for a resolver no endpoint used | Removed; `spring.data.web.pageable.*` exists if one ever does |
| `application-production.yaml` repeating the base file's `spring.mail` server and credentials and `finaxis.email.*` | Only what production changes: SMTP authentication and STARTTLS |
