# The regulatory content check

The content check (#510, ADR 0060 Q1) detects an approved regulatory pack version whose stored
content no longer matches its approval. It runs on the first load of each version in a process and
once a day for every approved and superseded version. It writes nothing: no row, and no
`audit_event` row (a detection is telemetry; see `docs/architecture/audit-logging.md`).

The design is in `docs/database/regulatory-erd.md`: "On load", "On a schedule, daily", "The
residual" and "As built (#510)". This page is the operator's view.

## What the daily job does

- The job is `PackVersionContentCheckJob` in `regulatory`. Its JobRunr recurring id is
  `regulatory-content-check`. It runs once a day at 02:45 UTC by default, with `retries = 0`: the
  next run is the retry. The zone is pinned to UTC on the annotation, so the schedule does not
  follow the JVM's zone. JobRunr's master runs one run at a time across the replicas.
- For each version in state `APPROVED` or `SUPERSEDED` it recomputes the digest of the stored
  parameters at the version's `parameter_revision`. It compares that digest, and the revision, with
  the version's `content_digest` and `parameter_revision`, and with the version's single `APPROVE`
  transition-log row (its `contentDigest` and `parameterRevision`).
- It does not re-judge the content against the parameter catalogue. An approved version passed the
  catalogue when it was approved.
- A mismatch is a finding. It is counted in the meters and logged as one `ERROR` line. It does not
  fail the job, and it does not stop the run.
- The job fails only when a version's check itself throws (a database error, for example). Then the
  run goes on with the next version, each failure is logged as one `WARN` line with the version id
  and the exception's class name, and the job fails once with the first class name. The message
  never carries a value.
- The four version-1s that `V64` seeded (#511) are checked like any approved version. A mismatch on
  one of them is escalated to the owner, because it means a seeded version's rows or its approval
  record changed after sign-off.

The same check runs on the first load of a version in each process, before the version's snapshot is
served. A mismatch there refuses the load with `regulatory.pack_version_content_mismatch`, and a
mismatched snapshot is never cached, so every later call on that version checks again.

## Configuration

- `finaxis.regulatory.content-check.enabled`, environment variable
  `FINAXIS_REGULATORY_CONTENT_CHECK_ENABLED`, default `true`. When `false`, a run reads nothing and
  publishes nothing. The switch is read at start, so turning it off comes with a restart. After that
  restart no replica registers the gauges, and the absence alert below fires once 26 hours have
  passed. Turn it off only on purpose.
- `finaxis.regulatory.content-check.schedule`, environment variable
  `FINAXIS_REGULATORY_CONTENT_CHECK_SCHEDULE`, default `0 45 2 * * *`: a six-field cron in UTC. It
  runs before `accounting-proof-sweep`, which runs at 03:15.

## Meters

The names are the Micrometer names the process registers, with the Prometheus name that an
OTLP-to-Prometheus translation is expected to produce. As `accounting-observability.md` says (R1,
R2), the translation belongs to the backend, so re-check it before writing a rule. A counter gains
`_total`. A gauge whose name already carries its unit, such as `_seconds`, gains no suffix. Every
tag value is a closed, lower-cased enum name. No organisation, pack, version id or code is a tag.

- `finaxis.regulatory.policy.resolutions`, a counter in `{resolution}`, Prometheus
  `finaxis_regulatory_policy_resolutions_total`. Tags `entry` (`tenant`, `pack`) and `outcome`
  (`resolved`, `binding_missing`, `pack_not_found`, `pack_version_missing`, `content_mismatch`).
  Each call counts once for its outcome. A failure outside those five (a database error) is not
  counted.
- `finaxis.regulatory.content_check.checks`, a counter in `{check}`, Prometheus
  `finaxis_regulatory_content_check_checks_total`. Tags `source` (`load`, `sweep`), `outcome`
  (`verified`, `mismatch`, `error`) and `reason` (`none`, `digest`, `approval_record_missing`,
  `approval_record_ambiguous`, `approval_digest`, `approval_revision`). A verified check counts
  after its content is decoded. `error` is counted by the sweep (a check that threw) and by the load
  (a verified revision that does not decode; see "Check errors" below).
- `finaxis.regulatory.content_check.mismatched_versions`, a gauge in `{version}`, Prometheus
  `finaxis_regulatory_content_check_mismatched_versions`: the mismatch count of the last sweep on
  this instance.
- `finaxis.regulatory.content_check.last_run_epoch_seconds`, a gauge in `s`, Prometheus
  `finaxis_regulatory_content_check_last_run_epoch_seconds`: when the last sweep on this instance
  finished. It advances whatever the run's results, so a run in which every check failed still
  moves it.

The two gauges are registered by the first sweep an instance runs after it starts. Until then an
instance has no series for them. Restarts clear them too.

## Suggested alerts

Match the Prometheus names above. Each replica holds its own gauges, so take `max()` across
replicas.

- **Mismatch.** `max(finaxis_regulatory_content_check_mismatched_versions) > 0`. Any mismatch means
  approved content differs from its approval. Treat it as an incident (see the steps below).
- **Stale run, by age.** It fires when the latest value of the gauge is more than 26 hours old, and
  only while a replica still reports the series:

  ```
  time() - max(finaxis_regulatory_content_check_last_run_epoch_seconds) > 26 * 3600
  ```

  The gauge advances even when every check of a run failed, so a run that verified nothing still
  looks fresh. Then the check-errors alert below is the only signal.
- **Stale run, by absence.** It fires when no replica has reported the gauge for 26 hours:

  ```
  absent_over_time(finaxis_regulatory_content_check_last_run_epoch_seconds[26h])
  ```

  Absence is the signal here, not noise. A disabled check always comes with a restart, so its gauges
  are never registered, and a job that never runs after a deploy leaves them unregistered too. This
  is the precedent of `accounting-observability.md` R7, R8 and W7. It does not fire after a normal
  deploy: the series is absent only until the next 02:45 run.
- **Check errors.** An error is a check that did not run. It is either a sweep's check that threw
  (read its `WARN` line for the version id and the class name), or a verified revision that failed
  to decode on load (`source="load"`). The policy writes no log line for a load error; its message
  names the parameter key and no value. Fire on any error in a day:

  ```
  sum(increase(finaxis_regulatory_content_check_checks_total{outcome="error"}[24h])) > 0
  ```

  A counter starts on its first event, so the first error of a series after a start can be missed
  (accounting R13).
- **Binding refusals (since #512).** A rising
  `finaxis_regulatory_policy_resolutions_total{outcome="binding_missing"}` means a tenant has no
  binding in force on the date (ADR 0060 Q2 and the binding of `V65`, #512). It counts real refusals
  now that the placeholder is gone. Expect it for every tenant that has not been bound yet: each
  `ACTIVE` or `SUSPENDED` tenant other than the bootstrap tenant stays unbound until an operator
  binds it (`docs/operations/tenant-provisioning.md`, "Regulatory pack"). The bootstrap tenant is
  bound by `V67` (ADR 0060 Q17). Read a rise in this series as "an operator has not bound a
  tenant", not as a fault in the binding, until those tenants are bound, and alert on it only once
  they are.

## What each reason means

- `digest`: the stored content does not hash to the version's `content_digest`, or the stored
  content cannot be read or digested at all (a value over the size cap, or nested too deep).
  Approved content passed the catalogue, so such content can only have been planted.
- `approval_record_missing`: the version has no `APPROVE` transition-log row. A version inserted
  whole or promoted in place without a genuine approval verifies only once exactly one consistent
  `APPROVE` row is added. Without that row it is this reason.
- `approval_record_ambiguous`: the version has more than one `APPROVE` row. The lifecycle allows
  one, so a second row can only have been written by hand.
- `approval_digest`: the `APPROVE` row's recorded digest differs from the version's, or is absent.
  Typical of a version re-pointed to rewritten content.
- `approval_revision`: the `APPROVE` row's recorded parameter revision differs from the version's,
  or is absent. Typical of a version re-pointed to another revision.

The check cannot give a reason for a lifecycle edit, because it does not look for one. See "What the
check does not show".

## Operator steps

1. Take the version id, the `reason` and the `source` from the `ERROR` line (`regulatory pack
   version content mismatch versionId=... reason=... source=...`). The line carries nothing else.
2. Read the version, its parameters at the stored revision and its transition log, by version id.
   The statements are read-only and schema-qualified; run them as a read-only role.

   ```sql
   SELECT id, pack_id, version_number, status, effective_from, effective_to,
          parameter_revision, content_digest, approved_by, approved_at
   FROM public.regulatory_pack_version
   WHERE id = '<version id>';

   SELECT parameter_revision, parameter_key, value_type, value, source_citation
   FROM public.regulatory_parameter
   WHERE pack_version_id = '<version id>'
   ORDER BY parameter_revision, parameter_key;

   SELECT transition_name, status_from, status_to, created_at, created_by, metadata_jsonb
   FROM public.regulatory_pack_version_transition_log
   WHERE entity_id = '<version id>'
   ORDER BY created_at;
   ```

3. Compare the version's `content_digest` and `parameter_revision` with the `APPROVE` row's
   `metadata_jsonb` (`contentDigest`, `parameterRevision`). The digest itself is not computed in
   SQL. To recompute it outside the application, follow the canonical form in
   `docs/database/regulatory-erd.md` ("The digest's canonical form").
4. Decide what happened.
   - If the change was an error, restore the approved pointer and digest **as the owner** (the
     migration role, not the application role), from the `APPROVE` row: set `parameter_revision`
     and `content_digest` to that row's `parameterRevision` and `contentDigest`, and change nothing
     else. Record the change in the incident record, with the version id and the old and new values.
   - If the change was not an error, or its cause is not known, do not write. Escalate.
5. Restart every replica. Each replica holds its own cache of verified snapshots. The sweep evicts a
   mismatched version only on the instance that ran it, so a replica that cached the version before
   the change keeps serving the cached snapshot until it restarts.
6. Confirm. The first load after the restart verifies the version, and the next daily run reports
   `mismatched_versions` back at zero. You may wait for that run.
7. If the approved content cannot be restored, do not delete or edit the version further. The
   application role has no `DELETE` on the version tables, and an approved version stays as
   evidence. Replace it with a new version through the lifecycle: propose, submit and approve a
   successor, which supersedes the predecessor, through `POST
   /api/v1/platform/regulatory-packs/{pack_id}/versions` and the version's `submit` and `approve`
   routes (a second platform identity approves), as a deliberate operator act. The approval and the
   supersession of the predecessor happen in one database call (`V68`), so the predecessor is never
   closed without its successor. Until the successor starts, consumers on the dates the mismatched
   version governs fail closed with `regulatory.pack_version_content_mismatch` (409). A successor
   must start after the later of the UTC date and the greatest business date of a tenant bound to
   the pack (ADR 0060 Q2, checked by `V68` as well as by the service), so that refusal lasts until
   then. A back-dated read inside the window keeps refusing for good: the version stays the one in
   force for that date, and a mismatch is never cached. Warn the consumers before the replacement.

## What the check does not show

- A verified result is not proof that an approval was genuine. The pointer is covered: a re-point to
  another revision fails the approval's digest or revision. But a version whose content, revision
  and a consistent `APPROVE` row were all written by a person holding the application role verifies.
  That is the residual, part 1, in `docs/database/regulatory-erd.md` ("The residual").
- A verified result does not show a lifecycle edit made by a direct statement. Since `V68` the
  application role cannot make one: it has no `UPDATE` on the lifecycle columns, so it cannot cancel
  an approved version or reopen a `SUPERSEDED` predecessor. A lifecycle write now goes through
  `regulatory_lifecycle.prepare_pack_version` or `approve_pack_version`, which refuse those edges.
  The digest check still does not look for a lifecycle edit, and no alert covers one. Through the
  functions, the role can still propose, submit and approve a future-dated successor with invented
  actor ids. That writes a genuine-looking `APPROVE` row, so the check verifies it. The residual is
  in `docs/database/regulatory-erd.md` ("The residual, after readiness follow-up 11"). To look for
  the shape by hand, run this read-only query. A version with an `APPROVE` row should be `APPROVED`
  or `SUPERSEDED`, so any other status is what to examine:

  ```sql
  SELECT v.id, v.version_number, v.status, v.status_reason, v.effective_to
  FROM public.regulatory_pack_version v
  WHERE v.status NOT IN ('APPROVED', 'SUPERSEDED')
    AND EXISTS (
      SELECT 1
      FROM public.regulatory_pack_version_transition_log l
      WHERE l.entity_id = v.id AND l.transition_name = 'APPROVE'
    );
  ```

- No consumer depends on the policy in production yet. A mismatch refuses the next load of that
  version, and the daily run reports it. Nothing blocks a posting on it by itself.
- Eviction happens per instance, and a restart is the only way a replica drops a snapshot it cached
  before a change.
