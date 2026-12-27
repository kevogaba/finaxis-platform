# Tenant data keys runbook

Operator guide for the per-tenant data keys (#505, ADR 0060 D11, W6, Q9). The design is in
`docs/adr/0060-regulatory-packs-and-market-policy.md` and `docs/database/regulatory-erd.md`
("Column definitions for the #505 table"). The code is `common.datakeys`.

## What is encrypted

Every tenant has its own AES-256-GCM data key (DEK), one per version. A DEK is stored only wrapped
by the deployment key-encryption key (KEK), in `tenant_data_key`. A value is encrypted as
`fdk1.<version>.<payload>`, with the tenant, the version and a context bound into the ciphertext.

- Thirteen kinds of data are encrypted: **what a payer typed with a payment**
  (`receipt.payer_reference_enc`, #573, ciphertext source `receipt`; erasure destroys it), **where a member is paid**
  (`member_payout_account.beneficiary_enc`, #572, ciphertext source `member_payout_account`) and **the
  copy of it a payout was approved with** (`payout_instruction.beneficiary_enc`, #572, ciphertext
  source `payout_instruction`; erasure destroys both once nothing is left to pay), **the text of a statement line** (narrative, counterparty and
  member number: `statement_line.details_enc`, #571, ciphertext source `statement_line`), **the society's own account numbers**
  (`settlement_account.account_number_enc`, #568, ciphertext source `settlement_account`, rows of
  every status), **a member change's old and new values**
  (`member_revision.payload_enc`, #545, ciphertext source `member_revision`; erasure replaces them
  with a sealed empty string), **payroll numbers** (`member_employment.payroll_number_enc`,
  #540, ciphertext source `member_employment`, ended rows included), **related parties' contacts,
  dates of birth and identification numbers** (`member_related_party`, #539, ciphertext source
  `member_related_party`), **each tenant's blind index key**
  (`tenant_blind_index_key.index_key_enc`, #537; re-sealed on a rotation, so no blind index
  changes), **member identifier values** (`member_identifier.value_enc`, #537), **the key of each
  stored document**
  (`stored_object.object_key_enc`, #535, ciphertext source `stored_object`, rows of every status; a
  purge replaces it with a sealed empty string), **a member's date of birth**
  (`member_person.date_of_birth_enc`, #532, ciphertext source `member_person`) and **sensitive
  tenant settings** (`organisation_setting` rows whose catalogue key is sensitive). No catalogue key
  is sensitive yet, so that second path is dormant; it is proven by the store's tests.
- Only the data-key module, the two lifecycle stores that keep sensitive settings
  (`JooqOrganisationSettingsStore`, `OrganisationSettingCiphertextSource`) and the two member stores
  (`JooqMemberStore`, `MemberPersonCiphertextSource`) and the document store (`DocumentStoreService`,
  `DocumentPurge`, `StoredObjectCiphertextSource`), `MemberIdentifierCiphertextSource`, the
  related-party stores (`JooqMemberRelatedPartyStore`, `MemberRelatedPartyCiphertextSource`),
  `JooqMemberEmploymentStore` and `MemberEmploymentCiphertextSource`, `JooqMemberRevisionStore`
  and `MemberRevisionCiphertextSource` may use
  the `TenantDataCipher` or its `encryptText`/`decryptText` extensions.
  `TenantDataCipherCallerRuleTests` enforces that list at build time; a new caller is added to it
  with its reason, never by widening the package.
- Any new store that keeps envelopes
  registers a `TenantCiphertextSource`, or a destroy cannot see its ciphertext.
- The key-encryption key is **per deployment**: each country's deployment holds its own KEK and
  never another's (`docs/operations/country-deployments.md`, section 5).

## Configuration

- `FINAXIS_DATA_KEYS_KEK_ID`: the current KEK's id, 1 to 32 lower-case letters or digits.
  No default in production.
- `FINAXIS_DATA_KEYS_KEK`: the current KEK, base64 of exactly 32 bytes. No default in production.
- `FINAXIS_SECURITY_DATAKEYS_KEK_RETIRED_<ID>`: a retired KEK with the lower-case id `<id>`, as
  base64 of 32 bytes. It still unwraps the keys it wrapped.
- `FINAXIS_DATA_KEYS_REKEY_BATCH_SIZE`: ciphertexts re-keyed per transaction. Default 200, maximum
  1000.
- `FINAXIS_DATA_KEYS_REWRAP_BATCH_SIZE`: keys re-wrapped per KEK re-wrap call. Default 500, maximum
  5000.
- `FINAXIS_DATA_KEYS_MAINTENANCE_SCHEDULE`: cron of the maintenance job. Default `0 20 * * * *`
  (hourly, at minute 20).
- `FINAXIS_DATA_KEYS_MAINTENANCE_MAX_ORGS`: tenants one maintenance run considers. Default 500.

The properties are `finaxis.security.data-keys.*` (`kek.current-id`, `kek.current-key`,
`kek.retired.<id>`, `rekey-batch-size`, `rewrap-batch-size`, `maintenance.*`). The retired
variable binds through Spring Boot's relaxed binding of the environment name, which drops the
hyphen in `data-keys`. The repository has no test that sets it, so after a restart check it with
the KEK re-wrap (below): rows under a retired KEK must re-wrap, not answer `data_keys.unavailable`.

The shared `application.yaml` holds a recognisably local KEK for development and tests. Production
refuses to start without the current KEK. Startup also refuses a key that is not 32 bytes, and a
retired id equal to the current id.

Generate a KEK:

```sh
openssl rand -base64 32
```

Check that a value decodes to 32 bytes: `printf '%s' "$KEY" | base64 -d | wc -c` prints `32`.

## Platform routes

Every route is in the platform organisation, and a tenant-context caller is refused
`403 platform_context_required`. The reason is required, not blank, and at most 500 characters.

- `GET /api/v1/platform/tenants/{tenant_id}/data-keys` (`tenant_data_key.view`): a page of
  versions.
- `POST /api/v1/platform/tenants/{tenant_id}/data-keys/rotate` (`tenant_data_key.rotate`):
  answers `{version, previous_version}`.
- `POST /api/v1/platform/tenants/{tenant_id}/data-keys/{version_number}/destroy`
  (`tenant_data_key.rotate`): answers `204`.
- `POST /api/v1/platform/data-keys/kek-rewrap` (`tenant_data_key.rotate`): answers
  `{rewrapped, remaining}`.

`tenant_data_key.rotate` is `CRITICAL` and needs `tenant_data_key.view`. Both are held by
`PLATFORM_SUPER_ADMIN` only. A rotation is single-actor: a person performs it, and no maker-checker
step applies (ADR 0060 decision F). The list shows each version's `status`, `kek_reference`
(for example `config:local1`) and `ciphertext_count`. No response carries key material.

## KEK rotation

Use this when the KEK must change, for example after a suspected exposure.

1. Generate a new KEK and choose a new id.
2. Set `FINAXIS_DATA_KEYS_KEK_ID` and `FINAXIS_DATA_KEYS_KEK` to the new id and key.
3. Set `FINAXIS_SECURITY_DATAKEYS_KEK_RETIRED_<OLDID>` to the old key, with `<OLDID>` the old id in
   lower case.
4. Restart every instance. New keys are wrapped by the new KEK. A retired KEK still unwraps, so a
   rolling deploy is safe.
5. Call `POST /api/v1/platform/data-keys/kek-rewrap` with a reason. It re-wraps at most
   `rewrap-batch-size` live keys under the current KEK and answers `rewrapped` and `remaining`.
   Repeat until `remaining` is `0`.
6. When `remaining` is `0`, remove the retired variable and restart.

A batch is all or nothing. If one row's KEK is missing from configuration, or its bytes do not
unwrap, the whole batch rolls back and the call answers `409 data_keys.unavailable`. Restore that
KEK to configuration and call again; no key is half re-wrapped. Destroyed rows are never touched.

Removing a retired KEK while keys still wrap under it strands them: their tenants' reads fail with
`data_keys.unavailable` until the KEK is restored. Each re-wrap call writes one audit row, even when
it re-wraps nothing.

## DEK rotation

Use this for routine rotation of one tenant's key.

1. Read the tenant's versions with the list route, and note the active version.
2. Call `POST .../data-keys/rotate` with a reason. The active version becomes `DECRYPT_ONLY`, the
   next version becomes `ACTIVE` and new writes use it at once. The response gives `version` and
   `previous_version`. A rotation with no active key answers `409 data_keys.no_active_key`.
3. A re-key job is requested in the rotation's own transaction and queued once it commits. It re-encrypts every sensitive row of the
   tenant to the active version, history and closed rows included, in batches of
   `rekey-batch-size`. Each batch is its own transaction, and the plaintext does not change. In the
   JobRunr dashboard, look for the request type `TenantDataRekeyJobRequest` with the tenant's id.
   The job id is a name-based UUID of `tenant-data-rekey:<tenant id>:<version>`, so the id itself
   cannot be searched by hand. The log line `Tenant data re-key finished: organisationId=...` names
   the tenant and gives the counts.
4. Wait until the list shows `ciphertext_count` of `0` for the `DECRYPT_ONLY` version.
5. Call `POST .../data-keys/{version_number}/destroy` with a reason.

Destroy is refused with `409 data_keys.version_not_retired` unless the version is `DECRYPT_ONLY`,
and with `409 data_keys.ciphertext_remains` while any registered source holds ciphertext under it.
It has no tenant-status gate, so a tenant in any status can be destroyed. The row stays as
`DESTROYED` with no wrapped key, as evidence.

Concurrency:

- Two rotations of one tenant at once: exactly one succeeds. The other answers
  `409 data_keys.no_active_key`.
- A settings write racing a rotation can see a transient missing key. The write answers a
  transient `409 data_keys.unavailable`, and the client should retry the request. The same code
  also covers a configuration fault (a KEK that is not configured or does not unwrap), which an
  operator must fix; a client cannot tell the two apart, so it retries and the operator reads the
  `ERROR` log.
- Rotation and destroy lock the tenant's version rows. The re-key batch takes a share lock on the
  active version and row locks on the setting rows, and sets no `lock_timeout`. A re-key can wait
  behind a long writer of a setting row. A deadlock between a rotation and a settings write is
  resolved by PostgreSQL aborting one side. The re-key job then fails and JobRunr retries it (its
  default of 10 retries). The maintenance safety net covers a lost run.

## Sensitive setting reads

`GET /api/v1/tenant/settings` and `GET /api/v1/tenant/settings/{key}` decrypt a sensitive stored
value only to mask it, and never return it. When the envelope cannot be used they answer
`409 data_keys.unavailable` (the contract is in the
[foundation API](../api/foundation-api.md#tenant-settings)). The list is all or nothing: one
unreadable row fails the whole page. The response never contains the value, the envelope or the
key.

Each failure is logged at `ERROR` with the request URI and the exception class, which says what to
investigate:

| Exception class (in the log line) | Cause | Action |
| --- | --- | --- |
| `TenantDataDecryptionException` | A tampered envelope: it does not authenticate under the key it names | Restore the row from a backup or the source, if it was altered; never edit the envelope |
| `MalformedTenantCiphertextException` | A sensitive row that is not an envelope | Find how the row was written (a direct SQL write, or a value stored before its key was sensitive) and repair it from its source |
| `TenantDataKeyDestroyedException` | The envelope names a destroyed key version | The data cannot be recovered: destruction is irreversible (see below). Record the loss as an accounting or compliance decision |
| `KeyEncryptionKeyUnavailableException`, `DataKeyUnwrapException` | The key-encryption key is not configured or does not unwrap the key | A configuration fault: restore the key configuration (see Configuration) and retry the read |
| `TenantDataKeyMissingException` | The tenant's key, or the version an envelope names, is not found, or the version read is no longer active (a rotation committed between the read and the decrypt) | A racing rotation clears on a new request. If it persists, check the tenant's key rows: a missing key or version is a data fault to investigate, never one to recreate by hand |

A read is not transient: unlike a settings write racing a rotation, retrying a read does not turn
the answer into a success. Do not change the data to make the read pass, and do not retry a
destroyed or tampered row. The `ERROR` line carries no value, tenant or key bytes.

## Maintenance job

The recurring job `tenant-data-key-maintenance` runs on `maintenance.schedule` and is not retried.
Each run does two things. Each step examines one window of at most
`maintenance.max-organisations-per-run` tenants, in organisation-id order. The window moves on by
one per hour (`BoundedRotation`, as the business-date advance does), so every tenant in either list
is examined within `ceil(total / max-organisations-per-run)` runs. A tenant that fails still uses
its slot and is not retried in that run:

- **Backfill.** A tenant in `PROVISIONING`, `ACTIVE`, `SUSPENDED` or `DEPROVISIONING` with no key
  gets version 1 as the `SYSTEM` actor. This covers tenants approved before #505, including the
  bootstrap tenant of `V3`. The `PLATFORM` organisation and `DRAFT` tenants never get a key.
- **Safety net.** A tenant with ciphertext under a version other than its active one is re-keyed
  directly in the run. It is not queued, because JobRunr does not enqueue an id that already exists.

Each tenant is isolated. A failure is logged as a `WARN` with the organisation id and the exception
class name only, and the run goes on. At the end the job fails if any tenant failed, with the first
failure's class name as its message and no cause. The run's counts are returned to the caller but
are not logged, so use the per-tenant `WARN` lines to find failed tenants.

## Approval

Tenant approval creates version 1 inside the approval transaction. If the key cannot be created,
for example because the KEK is missing, the approval is rolled back: the tenant stays pending, and
the call answers `409 data_keys.unavailable`. Fix the configuration and approve again.

## Destroy and loss are irreversible

- A destroyed version is gone. Ciphertext under it can never be read again.
- A KEK that is lost, with no retired copy, makes every key it wrapped and all ciphertext under
  those keys unreadable. Keep each KEK in the secret store until no key still wraps under it.

## Deleting an approved tenant

No route deletes a tenant's keys. A future cleanup must delete its `tenant_data_key` rows through
the owner connection first. The application role has no `DELETE` on the table, so an application
delete fails with `permission denied`.

## Audit and counters

- `tenant_data_key.rotate`, `tenant_data_key.destroy` and `tenant_data_key.kek_rewrap` are audited
  as `HIGH` with the person's id. Each row holds the ids, the version numbers and the counts, and
  the operator's `reason`. The reason is stored, unlike accounting rows, so do not write a secret or
  personal data in it. `audit_event` is read by every `audit.view` holder.
- `tenant_data_key.rekey` is written once per completed re-key run, with the `SYSTEM` actor, and
  holds counts only. Key creation writes no audit row: `created_by` and `created_at` are its
  evidence.
- Counters, with no tenant or version tag: `finaxis.data_keys.operations` (tag `operation`:
  `create`, `rotate`, `destroy`, `rewrap`, `rekey`) and `finaxis.data_keys.reencrypted` (tag
  `source`, the source's name).
- Nothing logs key material. No log line, audit row, exception message or response carries a
  plaintext, a DEK, a KEK, wrapped bytes or an envelope.
