# Distributed Rate Limiting

Finaxis uses Bucket4j with Lettuce-backed Redis state for production API throttling. In-memory
rate limiting is acceptable only as a unit-test double and must not be the production path.

## Why Redis And Bucket4j

The application runs multiple instances. Redis gives all instances shared token-bucket state.
Bucket4j provides deterministic token-bucket semantics and Redis integration without tying the
application to a Spring Boot starter that may lag Spring Boot 4.x compatibility.

## Configuration

```yaml
finaxis:
  rate-limit:
    enabled: true            # FINAXIS_RATE_LIMIT_ENABLED
    include-headers: true    # FINAXIS_RATE_LIMIT_INCLUDE_HEADERS
    fail-open: true          # FINAXIS_RATE_LIMIT_FAIL_OPEN
    policies:                # exactly the RateLimitPolicyId entries, no more, no fewer
      tenant-read:
        capacity: 600
        refill-tokens: 600
        refill-period: 1m
      # auth-selection, platform-read, platform-command, tenant-command, tenant-export,
      # accounting-report and unmatched have the same three keys (defaults in the table below)
    paths:
      enabled: true
      excluded: [/, /actuator/health/**, /error, /scalar/**,
                 /v3/api-docs/**, /swagger-ui/**]
      rules:                 # first matching method and path wins
        - { method: GET, path: /api/v1/tenant/audit-events/export, policy: tenant-export }
        - { method: GET, path: /api/v1/accounting/reports/trial-balance/export, policy: tenant-export }
        - { method: GET, path: /api/v1/accounting/reports/**, policy: accounting-report }
        - { method: GET, path: /api/v1/accounting/journals, policy: accounting-report }
        - { method: GET, path: /api/v1/**, policy: tenant-read }
```

The shape is `RateLimitProperties` (`enabled`, `include-headers`, `fail-open`, `policies`, `paths`)
and `RateLimitPathProperties` (`enabled`, `excluded`, `rules`); the complete set of policies and
rules is in `application.yaml` and mirrors the defaults in `RateLimitProperties.kt` and
`RateLimitPathProperties.kt`. Excluded paths and `OPTIONS` requests are not limited; any other
request that matches no rule is charged to the `unmatched` policy (60 a minute by default,
`FINAXIS_RATE_LIMIT_UNMATCHED_*`, keyed per user or per address like the others) and then routed
as usual, so an unknown path is answered 404 (or 401 before it, for an anonymous caller: security
answers first) and an unsupported method 405, and the limit is only reached by a caller probing.
A `HEAD` request is matched as `GET`, because Spring MVC answers it with the `GET` handler (which
does all of its work and only drops the body): `HEAD` on the trial-balance export spends the
`tenant-export` bucket, never `unmatched`. A path outside `/api/v1` that is not excluded matches no
rule. `paths.enabled`
switches only the `excluded` list off, never the rules.

`unmatched` is one bucket per caller shared by every unnamed path and method together (`TRACE`
probes, typos, `/actuator/**` other than health), so a caller who probes one exhausts it for the
others; it never reduces what the named policies allow. A Redis failure is fail-open by default
(`fail-open: true`): the request is admitted and logged, and `429 rate_limiter_unavailable` is
answered only when `fail-open` is `false`.

The switches and every policy's `capacity`, `refill-tokens` and `refill-period` have
`FINAXIS_RATE_LIMIT_*` environment variables; `paths.excluded` and `paths.rules` have none and
change through configuration properties. Keep limits out of business logic.

**The `enabled` switch.** It is read when the application starts, so
`FINAXIS_RATE_LIMIT_ENABLED=false` and a restart turn limiting off in any image, however it was
built. The rate-limit beans are always registered (Spring AOT would fix a `@ConditionalOnProperty`
at image build). With the switch off:

- `RateLimitFilter`'s first check is `!properties.enabled`, so every request passes through and no
  `RateLimit-*` header is sent;
- the limiter's Redis connection is never opened (its bean is `@Lazy` and nothing asks for it);
- the `DeniedAccessAuditor` has no bucket, so it writes a row for every denial and says so in a
  startup `WARN`.

## Keys

- Authenticated: `rate-limit:{policy}:auth:{tenantId}:{userId}` when tenant context exists.
- Authenticated without tenant context: `rate-limit:{policy}:auth:global:{subject}`.
- Anonymous: `rate-limit:{policy}:anon:{remoteAddress}`.

`remoteAddress` is `request.remoteAddr`, which Tomcat's `RemoteIpValve` sets
(`server.request.header.forwarded.strategy: web-server`, #256) from `X-Forwarded-For` **only** when
the direct peer is listed in `finaxis.security.client-ip.trusted-proxies`; with the default empty
list it is always the peer. A client therefore cannot pick its anonymous bucket by sending a forged
`X-Forwarded-For` (or `Forwarded`, which is never read), and the number of anonymous keys is bounded
by the number of real client addresses. Two limits remain: an IPv6 client usually owns at least a
`/64`, so per-address anonymous buckets do not bound one IPv6 client; and the key is the remote
address text verbatim, so a listed proxy that writes `ip:port` entries would give one bucket per
source port (Traefik writes plain addresses; such a proxy is unsupported). Behind an unlisted proxy
every anonymous caller shares the proxy's bucket, so a deployment behind Traefik must list it (see
`docs/security/production-hardening.md`, "Forwarded headers"). Do not parse `X-Forwarded-For`
headers directly in application code; `ClientIpResolver` (the audit address) is the one exception.

## Named Policies And Path Rules

The policy set is a closed enum (`RateLimitPolicyId`); `RateLimitProperties` refuses to start unless
the configured `finaxis.rate-limit.policies` are exactly its entries. A request is matched against
`finaxis.rate-limit.paths.rules` in order and the **first** matching method and path wins, so a
specific rule must come before a catch-all. Each policy takes `capacity`, `refill-tokens` and
`refill-period` from `FINAXIS_RATE_LIMIT_<POLICY>_CAPACITY`, `..._REFILL_TOKENS` and
`..._REFILL_PERIOD` (the policy id upper-cased, `-` as `_`).

| Policy            | Default (per minute) | Used by                                                   |
|-------------------|----------------------|-----------------------------------------------------------|
| `auth-selection`  | 20                   | `POST /api/v1/auth/select-organisation`, `select-branch`  |
| `platform-read`   | 600                  | `GET /api/v1/auth/**`, `GET /api/v1/platform/**`          |
| `platform-command`| 120                  | other methods of `/api/v1/auth/**` and `/api/v1/platform/**` |
| `tenant-read`     | 600                  | `GET /api/v1/**`                                          |
| `tenant-command`  | 120                  | `POST`, `PUT`, `PATCH`, `DELETE` of `/api/v1/**`          |
| `tenant-export`   | 5                    | `GET /api/v1/tenant/audit-events/export`, `GET /api/v1/accounting/reports/trial-balance/export` |
| `accounting-report` | 60 | `GET /api/v1/accounting/reports/**`, `.../accounting/journals` |
| `member-search` | 30 | `POST /api/v1/members/search` |
| `member-verification` | 30 | `POST .../members/{id}/identifiers/{id}/verifications` and `.../changes/{id}/approve` |
| `member-change-proposal` | 30 | `POST /api/v1/members/{id}/changes` |
| `member-acknowledgement-code` | 30 | `POST .../members/{id}/acknowledgements/{id}/confirm` |
| `member-data-export` | 5 | `GET /api/v1/data-subject-requests/{id}/export` |
| `member-document-content` | 120 | `GET .../members/{id}/documents/{id}/content` and `.../changes/{id}/documents/{id}/content` |
| `unmatched` | 60 | Any request no rule names (unknown path, `TRACE`; `HEAD` counts as `GET`) |

### Accounting reports and journal search (`accounting-report`)

The accounting reports (trial balance, account ledger, roll-up, balance sheet, income statement)
and the journal search ([ADR 0051](../adr/0051-accounting-rest-api-surface.md), decision 12) each
run a bounded ledger aggregate, dearer than an ordinary read, so they share a policy of **60
requests per minute** by default (capacity 60, refill 60 per 1 minute), set with
`FINAXIS_RATE_LIMIT_ACCOUNTING_REPORT_CAPACITY`, `..._REFILL_TOKENS` and `..._REFILL_PERIOD`, keyed
per user and tenant like every policy (`rate-limit:accounting-report:auth:{tenantId}:{userId}`).
Its two rules, `GET /api/v1/accounting/reports/**` and the **exact** path
`GET /api/v1/accounting/journals`, sit before `GET /api/v1/**` in `RateLimitPathProperties.kt` and
`application.yaml` (`RateLimitPropertiesTests` pins the order). The exact path is the search only:
`/journals/{id}`, `/by-number/{n}` and `/{id}/lineage` are single-row reads and stay `tenant-read`,
and the journal reversal is a `tenant-command`.

### Member search (`member-search`)

`POST /api/v1/members/search` answers whether a whole identifier is registered, so a reader who
sees an identifier masked could try the hidden characters one by one. It has its own policy of **30
requests per minute** by default, keyed per user and tenant, set with
`FINAXIS_RATE_LIMIT_MEMBER_SEARCH_CAPACITY`, `..._REFILL_TOKENS` and `..._REFILL_PERIOD`. This slows
such guessing; it does not stop it, and like every policy it is fail-open. Its exact-path rule sits
before the `POST /api/v1/**` rule.

### Identity verification (`member-verification`)

The identity verification `POST`
(`/api/v1/members/{member_id}/identifiers/{identifier_id}/verifications`, #538) answers whether a
typed number matches the stored one, and so does the approval of a member change
(`/api/v1/members/{member_id}/changes/{change_id}/approve`, #545). They share one policy, with its own policy of **30 requests per minute** by
default, keyed per user and tenant, apart from the search's bucket, set with
`FINAXIS_RATE_LIMIT_MEMBER_VERIFICATION_CAPACITY`, `..._REFILL_TOKENS` and `..._REFILL_PERIOD`.

### Member change proposals (`member-change-proposal`)

`POST /api/v1/members/{member_id}/changes` (#545) answers whether a proposed value equals the one
held: by each entry's `changed` flag, or by refusing `member.change_empty`. A caller who sees a
value masked could so try its hidden characters. It has its own policy of **30 requests per
minute** by default, keyed per user and tenant, set with
`FINAXIS_RATE_LIMIT_MEMBER_CHANGE_PROPOSAL_CAPACITY`, `..._REFILL_TOKENS` and `..._REFILL_PERIOD`.
This slows such guessing; it does not stop it, and like every policy it is fail-open. Its rule sits
before the `POST /api/v1/**` rule.

### Acknowledgement codes (`member-acknowledgement-code`)

`POST /api/v1/members/{member_id}/acknowledgements/{acknowledgement_id}/confirm` (#548b) takes the
six-digit code a member received. It has its own policy of **30 requests per minute** by default,
keyed per user and tenant, set with `FINAXIS_RATE_LIMIT_MEMBER_ACKNOWLEDGEMENT_CODE_CAPACITY`,
`..._REFILL_TOKENS` and `..._REFILL_PERIOD`. It is not what stops guessing: the row counts 5 tries
a code and 5 codes a request, whether or not Redis answers. Its rule sits before the
`POST /api/v1/**` rule.

### Member data export (`member-data-export`)

The export answering an access request (#542) returns a member's identifiers in full. It has its
own policy of **5 requests per minute** by default, keyed per user and tenant, set with
`FINAXIS_RATE_LIMIT_MEMBER_DATA_EXPORT_CAPACITY`, `..._REFILL_TOKENS` and `..._REFILL_PERIOD`. Its
rule sits before the `GET /api/v1/**` rule.

### Member documents (`member-document-content`)

`GET /api/v1/members/{member_id}/documents/{document_id}/content` (#543) reads an object from the
document store and decrypts it, up to 5 MiB, on each request. It has its own policy of **120
requests per minute** per user and tenant, set with
`FINAXIS_RATE_LIMIT_MEMBER_DOCUMENT_CONTENT_CAPACITY`, `..._REFILL_TOKENS` and
`..._REFILL_PERIOD`. A file proposed with a change (#545) shares it. Their rules sit before
`GET /api/v1/**`.

### Audit export (`tenant-export`)

The audit CSV export ([ADR 0039](../adr/0039-global-search-and-audit-export.md), point 18) is a bulk
extraction, so it has its own, tighter policy: **5 requests per minute** by default (capacity 5,
refill 5 per 1 minute), set with `FINAXIS_RATE_LIMIT_TENANT_EXPORT_CAPACITY`,
`FINAXIS_RATE_LIMIT_TENANT_EXPORT_REFILL_TOKENS` and
`FINAXIS_RATE_LIMIT_TENANT_EXPORT_REFILL_PERIOD`.
The key is the usual per-user and tenant one, `rate-limit:tenant-export:auth:{tenantId}:{userId}`.
Its path rule `GET /api/v1/tenant/audit-events/export` sits **before** `GET /api/v1/**` in both
the defaults in `RateLimitPathProperties.kt` and `application.yaml`: without it the route would
fall under `tenant-read` and could be called 600 times a minute. A `429` carries the headers
above. The accounting trial-balance CSV export (ADR 0051, Q4) shares the policy through the rule
`GET /api/v1/accounting/reports/trial-balance/export`, which sits before both
`GET /api/v1/accounting/reports/**` (`accounting-report`) and the catch-all
(`RateLimitPropertiesTests` pins the order). The audit export and the trial-balance export share
**one** `tenant-export` bucket per user and tenant (key
`rate-limit:tenant-export:auth:{tenantId}:{userId}`, which carries the policy and not the path), so
five audit exports block a trial-balance export for a minute. That is intended.

The limiter is fail-open like every other policy (`fail-open: true`); a per-policy fail-closed mode
is not offered. During a Redis outage the 31-day window and the 10,000-row cap remain the bound on
one export. The global search, which is an ordinary read, reuses `tenant-read` and has no policy of
its own.

## Redis Topologies

The rate limiter uses Lettuce because deployments may use:

- standalone Redis for local development and small environments;
- Redis Sentinel for failover with a primary endpoint selected by Sentinel;
- Redis Cluster for sharded production deployments.

Local Compose uses a simple standalone Redis instance. Production should configure the appropriate
`spring.data.redis.*` topology:

```yaml
spring:
  data:
    redis:
      host: redis
      port: 6379
```

```yaml
spring:
  data:
    redis:
      sentinel:
        master: mymaster
        nodes:
          - redis-sentinel-1:26379
          - redis-sentinel-2:26379
```

```yaml
spring:
  data:
    redis:
      cluster:
        nodes:
          - redis-cluster-1:6379
          - redis-cluster-2:6379
```

Use Redis credentials from environment or secret stores. Do not commit production credentials.

The limiter keeps its own connection (Bucket4j needs a raw Lettuce connection with a byte-array
codec) on a Lettuce client built from **the configuration Spring Boot derives from
`spring.data.redis.*`**: the topology above, the database, credentials, TLS
(`spring.data.redis.ssl.*`) and client resources. That file is its whole connection
configuration; no code builds a Redis URI. Its command timeout alone is its own:
`finaxis.rate-limit.redis-timeout` (`FINAXIS_RATE_LIMIT_REDIS_TIMEOUT`, default `5s`), set on its
connection, because every API request waits on it, while the permission cache and the session
keep `spring.data.redis.timeout` (`FINAXIS_REDIS_TIMEOUT`, `2s`). Spring Boot has no property
for a second client's timeout. It is not Boot's client
itself, because Boot's `LettuceConnectionFactory` disposes its client when the context stops and
creates another when it starts (Spring's test context cache does so to idle contexts), which
closes any connection held on the old one and would leave the limiter failing open.

Fail-open waits for that 5 s when Redis stops answering without refusing connections; a refused
connection fails at once. A static master/replica topology
(`spring.data.redis.masterreplica.*`) is not supported by the limiter, as before.
`RateLimitRedisBackendIntegrationTests` proves it on a real Redis, a context stop and start
included.

## Response

Rejected requests return HTTP `429 Too Many Requests` with:

- `RateLimit-Limit`
- `RateLimit-Remaining`
- `RateLimit-Reset`
- `Retry-After`

The response body uses `application/problem+json` and does not expose internal keys or policy
details.

## Failure Mode

The default is fail-open for availability if Redis is temporarily unavailable
(`finaxis.rate-limit.fail-open`, one switch for every policy; none is fail-closed on its own).
Sensitive routes get a tighter policy by path rule instead, as the audit export does with
`tenant-export`. Failures are logged as warnings.

## Testing

Use unit tests for policy decisions and Testcontainers-backed integration tests for wired Redis
configuration. Do not add a second rate limiter.
