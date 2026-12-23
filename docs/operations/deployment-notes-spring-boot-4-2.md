# Deployment Notes: Spring Boot 4.2, Namastack 2.0 and AMQP 1.0 Consumers

> These notes describe that release only. RabbitMQ has since been removed: see
> [background-jobs.md](background-jobs.md#upgrading-to-the-release-without-rabbitmq).

For the deployment team. These notes cover three pull requests merged in order:

| PR | Change |
| --- | --- |
| #349 | Spring Boot 4.2, Spring Modulith 2.2, Namastack outbox 2.0 and the other dependency upgrades, with their configuration |
| #350 | The `@RabbitListener` consumers move to RabbitMQ's native AMQP 1.0; the Namastack outbox keeps publishing over AMQP 0.9.1 |
| The properties-first PR | Custom configuration code replaced by properties: the rate limiter's Redis client built from Spring Boot's Redis configuration, Namastack's idempotency header, an unused pagination customizer and the production profile's repeated mail settings removed |

Nothing here needs a new required variable. The checklists say what to check before the first
deploy, what may need changing, and what to verify afterwards.

## Before the first deploy

- [ ] **RabbitMQ is 4.0 or later** (#350). AMQP 1.0 is native to RabbitMQ 4; compose and the
  tests run 4.3.2. Check with `rabbitmq-diagnostics server_version`. Both protocols use the same
  port and credentials (`FINAXIS_RABBITMQ_*`); nothing else changes on the broker.
- [ ] **RabbitMQ is up and reachable before the application starts** (#350). The application now
  refuses to start while RabbitMQ cannot be reached (it used to start without its consumers);
  Coolify restarts it until the broker answers. The outbox keeps every event in PostgreSQL in the
  meantime, so nothing is lost.
- [ ] **Schedule the first start for a quiet period** (#349). On its first start Namastack 2.0
  builds four new indexes on `outbox_record` with a plain `CREATE INDEX IF NOT EXISTS`, which
  blocks writes to `outbox_record` (and so every transaction that emits an event) until it
  finishes. The table keeps completed records; check its size first:
  `SELECT count(*) FROM outbox_record;`. The five Namastack 1.x indexes stay in place.
- [ ] **No `SERVER_FORWARD_HEADERS_STRATEGY` in any environment** (#349). Spring Boot 4.2
  deprecated `server.forward-headers-strategy`; the application now sets
  `server.request.header.forwarded.strategy: web-server`, and Spring Boot refuses to start when
  both are set. Remove the old variable if an environment has it. Forwarded headers are still
  believed only from `FINAXIS_CLIENT_IP_TRUSTED_PROXIES`.
- [ ] **No override of `SPRING_RABBITMQ_PUBLISHER_CONFIRM_TYPE`, `SPRING_RABBITMQ_PUBLISHER_RETURNS`
  or `SPRING_RABBITMQ_TEMPLATE_MANDATORY`** (#349). Namastack 2.0's publisher refuses to start
  without `correlated` confirms, and unroutable messages are failed (and retried) only with
  returns and mandatory on.

## Environment variables

No `FINAXIS_*` variable is renamed or removed.

| Variable | Change | PR | Action |
| --- | --- | --- | --- |
| `FINAXIS_RABBITMQ_HOST` / `_PORT` / `_USERNAME` / `_PASSWORD` | Now also configure the AMQP 1.0 client (`spring.amqp.rabbitmq.*`) | #350 | None |
| `FINAXIS_REDIS_TIMEOUT` | **New, optional**, default `60s`: the command timeout of the permission cache's and the session's Redis calls (`spring.data.redis.timeout`), the Lettuce default they already ran with. Later lowered to `2s` (ADR 0063, D15) | Properties-first | None |
| `FINAXIS_RATE_LIMIT_REDIS_TIMEOUT` | **New, optional**, default `5s`: the rate limiter's own Redis command timeout (`finaxis.rate-limit.redis-timeout`), how long a request waits on a Redis that stops answering before the limiter fails open; the 5 s it always had | Properties-first | None |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | Now sets the collector for all three signals: its base URL, e.g. `http://collector:4318`; each exporter appends `/v1/traces`, `/v1/logs` or `/v1/metrics` | #349 | Optional: replace three per-signal variables with this one |
| `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` / `_LOGS_` / `_METRICS_` | Unchanged; still override one signal (a full URL) | #349 | None |
| `SERVER_FORWARD_HEADERS_STRATEGY` | Must not be set (see above) | #349 | Remove if present |
| `JAVA_TOOL_OPTIONS` | The JVM image adds `--enable-native-access=ALL-UNNAMED` (Netty, under the AMQP 1.0 client) | #350 | None for the image. A JVM started outside it other than with `java -jar` (whose manifest grants it) should pass the flag, or the JDK logs a restricted-method warning |

## Images and the build

- **Spring Cloud Bindings are switched off in the image build** (#349): the Paketo Spring Boot
  buildpack adds them, and they fail Spring Boot 4.2 at startup (`EnvironmentPostProcessor` class
  not found). `bootBuildImage` sets `BP_SPRING_CLOUD_BINDINGS_DISABLED=true`. Anyone building the
  image another way (`pack`, a different builder) must set it too.
- **The builder is Spring Boot 4.2's default** (supersedes #349's pin to
  `paketobuildpacks/builder-noble-java-tiny`): `paketobuildpacks/ubuntu-resolute-builder` (Ubuntu
  26.04) with the matching distroless-style `ubuntu-resolute-run-tiny` run image. `bootBuildImage`
  names neither, so a later Spring Boot upgrade moves them. The image's operating system
  therefore changes from Ubuntu 24.04 to 26.04.
- **The buildpack list is explicit** (it replaces the builder's own): the language buildpack
  (`paketo-buildpacks/java`, or `java-native-image` for a native build) followed by
  `docker.io/paketobuildpacks/health-checker:latest`, which is an unpinned tag by decision.
- **The image carries `thc`, the Tiny Health Checker** (`BP_HEALTH_CHECKER_ENABLED=true`), on
  `PATH` and linked at `/workspace/health-check`, because the run image has no shell or curl. A
  buildpack image **cannot embed a Docker `HEALTHCHECK`**, so the orchestrator runs the command:
  `/workspace/health-check` exits 0 on a 2xx answer and 1 otherwise. It probes
  `/actuator/health` on port 8081 by default (`BPE_DEFAULT_THC_PATH`/`BPE_DEFAULT_THC_PORT`
  at build time); set `THC_PORT` at run time if `FINAXIS_SERVER_PORT` is changed.
- **The JVM image has an AOT cache** (`BP_JVM_AOTCACHE_ENABLED=true`, JDK 24+; not set for a
  native image). The buildpack trains it by starting the AOT-processed application during the
  build (`-Dspring.aot.enabled=true -Dspring.context.exit=onRefresh`), and that start-up needs
  PostgreSQL, RabbitMQ and Redis. **CI provides them** as service containers
  (`container-image.yml`, the compose file's versions, on the ports `application.yaml` defaults
  to) and sets `FINAXIS_BUILD_NETWORK=host` so the build container reaches them. A build without
  them (local, or any other pipeline) still succeeds: the training run fails at Flyway ("Training
  run exited with an error" in the log), the buildpack keeps the partial cache it wrote, and the
  cache then covers start-up only that far. To train fully locally, start `docker compose up -d
  postgres rabbitmq redis` and build with `FINAXIS_BUILD_NETWORK=host`; Spring AOT freezes bean
  conditions at build time, so the application cannot be trained without its services by
  switching properties off.
  The JVM refuses a cache recorded with different module options, so a JVM flag that changes
  module handling (`--enable-native-access`) must be the same in the training run and the
  running container: the image build passes it as a build-time `JAVA_TOOL_OPTIONS` for the
  training and as `BPE_APPEND_JAVA_TOOL_OPTIONS` for the launch. Add such a flag to both, or the
  container logs `[error][aot] Mismatched values for property ...` and runs without the cache.
- **Spring Cloud's refresh scope is off** (`spring.cloud.refresh.enabled: false`). Spring Cloud
  2026.0 brought Resilience4j 2.4, whose `*RefreshScopedRegistryAutoConfiguration` classes make the
  circuit breaker and time limiter registries `@RefreshScope` whenever that scope exists, and
  Spring AOT cannot generate code for it, so `processAot` (and with it `bootBuildImage`) failed.
  Every image build on `main` after #349 failed there, so **no image carrying Spring Boot 4.2 was
  published until this change**: `latest` and the `main-jvm` tag still point at the last Spring
  Boot 4.1 image, and the first deploy of this image is also the first of everything in this
  document. The application loads no configuration at run time and exposes no refresh endpoint, so
  nothing is lost; AOT reads the property at build time, so a run-time variable cannot turn the
  scope back on in a built image. `SpringCloudRefreshScopeConfigurationTests` pins it.
- **The JDK in `.sdkmanrc` (Oracle GraalVM 25.0.4) is the build toolchain only**, for Gradle,
  the compiler and `processAot`, locally and in CI. The image's own JVM comes from the buildpack
  (`BP_JVM_VERSION=25.*`).
- **The native image has not been rebuilt** with the AMQP 1.0 client (its build needs more memory
  than CI has). The JVM image is what deploys, as before.

## Behaviour to know

- **Health.** `/actuator/health` gains an `amqprabbit` component (the AMQP 1.0 connection) beside
  `rabbit` (AMQP 0.9.1, the outbox publisher) (#350).
- **Two RabbitMQ connections per instance** (#350): in the RabbitMQ management UI, one AMQP 0-9-1
  connection (the outbox publisher, Java client 5.x) and one AMQP 1.0 connection (the consumers
  and the topology, client 1.x).
- **Metrics** (#349): `outbox.records` no longer reports `status="completed"` (Namastack 2.0;
  `NEW` and `FAILED` remain). Update any dashboard or alert that reads the completed count. The
  `<name>.active` long-task timers (`http.server.requests.active`, `outbox.record.process.active`)
  are kept.
- **Message headers** (properties-first PR): messages the outbox publishes carry
  `Idempotency-Key` (the outbox record id, stable across retries) instead of
  `X-Outbox-Record-Key`. Nothing in the application read the old header; anything outside it
  that inspects messages must switch.
- **Rate limiting during a Redis outage** (properties-first PR): unchanged. The limiter's client
  is now built from Spring Boot's Redis configuration, but keeps its own 5 s command timeout
  (`FINAXIS_RATE_LIMIT_REDIS_TIMEOUT`), so when Redis stops answering without refusing
  connections a request still waits at most 5 s before the limiter fails open. The permission
  cache and the session keep the 60 s Lettuce default (`FINAXIS_REDIS_TIMEOUT`).
- **Mail** (properties-first PR): no change in behaviour. `application-production.yaml` no longer
  repeats the base file's SMTP server, credentials and `finaxis.email.*`; it adds only SMTP
  authentication and STARTTLS, as before. SMTP is set entirely with `FINAXIS_SMTP_*`
  (`spring.mail.*`).

## After the deploy

- [ ] `/actuator/health` is `UP`, including `rabbit` and `amqprabbit`.
- [ ] The RabbitMQ management UI shows the two connections per instance described above.
- [ ] `SELECT status, count(*) FROM outbox_record GROUP BY status;` shows `NEW` draining to
  `COMPLETED` and no growing `FAILED` count.
- [ ] A membership activation in a test tenant produces its welcome-email job in JobRunr.

## Rollback

- **To before #350:** the AMQP 0.9.1 listeners resume; the queues, exchanges and messages are the
  same, and nothing persisted differs.
- **To before #349:** the `outbox_record` table and its payloads are unchanged between Namastack
  1.11 and 2.0, and the 1.x indexes were kept for exactly this rollback window (Namastack's 2.0
  migration guide); the four 2.0 indexes stay and 1.11 ignores them. Keep
  `namastack.outbox.processing-groups.enabled` at its default (`false`) until no 1.11 instance
  runs.
- **The properties-first PR** changes no stored data; rolling it back restores the old header.
