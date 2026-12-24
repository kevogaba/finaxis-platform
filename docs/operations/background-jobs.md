# Background jobs: the worker and its supervisor

A JobRunr worker runs the jobs this platform queues (Keycloak provisioning, emails, projections)
and the recurring ones (the business-date advance, the accounting proofs, retention).

## Where the worker runs

One image serves every shape. `FINAXIS_JOBS_WORKER_ENABLED` decides when the container starts:

| Deployment | Web/API containers | Worker containers |
| --- | --- | --- |
| Together (default) | `true` | none |
| Separate | `false` | `true`, with no traffic routed to them |

- **At least one container must run a worker.** Without one, jobs are queued and never run, and no
  instance reports it: each is healthy for what it was asked to do.
- A web/API container still queues jobs and registers the recurring ones. Every container also
  dispatches the outbox: the switch covers JobRunr only.
- A worker container is the same application, so it needs the same configuration and secrets, and
  serves its health endpoints on port 8081.
- The switch is applied when the container starts. Never build the image with it off: Spring AOT keeps the worker bean only when it is on at
  build time, and such an image could never run a worker.

### Settings

All are read when the container starts, so they can differ between containers of one image.

| Variable | Default | What it does |
| --- | --- | --- |
| `FINAXIS_JOBS_WORKER_ENABLED` | `true` | Runs a worker in this container |
| `FINAXIS_JOBS_WORKER_COUNT` | from the processors | Jobs this container runs at once. Each may hold a database connection, so size the pool with it |
| `FINAXIS_JOBS_WORKER_POLL_INTERVAL_SECONDS` | `15` | How often it looks for work; at least 5 |
| `FINAXIS_JOBS_WORKER_STOP_WAIT` | `10s` | How long running jobs may finish when it stops |
| `FINAXIS_JOBS_WORKER_CHECK_INTERVAL` | `10s` | How often the supervisor checks it |
| `FINAXIS_JOBS_RETRY_MAX` | `20` | Retries of a failed job before a person must look at it |
| `FINAXIS_JOBS_RETRY_FIRST_DELAY` | `3s` | The wait before the first retry; each later one is three times longer |
| `FINAXIS_JOBS_RETRY_MAX_DELAY` | `6h` | The longest wait, also when a service asks for more |
| `FINAXIS_JOBS_WORKER_METRICS_ENABLED` | `true` | Publishes that worker's own metrics |
| `FINAXIS_JOBS_STATE_METRICS_ENABLED` | `false` | Publishes the job counts by state. They come from the shared database, so switch it on in one container only |
| `FINAXIS_JOBS_DELETE_SUCCEEDED_AFTER` | `36h` | Moves succeeded jobs to deleted after this. Read by the containers that run a worker |
| `FINAXIS_JOBS_PURGE_DELETED_AFTER` | `72h` | Removes deleted jobs for good after this. As above |
| `FINAXIS_JOBS_DASHBOARD_ENABLED` | `true`; `false` in `production` | Serves the dashboard from this container |
| `FINAXIS_JOBS_DASHBOARD_PORT` | `8000` | Its port |
| `FINAXIS_JOBS_DASHBOARD_USERNAME`, `FINAXIS_JOBS_DASHBOARD_PASSWORD` | none | Its login |

JobRunr's own `*.enabled` properties are bean conditions, frozen when the image is built.
`JobWorkerConfiguration` and `JobStateMetrics` apply the ones above again at start. The remaining
one, `jobrunr.job-scheduler.enabled`, cannot be changed per container and must stay on: every
container queues jobs.

Failed jobs are never deleted automatically.

### The dashboard

It shows job inputs, which include personal data, and can delete and requeue jobs. JobRunr serves
it with no login unless **both** the username and the password are set. In the `production` profile
the container refuses to start with the dashboard on and either one missing. The login travels
unencrypted, so keep the port inside the network, or behind a TLS proxy.

## What stops the worker

JobRunr's open-source worker shuts itself down when it cannot reach the database, and never starts
again by itself.

`JobRunrWorkerSupervisor` checks the worker every 10 seconds
(`FINAXIS_JOBS_WORKER_CHECK_INTERVAL`), on containers where it is switched on. When it finds it
stopped and the database answers, it starts it again. Work queued during the outage was committed
with the change that asked for it, and runs then. A job that was running when the worker died is
found by JobRunr and run again.

## When a job fails

A failed job runs again after 3 s, 9 s, 27 s and so on, up to every 6 hours, each with up to 20%
added at random. The defaults end after 20 retries, about three days. Only this schedule retries:
no client of Keycloak, mail or the document store repeats a call.

A call to another service fails as one of six kinds
([ADR 0063](../adr/0063-in-process-outbox-dispatch-and-failure-model.md), decision 7):

| Kind | Meaning | Then |
| --- | --- | --- |
| `UNAVAILABLE` | It is down, or answered with a server error | retried |
| `RATE_LIMITED` | It asked us to slow down | retried, no sooner than it asked |
| `OUTCOME_UNKNOWN` | The answer was lost after we sent something | retried; the job looks first at what happened |
| `MISCONFIGURED` | Our credentials or settings are refused, or the integration is off | retried; fix it and the jobs succeed by themselves |
| `CONFLICT` | It already has what we asked for | retried after reading it again |
| `REJECTED` | It will never accept this request | not retried; a person decides |

A job whose code no longer exists, and a recurring job's own failure, are not retried either: the
recurring job runs again at its next time. Running a failed job again by hand gives it all its
retries again.

At most four calls to one service run at once in a container. When half of the recent calls fail or
take over 5 s, its circuit opens and calls fail at once as `UNAVAILABLE` for 30 s. `REJECTED`,
`RATE_LIMITED` and `MISCONFIGURED` answers are no failure to it, but slow ones still count as slow.

The document store (`documentStore`) is called by web requests as well as by the purge job. Its
uploads and its downloads have separate limits
([settings](coolify-deployment.md)), its calls count as slow from 10 s, and while it is down a
request is answered `503 document_store.unavailable`. The purge job stops after three rows in a row
that the store could not serve; the rows stay, and its next hourly run takes them again.

**If a server dies during a job's very last attempt**, the job ends `FAILED` in JobRunr while its
`identity_dispatch_log` row still says `PENDING`. Run it again as any failed job.

## Running failed jobs again

A job whose retries have ended stays `FAILED` until a person runs it again. After an outage longer
than the retries, or once a cause is mended:

1. List them: `GET /api/v1/platform/failed-jobs`. Each has a `kind` and a `failure`.
2. Mend the cause. A job that failed for a cause still there fails again, with all its retries.
3. Run one again with `POST /api/v1/platform/failed-jobs/{job_id}/rerun`, or every one of a kind
   with `POST /api/v1/platform/failed-jobs/rerun`, repeated while it answers `more: true`.

It is safe to repeat: a job runs under its own id, and first checks what is already done. The two
permissions are `background_job.view` and `background_job.rerun`, held by the platform super
administrator, and each re-run is audited. A tenant's own administrators retry one invitation with
`POST /api/v1/memberships/{membership_id}/invitation/retry`.

## The outbox

A change that needs a job records it in the outbox with the change itself, and the job is queued
right after ([transactional outbox](../architecture/transactional-outbox.md)). Every container
dispatches it, whether or not it runs a worker.

| Variable | Default | What it does |
| --- | --- | --- |
| `FINAXIS_OUTBOX_COMPLETED_RETENTION` | `7d` | How long a dispatched record is kept |
| `FINAXIS_OUTBOX_RETENTION_SCHEDULE` | `0 17 3 * * *` | When older ones are deleted, in batches |

Find what waits or failed (`NEW` for more than a few minutes, or `FAILED`), as the owner role:

```sql
SELECT id, status, handler_id, failure_count, failure_reason, created_at
FROM platform_runtime.outbox_record
WHERE status = 'FAILED' OR (status = 'NEW' AND created_at < now() - interval '5 minutes')
ORDER BY created_at;
```

Failed records are never deleted automatically. After fixing the cause, dispatch one again:

```sql
UPDATE platform_runtime.outbox_record
SET status = 'NEW', failure_count = 0, next_retry_at = now()
WHERE id = '<id>' AND status = 'FAILED';
```

### The start is refused: records wait for a handler this release lacks

A waiting record names the handler that must run it. When a release no longer has that handler, the
work would be lost silently, so the application refuses to start and names the handler ids.

1. Go back to the previous release.
2. Stop writes and let it finish: wait until no record is `NEW`.
3. Deal with the `FAILED` ones, then deploy again.

### Upgrading to the release without RabbitMQ

Its records name handlers this release does not have, so drain them first:

1. Stop web traffic to the old release and leave it running.
2. Wait until no `outbox_record` is `NEW` and no RabbitMQ queue holds a message.
3. Wait until no Keycloak or invite job is waiting to run: their stored form has changed.
4. Run again or resolve what is `FAILED` in the outbox and in JobRunr.
5. Stop the old release and deploy. RabbitMQ and its `FINAXIS_RABBITMQ_*` settings can then go.

Going back needs the same drain, and RabbitMQ still in place, so keep it until the new release has
settled.

## Health checks

| Situation | `/actuator/health` | `.../readiness` | `.../liveness` |
| --- | --- | --- | --- |
| Worker running | `UP` | `UP` | `UP` |
| Worker switched off here | `UP` | `UP` | `UP` |
| Database unreachable, worker stopped | `DOWN` | `DOWN` | `UP` |
| Database back, worker not yet started | `DOWN` | `DOWN` | `UP` |
| Database answers, worker failed to start 3 times | `DOWN` | `DOWN` | `DOWN` |

Liveness restarts a container, so it fails only when a restart can help. Pointing it at
`/actuator/health` would restart every container in a loop for as long as the database is down.

For Kubernetes, the same probes suit both kinds of container:

```yaml
startupProbe:
  httpGet: { path: /actuator/health/liveness, port: 8081 }
  periodSeconds: 5
  failureThreshold: 60 # migrations run before the port opens
livenessProbe:
  httpGet: { path: /actuator/health/liveness, port: 8081 }
  periodSeconds: 10
readinessProbe:
  httpGet: { path: /actuator/health/readiness, port: 8081 }
  periodSeconds: 5
```

Set `terminationGracePeriodSeconds` to 60: the worker gives running jobs 10 seconds to finish
(`FINAXIS_JOBS_WORKER_STOP_WAIT`; raise both together), and web requests and the
outbox stop as well.

## Alerts

No rule file is committed (ADR 0052); set these up where the metrics arrive.

| Alert when | For | Look at |
| --- | --- | --- |
| No container publishes `jobrunr.background-job-server.last-heartbeat`, or a worker's is `-1` | 2 min | [A stopped worker](#what-to-do) |
| `outbox.cluster.partitions.unassigned` is above 0, or `time() - outbox.metrics.collection.last.success.timestamp` is above 120 | 2 min | [A stopped outbox](#what-to-do) |
| `outbox.instance.records.overdue.age` is above 300 (seconds) | none | [A stopped outbox](#what-to-do) |
| `outbox.records` with `outbox.record.status` `failed` is above 0 | none | [The outbox](#the-outbox) |
| `jobrunr.jobs.by-state` with state `FAILED` rises | none | [Failed jobs](#running-failed-jobs-again) |
| `finaxis.integration.calls` with `outcome` `misconfigured` rises | none | [A failing integration](#what-to-do) |
| The largest `resilience4j.circuitbreaker.state` of states `open` and `half_open` is 1, by circuit and instance | 10 min | [A failing integration](#what-to-do) |

- `jobrunr.jobs.by-state` reads the shared database, so exactly one container should have
  `FINAXIS_JOBS_STATE_METRICS_ENABLED=true`. With none, nothing reports failed jobs.
- Every instance publishes the same `outbox.records` and `outbox.cluster.*`: take the maximum, not
  the sum.
- `overdue.age` counts from when a record became due, so one that is waiting for its next retry does
  not raise it.
- A circuit alternates between open and half-open while the service is down, and each state is its
  own series. Combine the two first, keeping the circuit (`name`) and the instance and dropping
  `state`, then apply the 10 minutes. A rule on each series starts its wait again at every change
  and may never fire. In PromQL, with the metric name and instance label your backend gives them:
  `max without (state) (resilience4j_circuitbreaker_state{state=~"open|half_open"}) == 1`.

Also useful, without an alert: `finaxis.jobs.worker.restarts` (the worker stopped and was started
again, usually after a database interruption), a growing `ENQUEUED` count (work arrives faster than
it runs), the durations of `finaxis.integration.calls` and
`resilience4j.bulkhead.available.concurrent.calls` at 0 (every place for calls to that service is
taken).

JobRunr publishes `jobrunr.background-job-server.*` for each worker, tagged with its `id`.
Containers with the worker switched off publish none. While a worker runs, JobRunr 9.1.1 reports
`last-heartbeat` as the current time, so it does not show a worker that runs but cannot write its
heartbeat.

## What to do

**A stopped worker.**

1. Check the database first. When it answers, the worker follows within one check interval.
2. If the database answers and the `ERROR` line repeats, note the exception class it names. The
   liveness probe restarts the container; without an orchestrator, restart it yourself.
3. If no container publishes a heartbeat at all, check that one runs with
   `FINAXIS_JOBS_WORKER_ENABLED=true`.

**A stopped outbox.** Changes still commit; the work that follows them waits.

1. Check the database, then that at least one instance is up. A restarted instance takes the
   partitions over within a minute.
2. If records are overdue while instances run, look for handler failures in the log and in
   `failure_reason` ([query](#the-outbox)).

**A failing integration.** `keycloakAdmin`, `smtp` or `documentStore`. Jobs wait and retry for about
three days, so nothing is lost meanwhile; requests that need a document are refused until it is back.

1. `misconfigured` means that the service refuses our credentials or is switched off here: correct
   the setting and restart. Waiting jobs then succeed at their next retry.
2. An open circuit means that the service is down or slow. Restore it; the circuit closes by
   itself.
3. If jobs ended as `FAILED` before that, [run them again](#running-failed-jobs-again).
