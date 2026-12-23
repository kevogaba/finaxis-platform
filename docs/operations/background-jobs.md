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
- A web/API container still queues jobs and registers the recurring ones. Every container still
  listens to RabbitMQ and dispatches the outbox: the switch covers JobRunr only.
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

Failed jobs are never deleted automatically. How often a failing job is retried is ADR 0063's
decision, in code, and not a setting.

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
other listeners stop as well.

## What to watch

JobRunr publishes `jobrunr.background-job-server.*` for each worker, tagged with its `id`: the
heartbeats, the pool size, memory and CPU. Containers with the worker switched off publish none.

| Signal | Meaning |
| --- | --- |
| `jobrunr.background-job-server.last-heartbeat` is `-1` | That worker is stopped. Alert after 2 minutes |
| No container publishes `last-heartbeat` | Nothing runs jobs. Alert after 2 minutes |
| `jobrunr.jobs.by-state` with state `ENQUEUED` keeps growing | Work arrives faster than it runs, or nothing runs it. Needs `FINAXIS_JOBS_STATE_METRICS_ENABLED` |
| `finaxis.jobs.worker.restarts` rises | The worker stopped and was started again. Look for a database interruption |
| `ERROR` "The JobRunr worker is stopped: ..." | The database does not answer, or the start failed; the line says which, and repeats at every check |
| `WARN` "The JobRunr worker had stopped and was started again" | Recovered; no action |

While a worker runs, JobRunr 9.1.1 reports `last-heartbeat` as the current time, so it does not
show a worker that runs but cannot write its heartbeat.

## What to do

1. Check the database first. When it answers, the worker follows within one check interval.
2. If the database answers and the `ERROR` line repeats, note the exception class it names. The
   liveness probe restarts the container; without an orchestrator, restart it yourself.
