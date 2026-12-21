# Organisation provisioning and deprovisioning

Finaxis uses **organisation** as the tenant and data-isolation boundary. `tenant_code`
is retained as the stable external identifier, and the legacy `tenant.*` permission
codes remain stable permission codes for organisation administration. The application
does not physically delete organisation data.

This document describes the implemented lifecycle code in
`OrganisationProvisioningService`, `FoundationLifecycleDefinitions`, and the Flyway
schema/seeds. It should be read with
[FSM transitions](../architecture/fsm-transitions.md),
[audit logging](../architecture/audit-logging.md),
[ADR 0002](../adr/0002-fsm-transition-infrastructure.md), and
[ADR 0005](../adr/0005-organisation-lifecycle-no-hard-delete.md).

## Lifecycle

```mermaid
stateDiagram-v2
    [*] --> DRAFT: createDraft
    DRAFT --> PENDING_APPROVAL: SUBMIT
    PENDING_APPROVAL --> PROVISIONING: START_PROVISIONING
    PROVISIONING --> ACTIVE: ACTIVATE
    PENDING_APPROVAL --> REJECTED: REJECT
    PENDING_APPROVAL --> DRAFT: RETURN_FOR_CHANGES
    ACTIVE --> SUSPENDED: SUSPEND
    SUSPENDED --> ACTIVE: REACTIVATE
    ACTIVE --> DEPROVISIONING: START_DEPROVISIONING
    SUSPENDED --> DEPROVISIONING: START_SUSPENDED_DEPROVISIONING
    DEPROVISIONING --> DEPROVISIONED: COMPLETE_DEPROVISIONING
    DEPROVISIONED --> ARCHIVED: ARCHIVE
```

Implemented transitions and effects:

- New to `DRAFT`: `createDraft` requires non-blank `tenantCode`, display name, ISO country and
  currency codes, and a valid timezone. It saves initial settings, except `base_currency`, which
  is checked against `base_currency_code` and not stored, and a business date.
- `DRAFT` to `PENDING_APPROVAL`: `SUBMIT` requires mandatory metadata and emits
  `finaxis.lifecycle.organisation.approval-requested`.
- `PENDING_APPROVAL` to `PROVISIONING`: `START_PROVISIONING` starts approval setup in the same
  local transaction. It publishes only an internal transition event.
- `PROVISIONING` to `ACTIVE`: `ACTIVATE` requires complete local setup and emits
  `finaxis.lifecycle.organisation.activated`.
- `PENDING_APPROVAL` to `REJECTED`: `REJECT` preserves the draft and emits
  `finaxis.lifecycle.organisation.rejected`. `REJECTED` is terminal and the tenant code stays
  reserved (#172, [ADR 0037](../adr/0037-member-reinvite-and-dispatch-generation.md)): to onboard
  the organisation again, create a new draft under a new code.
- `PENDING_APPROVAL` to `DRAFT`: `RETURN_FOR_CHANGES` is the checker's recoverable decision
  (`POST /api/v1/platform/tenants/{tenant_id}/return`, `tenant.reject`, reason required, caller
  neither the requester nor the submitter; since #221 the maker is also refused on approve and
  reject, and whoever amended the draft may not approve or reject it). It publishes only an
  internal transition event. The initial-administrator record goes back to a draft as `REJECT`
  leaves it, the maker amends the draft (`PATCH`) and resubmits it (`SUBMIT`), and the reason is
  readable as `status_reason` on the platform tenant detail and on `GET /tenant`. `REJECT` stays
  terminal. See
  [lifecycle FSMs](../architecture/lifecycle-fsm.md#return-a-pending-tenant-to-draft-adr-0029-181).
- `ACTIVE` to `SUSPENDED`: `SUSPEND` blocks operations and emits
  `finaxis.lifecycle.organisation.suspended`.
- `SUSPENDED` to `ACTIVE`: `REACTIVATE` requires complete local setup and emits
  `finaxis.lifecycle.organisation.reactivated`.
- `ACTIVE` or `SUSPENDED` to `DEPROVISIONING`: deprovision start accepts only those two source
  states and publishes only an internal transition event.
- `DEPROVISIONING` to `DEPROVISIONED`: `COMPLETE_DEPROVISIONING` completes cleanup and emits
  `finaxis.lifecycle.organisation.deprovisioned`.
- `DEPROVISIONED` to `ARCHIVED`: `ARCHIVE` is declared in the FSM graph and has no configured
  external event.

Draft creation is not an FSM transition, so it writes audit but no transition-log row. Every FSM
transition goes through `FoundationLifecycleService`; the transition executor persists the status
and transition log, publishes configured internal or externalized events, and the lifecycle service
records an immutable audit event with old state, new state, reason, and request id.

## Approval setup

Approval is organisation-first. `approveProvisioning` moves the organisation into
`PROVISIONING`, creates the mandatory durable setup, verifies it, and then activates the
organisation. A failure rolls back the local transaction; the organisation is not activated.

`approveProvisioning` locks the organisation row before it reads the initial-administrator record
and checks maker-checker, and holds the lock to the end of the transaction. A concurrent return,
amend and resubmit therefore either completes first, and the approval is judged against the new
submitter and administrator, or waits for the approval. `returnForChanges`, `rejectProvisioning`,
`submitForApproval` and `amendDraft` lock the same way. An operator may see a decision wait on
another for the length of that transaction.

The implemented setup is:

- default setting `settings.operational=true`;
- one business date using the organisation timezone;
- a `HEAD_OFFICE` branch that is submitted and activated if it is not already active;
- default reference sequences `MEMBER`, `TRANSACTION`, and `JOURNAL` (`MEMBER` numbers each
  membership at its first activation: see [ADR 0040](../adr/0040-member-number.md));
- organisation-local system roles from the global permission catalogue:
  `TENANT_ADMIN`, `TENANT_AUDITOR`, `IAM_ADMIN`, `BRANCH_MANAGER`, `BRANCH_OPERATOR`,
  `ACCOUNTING_OPERATOR` and `ACCOUNTING_APPROVER`. `TENANT_ADMIN` holds every `ACTIVE` permission
  of tenant scope, read from the catalogue's `grant_scope` when the role is seeded (see
  [the authorization model](../security/authorization-model.md)); the other bundles are explicit
  lists.

The global permission catalogue is seeded by Flyway with `permission_code`, `module_code`,
`risk_level`, and status. It includes the retained `tenant.*` codes:
`tenant.create`, `tenant.submit_for_approval`, `tenant.approve`, `tenant.activate`,
`tenant.suspend`, and `tenant.deprovision`.

## Regulatory pack

A tenant's draft names the regulatory pack the tenant is bound to, as `regulatory_pack_code` on
create and amend (#512, ADR 0060 W2). The binding is pending while the draft is in preparation, and
the tenant's own checker approves it with the tenant: the approval activates it from the tenant's
opening business date, and a rejection rejects it. Nothing changes the binding at return for
changes, suspension, reactivation or deprovisioning.

- **Who may name or change the pack.** Any holder of `tenant.update_draft` may name a pack on a
  draft that has no pending binding, and that amender becomes the binding's requester. Once a
  binding is pending, only its requester may change the pack; another amender's change is refused
  `regulatory.binding_pack_change_not_requester` (403). The requester's change withdraws the old
  binding and opens a new pending one (ADR 0060 open item A, option a, pending the owner's
  confirmation).
- **Market check.** The draft's `country_code` must be in `finaxis.deployment.markets` on create and
  amend, whether or not a pack is named (`regulatory.market_not_deployed`, 422). The pack must
  exist, be `ACTIVE`, and belong to the country's market.
- **Submit and approval refusals.** Submission and tenant approval both refuse a tenant with no
  pending binding (`regulatory.binding_required`, 409). Both re-check the pack and the market, so a
  deployment or a pack that changed since the draft was amended is refused, not approved. The
  approver may not be the binding's requester (`regulatory.binding_checker_is_requester`, 403).
- **Tenants submitted before #512.** Such a tenant is `PENDING_APPROVAL` with no binding, so its
  approval is refused `regulatory.binding_required` and nothing is approved. Recover it in this
  order: the checker returns it for changes (`POST .../return`); a maker amends it with
  `regulatory_pack_code` (the amender becomes the requester); the maker resubmits; a checker other
  than the maker, the submitter and the amenders approves it.
- **Active and suspended tenants.** No migration binds these, except the bootstrap tenant (below;
  ADR 0060 Q6, Q17). An operator binds each other one by an initial binding request, approved by a
  second person
  (`regulatory_binding.request` and `regulatory_binding.approve`, `PLATFORM_SUPER_ADMIN`):
  1. `POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings` with
     `{"regulatory_pack_code": "<pack code>"}` and no `effective_from`. The binding starts on the
     tenant's business date at approval.
  2. `POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings/{binding_id}/approve` by a
     platform person other than the requester (`403` `regulatory.binding_checker_is_requester`
     otherwise). Or `POST .../reject` with a reason, which leaves the tenant's binding as it was.

  The binding list and detail are `GET` on the same paths, under `regulatory_pack.view`.

  **The bootstrap tenant is bound by migration (ADR 0060 Q17).** `V67` binds `FINAXIS-LOCAL` to
  `KE-SASRA-NWDT` from its business date (2026-07-04 in a database created from `V3`), as an
  initial binding by the two migration sentinels, with the change rows of an initial binding and no
  audit row. Its regulatory profile therefore answers `200`, not `409`
  `regulatory.binding_missing`. A database where the tenant is already bound is left alone. A
  `PENDING_APPROVAL` initial request on the tenant (an earlier smoke run's) is rejected, with a
  reason, as the migration replaces it. A later change to the bootstrap tenant's pack is a dated
  change request, as for any bound tenant.
- **A change request gone stale.** When the tenant's business date reaches a pending change's start,
  the change can no longer be approved (`regulatory.binding_effective_from_not_future`). Reject it
  with `POST .../regulatory-bindings/{binding_id}/reject` (`regulatory_binding.approve`, with a
  reason), then request the change again with a later `effective_from` (dated `dd-MM-yyyy`).
- **Start-up.** A tenant that is `ACTIVE` or `SUSPENDED` and has no binding in force on its
  business date is reported by the start-up binding check at every start (`WARN` by default;
  `finaxis.deployment.binding-check`). A live tenant outside the deployment's markets refuses the
  **start** under the market check's default `FAIL` (`finaxis.deployment.market-check`); the tenant
  itself is not refused. Both are described in
  `docs/operations/country-deployments.md`, "Start-up checks".

## Failed initial-administrator bootstrap

When the bootstrap fails, the record moves to `FAILED` and `bootstrap_failure_code` (on
`GET /api/v1/tenant` and the platform tenant routes) holds one code from a closed set, chosen from
the exception's type: `IDENTITY_PROVIDER_FAILED`, `CONFLICT`, `NOT_FOUND`, `INVALID_STATE`,
`DATABASE_ERROR` or `UNEXPECTED`. It never holds the exception message, because tenant members can
read it and the message can carry SQL, identity-provider output or an email address.
Only the administrator's own failure sets it, and a `COMPLETED` record is never moved to `FAILED`;
older records that an unrelated invitee's failure wrongly marked `FAILED` are found with the
[false-FAILED report](bootstrap-false-failed-report.md).

Where to look for the cause, in order:

1. **The application log.** The failure is logged at `ERROR` as "Initial administrator bootstrap
   failed for organisation `<id>` with code `<CODE>`" followed by `exceptionClass=`,
   `rootCauseClass=` and the stack frames (`at Class.method(File:line)`, each cause under
   `Caused by:`, bounded, with a marker when the cause chain is cut). **This recorder's line holds
   no exception message**, neither the exception's nor a cause's, because a message can carry an
   email address, SQL parameters or identity-provider output; the throwable is not passed to the
   logger. The line is written after the status write and only when it changed a row: when the
   record is already `COMPLETED` (a `FAILED` write never overwrites it) or missing, a `WARN`
   "... failure with code `<CODE>` for organisation `<id>` was not recorded" with those two
   values only is written instead. Search the log for the organisation id, then read the classes
   and frames. What else writes about the same failure:
   - **JobRunr.** The bootstrap, Keycloak-provisioning and application-invite job handlers rethrow a
     `SanitisedJobFailureException` to JobRunr (message = the closed code, or the simple class
     name for the invite; no cause, except a message-free `InterruptedException` when the original
     chain held one, because JobRunr recognises a stopped server or a deleted job by an
     `InterruptedException` in the cause chain, so that detection is unchanged) for the failures
     they catch: every `Exception` in the bootstrap and Keycloak handlers, the four listed types in
     the invite handler. JobRunr's own `processing failed` log lines and the failed state in
     `jobrunr_jobs` (exception message, cause message, stack text) then carry no message of the
     original and only the handler's frames. The bootstrap and invite handlers always, and the
     Keycloak handler for a failure it does not record (another invitee's, which never touches
     the bootstrap record), log a `WARN` "<job> failed:
     exceptionClass=... rootCauseClass=..." with the message-free frames (after the recorder's
     `ERROR` line when it wrote one), so the location is never lost. Retry counts and backoff are
     unchanged. The synchronous `bootstrap/retry` route calls the service directly and still raises
     the original exception to the API error handler, which maps it to the HTTP status.
   - **The API error handler.** `ApiExceptionHandler` logs an unexpected failure at `ERROR` (and
     a handled one at `DEBUG`) as the request path, `exceptionClass=` and the message-free
     frames, never the throwable.
   - **The dispatch table.** For a Keycloak (and an application-invite) job
     `identity_dispatch_log.last_error` holds the closed code and the exception class name
     (for example `INVALID_STATE:IllegalStateException`), never the message, and no API returns
     it. Rows written before that change keep the raw message and are not rewritten, so an
     operator reading the database may still see one: treat that table as sensitive.
   - **The welcome-email handler.** `SendWelcomeEmailJobRequestHandler` follows the same rule with
     its own exceptions: a permanent failure throws `JobRunrException` (do-not-retry) with the
     simple class name as its message and no cause; a retryable failure throws a message-free
     exception named by the failure's class, with no cause, so JobRunr retries it as before. Both
     log a message-free `WARN` with the exception and root-cause classes and the frames before they
     throw, and both write the `user.welcome_email` failure audit row after that log line (so a
     failing audit write cannot swallow it). Any other exception (the recipient lookup, the audit
     write, an unclassified gateway error) is logged the same way and rethrown as the message-free
     retryable exception, so JobRunr retries it and stores only the class name.
   - **Not covered.** `jobrunr_jobs` keeps the job request's input (for the Keycloak job the
     administrator's email and username). An exception type the invite handler does not catch
     reaches JobRunr as raised. The Keycloak handler's uncaught types and its already-succeeded
     branch are logged and sanitised but not recorded as a failed dispatch. On the API side,
     Sentry's MVC exception resolver (default `sentry.exception-resolver-order` 1) runs after
     Spring's own (the composite, 0), so the global handler resolves a failure first and Sentry's
     MVC integration never sees it; the Sentry logback appender (production only) receives any
     `ERROR` line, which for these failures is now message-free.
2. **The audit trail.** A retry that fails again writes a `FAILURE` audit event for
   `tenant.bootstrap_retry` whose `reason` is the exception class name and whose metadata carries
   `bootstrapFailureCode`. A failed Keycloak provisioning job also records a `FAILURE` audit event
   (`user.keycloak_provisioning`, reason is the exception class, no code) and records in the
   dispatch-tracking table (`identity_dispatch_log.last_error`) the closed code and the exception
   class name (`<CODE>:<ExceptionClass>`), never the message; rows written before that change keep
   the raw message. No API returns that table.
3. **Retry.** `POST /api/v1/platform/tenants/{tenant_id}/bootstrap/retry`
   (`tenant.bootstrap_retry`) clears the code and runs the bootstrap again; a failure records a
   fresh code. A failed administrator provisioning job runs again under its existing job id (see
   [Failed Keycloak provisioning](#failed-keycloak-provisioning)), so a retry never queues a second
   job for the same administrator.

`UNEXPECTED` is also what `V24` wrote over every free-text value stored before it. That rewrite is
one-way, so the cause of a failure from before `V24` is only in the logs of the time.

## Failed Keycloak provisioning

Approving a pending membership whose user has no Keycloak identity queues one Keycloak provisioning
job. Its dispatch key is `<organisation>:<user>:KEYCLOAK_PROVISIONING` and its JobRunr id is that
key's name-based UUID, so every enqueue and requeue of the job uses the same id. The user is
`PROVISIONING_IDP` and the membership stays `PENDING_APPROVAL` until the job succeeds. When the job
fails (for example, Keycloak is unreachable), the job's dispatch row in `identity_dispatch_log`
becomes `FAILED`, and the user stays `PROVISIONING_IDP`. The job's failure detail is the closed
code and the exception class name, never the message (see the section above).

**Recovery.** Approve the membership again on the same route as the first approval (tenant
`POST /api/v1/tenant/memberships/{membership_id}/activate`, or the platform route). The repeat
answers `202 Accepted` and does one of the following, according to the job's JobRunr state:

| The job is | What the repeat does |
|---|---|
| `FAILED` (its retries are used up) | Enqueues the same job again under its existing id and sets the dispatch row back to `PENDING`. The job runs again. |
| Scheduled for a JobRunr retry, enqueued or processing | Leaves it alone. Nothing is published, no second job is made, and the repeat still answers `202`. |
| Deleted in JobRunr (kept for 72 hours by default, then permanently deleted) | Leaves it alone, as for a scheduled job: nothing is published, no second job is made, and the repeat answers `202`. A job deleted on purpose is not run again by a repeat; once it is permanently deleted, the next repeat falls under `Gone`. |
| Gone | Records the dispatch again (a no-op on the existing row), sets it to `PENDING` and publishes the provisioning request under the same key. |

**One attempt per repeat.** A requeued job gets exactly one attempt. JobRunr counts every failed
attempt in the job's history against its retry limit, so when the retries are already used up, a
failure of the requeued run goes straight to `FAILED`, with no backoff retry. Each repeat approval
therefore buys one run.

**A scheduled retry can be far away.** After a failure, JobRunr schedules the next attempt
`3^n` seconds later (3 s, 9 s, 27 s and so on, about 16 hours at the tenth retry). Until that
attempt runs, the job is `SCHEDULED`, and re-approving does nothing: the repeat answers `202` and
publishes nothing. Wait for the scheduled attempt, or re-approve once the job is `FAILED`.

**Use a fresh `Idempotency-Key`.** A repeat sent with the same `Idempotency-Key` as an earlier
approval replays that stored `202` and requeues nothing. Send a new key, or omit the header so one
is generated, for the repeat to run.

**Requeue commits at once.** The requeue is an external write on JobRunr's own connection, so it
commits immediately. If the approval's transaction later rolls back (for example, on the audit
write), the job still runs without a committed `user.approve` row for that repeat. The handler
tolerates this: it skips a job only when the dispatch has `SUCCEEDED`, and a `FAILED` row is harmless.

A repeat whose dispatch has `SUCCEEDED`, or has no dispatch at all, still answers `409 conflict`:
no job can resume it. The approval's maker-checker, window and prerequisite checks run exactly as
on the first approval, and the repeat writes its own `user.approve` audit row. It requests no second
application invitation.

No attempt creates a new job id. Two jobs for one dispatch could create the same Keycloak user, so
a retry always runs the one job the first approval enqueued. The one exception is a revoked member
invited again (ADR 0037): the key then ends `:G<n>` (the membership's generation), the approval
queues a job under that new key, and a job of an earlier generation that runs or retries
afterwards ends without provisioning or activating anything, leaving its dispatch `FAILED` with
`CANCELLED:MembershipReinvited` if it was still `PENDING`.

**Checking a stuck user.** `identity_dispatch_log` for the user's `KEYCLOAK_PROVISIONING` key shows
`FAILED` with the closed code in `last_error`. JobRunr's `jobrunr_jobs` row for the job id (the
name-based UUID of the dispatch key) shows the state the table above describes. A user still
`PROVISIONING_IDP` with a `FAILED` job and the membership still `PENDING_APPROVAL` is what the
repeat approval recovers.

## Metadata-only deprovisioning

Deprovisioning intentionally blocks access without hard-deleting records. It starts from
`ACTIVE` or `SUSPENDED`, transitions the organisation to `DEPROVISIONING`, then:

- transitions every non-terminal branch to `SUSPENDED`;
- revokes every non-revoked membership through the membership FSM;
- revokes active branch and role assignments one record at a time;
- records explicit audit for assignment revocations;
- completes the organisation transition to `DEPROVISIONED`.

The implementation retains organisation, branch, user, membership, role, permission, assignment,
transition-log, audit, identity-link, dispatch-log, settings, business-date, and reference-sequence
rows. Runtime access is blocked because the organisation is no longer `ACTIVE`, memberships are
revoked, and active local assignments are removed.

Follow-up work must define regulated retention periods, customer export, legal hold,
anonymisation, encryption-key destruction, and any separately approved physical deletion policy.

## Query API

`PlatformTenantController` exposes tenant administration over REST under
`/api/v1/platform/tenants` — see the
[foundation API contract](../api/foundation-api.md) for the route table and permissions.
It delegates to `OrganisationProvisioningService`, which exposes:

- `getByCode(tenantCode)` for lookup by the stable external code;
- `statusByCode(tenantCode)` for lifecycle status only;
- `list(filter)` for bounded administration listing.

`OrganisationListFilter` supports `status`, `countryCode`, `createdFrom`, `createdTo`, `page`,
and `size`. Pages are zero-based and `size` must be between 1 and 100. The persistence adapter
sorts by creation time descending and returns `items` plus `totalItems`.

Do not add an unbounded organisation query. New inbound APIs must follow
[API governance](../architecture/api-governance.md) and
[API versioning](../architecture/api-versioning.md).
