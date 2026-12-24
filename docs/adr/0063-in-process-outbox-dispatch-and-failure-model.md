# ADR 0063: In-Process Outbox Dispatch, And Designing Every External Call To Fail

## Status

**Accepted, 2026-12-23**, by the owner, with the recommended answer to each question under
"Settled questions". Implemented by the slices under "Delivery".

This supersedes [ADR 0045](0045-consume-integration-events-over-amqp-1-0.md) and amends:

- [ADR 0004](0004-membership-activation-notification-pipeline.md): the reference event pattern;
- [ADR 0006](0006-keycloak-outbox-coordination.md): the steps and retries of the Keycloak job;
- [ADR 0008](0008-transactional-outbox-over-direct-amqp.md): Namastack stays the only outbox, but
  dispatches to handlers in the process instead of a broker;
- [ADR 0016](0016-email-delivery-transport-and-retry-classification.md): an SMTP credential
  failure is no longer permanent.

## Context

Today an event travels `transaction -> Namastack outbox -> RabbitMQ -> listener -> JobRunr job`.
The application is one deployable, so the broker only carries messages from the application to
itself. Each listener validates a message and queues one job.

### Inventory: events with an effect (5)

| Target (`finaxis.lifecycle.`) | Raised by | Effect |
| --- | --- | --- |
| `organisation.activated` | tenant activation | creates and approves the initial administrator |
| `user.keycloak-provisioning-requested` | user approval | Keycloak user, link, email, activation |
| `user.application-invite-requested` | user approval | organisation invite email |
| `user.invitation-resend-requested` | invitation resend | Keycloak email again |
| `membership.activated` | membership activation | welcome email |

### Inventory: events without an effect (21)

| Group | Targets |
| --- | --- |
| Organisation (5) | approval-requested, rejected, suspended, reactivated, deprovisioned |
| Branch (7) | approval-requested, activated, suspended, reactivated, closed, user-assigned, user-revoked |
| Settings and dates (6) | settings-updated, business-date-initialized, -advanced, -reopened, cob-started, cob-completed |
| Roles (2) | role-assigned, role-revoked |
| User (1) | deactivation-assignment-revoked, which our own listener rejects |

Twenty go to two queues with no consumer. In addition, 16 transitions publish an in-process
`InternalTransitionEvent`, of which only the membership `REINVITE` is used (cache eviction).

### Inventory: effects outside the outbox

| Effect | Mechanism today |
| --- | --- |
| Transition log, audit row, configuration change | the business transaction |
| Refusal audit rows, bootstrap failure record | a separate transaction, to survive the rollback |
| Permission-cache eviction | in memory: inside the transaction for roles, after commit for members |
| Daily-balance build, tenant data re-key | queued after commit; a crash can lose it until recovery |
| Re-run of a failed Keycloak job | queued inside the transaction on JobRunr's own connection |
| Six recurring jobs | JobRunr schedule |

### What goes wrong today

Each item was read in the code of this repository or of the library version it uses. Only the first
was also reproduced.

1. **A short database outage stops all background work until a restart.** Free JobRunr stops its
   own worker when its heartbeat or polling hits storage errors, and does not start it again. In a
   test of JobRunr 9.1.1 with a 5-second poll and no connection pool, the worker stopped 3 seconds
   after PostgreSQL went away and was still stopped 40 seconds after it returned. Calling
   `start()` on the same instance resumed work. A connection pool may delay the stop; it does not
   add a restart.
2. **Every Keycloak failure looks the same.** A wrong secret, a rejected email, a `429` and an
   outage all become one `IdentityProvisioningException` with the same retries. `Retry-After` is
   ignored.
3. **An SMTP credential failure loses email.** It is classified as permanent, so each email
   attempted while the password is wrong is never retried.
4. **The Keycloak deadline can cut a healthy call.** The time limiter is 10 s, but one call may
   spend 5 s connecting and 10 s reading. A create that is cut may still succeed in Keycloak.
5. **A slow Keycloak does not open its circuit breaker** unless calls fail: the slow-call
   threshold is the library's 60 s, which the 10 s limiter never lets a call reach.
6. **The invitation email blocks activation.** Keycloak sends it through its own SMTP server. If
   that fails, the membership is not activated, and a later failure sends the email again.
7. **An existing Keycloak account can be mistaken for the new user.** The lookup falls back to the
   username without comparing the email, and linking an account that already belongs to another
   user is silently ignored.
8. **A tried and failing dispatch reads `FAILED` while JobRunr is still retrying it**, so an
   operator cannot tell a job that will recover from one that needs help.
9. **A failed welcome or organisation-invite email has no recovery route.** The JobRunr dashboard
   is off in production.
10. **A Redis outage can fail or stall API requests.** The permission cache and session wait up to
    60 s and a cache error is not turned into a database read.
11. **A Keycloak outage reaches API authentication.** Signing keys are cached in the process for a
    limited time; after that a token cannot be verified. The key request may wait 30 s.
12. **A revoked permission can work for up to 5 minutes.** Role changes evict before commit, and
    an instance evicts only the branch selections it cached itself although Redis is shared.

## Decisions: the pipeline

**D1. RabbitMQ is removed in one release**: both starters, `namastack-outbox-rabbit`, every
listener, the topology, the settings, the compose service, the test container and
`finaxis.amqp.*`.

**D2. Namastack stays the only outbox and JobRunr the only job engine.** An outbox record is
dispatched to an `@OutboxHandler` in the process.

```text
business transaction: state + ledger + audit + outbox record
                              |
                       Namastack outbox
        +--------------+------+--------+---------------+
   direct handler    JobRunr       Temporal          NATS
   database only     one step     many steps     other services
      (now)           (now)     (with payments)     (later)
```

**D3. Where work runs.** Use the first row that fits.

| Place | When |
| --- | --- |
| Same transaction | it must be true when the caller is told it succeeded |
| After commit, in memory | losing it is harmless and time-bounded |
| Direct outbox handler | database only, repeatable, under about 1 s, one tenant |
| Outbox, then JobRunr | any network call, slow or bulk work, long retries, operator re-run |
| JobRunr schedule | time triggers it |
| Temporal | waits for a callback, spans external steps, or needs compensation |
| NATS | a separately deployed service must react |

A handler never makes a network call. No network call is made inside a database transaction.

**D4. Only consumed events are published.** The 21 events above and the 15 unused in-process events
go. Transition and audit rows already record the facts. An event returns with its first consumer.
Each remaining event is its own class, because Namastack selects handlers by class, and each
handler has an explicit stable id, because the id is stored in the record.

**D5. Temporal is the engine for long-running flows, introduced with the first payment flow.** An
outbox handler starts the workflow with the payment reference as its id, the reuse policy
`REJECT_DUPLICATE`, and "already started" treated as success. Temporal checks closed ids only
within its retention period, so the ledger's unique source reference remains the final guard. One
posting stays one PostgreSQL transaction inside one activity. JobRunr keeps single-step work.

## Decisions: the failure model

**D6. Four rules hold for every external call.**

1. The intent is committed before the call, so a crash cannot lose it.
2. Every attempt has a deadline, and every sequence of attempts has an end.
3. Repeating a call is safe, or the call checks what happened before repeating.
4. When attempts end, the work is visible and a person can run it again. Nothing is dropped.

**D7. An adapter turns each failure into one of six kinds.** The kind, not the exception's message,
decides what happens. The set is closed and lives in `common`.

| Kind | Examples | Response |
| --- | --- | --- |
| `UNAVAILABLE` | refused, connect timeout, `500`, `502`-`504`, SMTP `4xx`, open circuit | retry with backoff |
| `RATE_LIMITED` | `429`, or `503` with `Retry-After` | wait as told, at most 6 h |
| `OUTCOME_UNKNOWN` | read timeout or reset after a write was sent | look before repeating |
| `MISCONFIGURED` | `401`, `403`, SMTP login refused, integration switched off | alert at once, keep retrying |
| `CONFLICT` | `409` | read again, then continue or reject |
| `REJECTED` | `400`, `422`, invalid address, identity mismatch | stop, show, wait for a person |

An unrecognised failure is `UNAVAILABLE`: retrying is safe under D6 and dropping is not.

**D8. Only the job engine retries.** Adapters and HTTP clients make one attempt. Nested retries
multiply load on a service that is already struggling. The delay is `min(3^n seconds, 6 h)` with
20% jitter and 20 retries, about three days, so work survives a weekend outage. `RATE_LIMITED`
uses the larger of that delay and `Retry-After`. JobRunr's own `RetryFilter`
has no longest delay, so `JobRetryFilter` schedules the retry instead: handlers throw a
do-not-retry `JobFailureException`, which JobRunr's filter leaves alone and ours reads.

**D9. Deadlines nest.** Connect 3 s and read 10 s; the total limit is 20 s, above their sum, so the
limiter is a backstop and not the usual cause of failure.

**D10. A struggling service is left alone.** Each integration has its own circuit breaker and its
own concurrency limit (default 4), so slow Keycloak calls cannot occupy every worker. The breaker
counts only `UNAVAILABLE` and `OUTCOME_UNKNOWN`, and opens when half the calls take over 5 s. A
`REJECTED` user must not open the circuit for everyone else.

**D11. The Keycloak job is split so each step can fail alone.**

| Step | If it fails or repeats |
| --- | --- |
| 1. Find by email, then username | a username match with another email is `REJECTED` |
| 2. Create if absent | `409` or an unknown outcome returns to step 1 |
| 3. Link the account | a subject linked to another user is `REJECTED`, never ignored |
| 4. Mark invited, activate the membership | database only; each step skips if done |
| 5. Record success and request the invitation email | one transaction, through the outbox |
| 6. Send the invitation email | its own job; its failure no longer undoes or repeats 1-5 |

**D12. Email prefers a duplicate to a loss.** SMTP cannot say whether a message was accepted when
the connection drops after sending, so `OUTCOME_UNKNOWN` retries. The per-job send-once guard
stays and covers the Keycloak email too. A crash between sending and recording can still send
twice.

**D13. State says what is happening.** A dispatch stays `PENDING` while retries remain, with its
last failure kind recorded, and becomes `FAILED` only when they end. The first and the final
failure are audited; each attempt is a metric. Every job kind has an authorised, audited re-run
route, for one item or for all failures of one kind after an outage. Existing `FAILED` semantics
on the invitation and bootstrap routes are kept.

**D14. The engines are supervised.**

- One image serves both shapes of deployment: the job worker beside the web API, or in containers
  of its own. `FINAXIS_JOBS_WORKER_ENABLED` decides per container, at start. At least one container
  runs a worker.
- Where a worker is switched on, a supervisor checks it every 10 s and starts it when it has
  stopped without being asked to. It never starts a worker during shutdown.
- JobRunr's own health check and server metrics stay on. A stopped worker makes its instance not
  ready. It fails liveness, which restarts the container, only when the worker will not start
  although the database answers: a restart does not mend a database.
- An unpolled outbox is reported by metric and log.
- Outbox dispatch retries for about an hour (20 retries, 5 minutes at most between them). A record
  that still fails stays `FAILED` and alerts.
- A job killed by a crash is found and run again by JobRunr, which D6 rule 3 makes safe.

**D15. Dependencies on the request path degrade in a chosen direction.**

| Dependency | When it fails |
| --- | --- |
| PostgreSQL | requests fail; committed intents wait; workers resume by D14 |
| Redis, permission cache | read the database instead: slower, never less strict |
| Redis, session | requests that carry the signed organisation header still work |
| Redis, rate limiter | unchanged: admits the request |
| Keycloak, signing keys | 5 s timeout; keep using known keys for up to 1 h; otherwise `503` |
| Document store (#747) | its own circuit, and separate limits for uploads and downloads; `503` with `Retry-After`; the purge job stops early and runs again |
| Telemetry, Sentry | dropped; never delays or fails work |

Redis commands time out after 2 s instead of 60 s. Tokens already issued keep working during a
Keycloak outage until they expire; nobody can log in or refresh.

**D16. Payloads carry identifiers.** Jobs read the email address and name when they run. Completed
outbox records are deleted after 7 days. This reverses the decision under #275 to accept personal
data in job inputs, because the payloads are being rewritten anyway.

## Failure walk-throughs

| What happens | Result |
| --- | --- |
| Crash before commit | nothing happened; the caller retries with its idempotency key |
| Crash after commit, before dispatch | the outbox record is dispatched on restart |
| Crash after queuing, before the record completes | dispatched again; the same job id queues once |
| Keycloak down for two days | retried until it returns; each delay is at most about 7 h |
| Keycloak slow | the circuit opens; other jobs keep their workers |
| Keycloak answers `429` | the job waits as told; the circuit does not open |
| Create times out but succeeded | the next attempt finds the account by email and links it |
| Keycloak secret rotated | alert at once; jobs succeed after the fix without a re-run |
| Keycloak's SMTP down | the member is active; only the email job retries |
| Membership revoked while waiting | the job ends as cancelled, as today |
| Retries end | `FAILED`, alert, and the re-run route |
| PostgreSQL restarts | the supervisor restarts the worker within about 10 s of its return |

## Alerts

| Signal | Threshold |
| --- | --- |
| Any `MISCONFIGURED` failure | immediately |
| Worker stopped, or outbox not polled | 2 minutes |
| Oldest undispatched outbox record | 5 minutes |
| Any `FAILED` outbox record or job | immediately |
| Circuit open | 10 minutes |

Metric labels are the integration and the outcome (success or the kind): never an email or an identifier.

## Delivery

One release, as stacked pull requests, each passing `./gradlew qualityGate` on its own base.

| Slice | Content |
| --- | --- |
| 1 | Permission cache: evict after commit, across instances (item 12). Independent. |
| 2 | JobRunr supervisor (D14, item 1). Independent and the most urgent. |
| 3 | Failure kinds, retry policy, Keycloak and SMTP adapters (D7-D13, without the re-run routes) |
| 4 | Typed events and outbox handlers; RabbitMQ and unused events removed (D1-D4, D16) |
| 5 | Daily-balance and re-key requests move onto the outbox; the re-run routes (D13) |
| 6 | Redis and signing-key behaviour (D15) |
| 7 | Alerts, runbooks, `CLAUDE.md` and the amended ADRs |

**Switching over.** Waiting outbox records name the RabbitMQ handler and cannot be dispatched after
the change. Before deploying: stop writes, wait until no outbox record is `NEW`, no consumed queue
holds a message and no Keycloak or invite job is waiting, deal with `FAILED` records, then deploy.
The new release refuses to start while a `NEW` record names a handler it does not have.

**Proving it.** Each kind in D7 has a test against a stub server for both Keycloak and SMTP. Network
faults (refused, slow, reset after sending) come from the same local stub servers. A test stops and
starts PostgreSQL under a running worker. Each arrow in D2 has a crash test that repeats the step.

## Consequences

- One fewer server per country, no AMQP clients, and startup no longer depends on a broker.
- PostgreSQL is the only buffer, so its backlog must be watched.
- A long outage recovers up to about 7 h after the service returns unless an operator uses the
  re-run.
- More code around each integration. A new one must declare its kinds, limits and re-run route.
- A bad credential now builds up waiting work instead of losing it.

## Alternatives considered

- **Keep RabbitMQ**: its costs buy nothing while there is one deployable.
- **JobRunr through Spring Modulith's transactional storage**: in a test, queuing an existing job
  id inside a business transaction silently rolled back the earlier writes.
- **db-scheduler for outbox and jobs**: passed the same test and is the fallback. Not chosen,
  because all 13 job kinds, the send-once guard and the re-run would move.
- **PGMQ, Debezium, Redis Streams**: an extension, a service, or a store that cannot commit with
  PostgreSQL.
- **Temporal for everything**: every email would depend on its cluster, and an outbox would still
  be needed.
- **JobRunr Pro**: advertises database fault tolerance, but D14 needs only a small supervisor.

## Settled questions

| # | Question | Decision |
| --- | --- | --- |
| Q1 | How long do external jobs retry? | About three days, to survive a weekend |
| Q2 | Existing Keycloak account, same username, other email? | Refuse, for a person to resolve |
| Q3 | Accept known signing keys during a Keycloak outage, for how long? | One hour |
| Q4 | Delete completed outbox records? | After 7 days |

Q3 has a cost: a key withdrawn in an emergency stays accepted for up to an hour if Keycloak is
unreachable at the same time.
