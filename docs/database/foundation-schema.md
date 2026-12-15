# Foundation Schema

The schema's frozen base is three Flyway migrations. `V1__foundation_schema.sql` is the single
source of DDL truth — every table, constraint, index, and comment lives there. See
[ADR 0010](../adr/0010-greenfield-migration-reset-and-schema-rewrite.md) for why the original
fourteen migrations were collapsed and why that reset was safe.

| Migration | Contents |
| --- | --- |
| `V1__foundation_schema.sql` | All 23 application tables, constraints, indexes, comments |
| `V2__platform_reference_data.sql` | 54-code permission catalogue, `PLATFORM` organisation, `PLATFORM_SUPER_ADMIN` and `PLATFORM_SUPPORT` roles and grants |
| `V3__bootstrap_tenant_and_administrator.sql` | First-deployment bootstrap tenant, branches, first administrator, Keycloak identity link, membership, assignments, business date |
| `V4__grant_local_admin_invite_approve_and_seed_checker.sql` | Grants `user.invite`/`user.approve`/`user.assign_branch` to the bootstrapped `local-admin` role, missing from `V3`, and seeds a second bootstrap actor (`local.checker`) holding the same role, since `local.admin` cannot approve its own invitations |
| `V5__accounting_permission_catalogue.sql` | 26-code `accounting` permission catalogue (reference data only, no DDL), granted in full to `PLATFORM_SUPER_ADMIN` and as ten tenant-configuration codes to the bootstrap `local-admin` role; `PLATFORM_SUPPORT` deliberately receives none — see [accounting authorization](../security/accounting-authorization.md) |
| `V6__accounting_fiscal_calendar_and_chart_of_accounts.sql` | The first accounting schema: `accounting_fiscal_year`, `accounting_fiscal_period`, `gl_account` and their two transition logs, plus `btree_gist` in a dedicated `extensions` schema — see [the accounting schema](accounting-erd.md) |
| `V7__accounting_journal_schema.sql` | The immutable double-entry kernel: `posting_request`, `journal_entry`, `journal_line`, their indexes, and the `reference_sequence` backfill for organisations created in SQL — see [the accounting schema](accounting-erd.md) |
| `V8__accounting_posting_rules.sql` | Versioned, effective-dated posting rules: `posting_rule`, `posting_rule_version`, `posting_rule_leg`, their transition log, and the `posting_request` rule-version foreign key — see [the accounting schema](accounting-erd.md) |
| `V9__accounting_control_accounts_and_reconciliation.sql` | The control-account classification on `gl_account`, the `control_account_reconciliation_run` evidence table, and the sub-ledger drill-down index on `journal_line` — see [the accounting schema](accounting-erd.md) |
| `V10__accounting_manual_journals.sql` | The manual-journal draft aggregate: `manual_journal`, `manual_journal_line` and their transition log — see [the accounting schema](accounting-erd.md) |
| `V11__accounting_control_account_uniqueness.sql` | `uq_gl_account_control_kind` replacing the non-unique `idx_gl_account_control`: one control account per sub-ledger class per tenant, because the sub-ledger proof asks about a class rather than an account — see [the accounting schema](accounting-erd.md) |
| `V12__accounting_manual_journal_external_reference.sql` | `manual_journal.external_reference`: the document a hand-keyed adjustment answers to, structured so it can be searched and reported on rather than buried in the narrative — see [the accounting schema](accounting-erd.md) |
| `V13__accounting_journal_line_append_guard.sql` | `fn_journal_line_append_guard` and `trg_journal_line_append_guard`, the repository's first trigger, **dropped by `V50`** (#419; its join to `journal_entry` took a relation-level `SIREAD` lock over every tenant's headers, so postings in different tenants aborted each other under `SERIALIZABLE`, replaced by a declarative key, [ADR 0052](../adr/0052-journal-line-count-constraint-replaces-append-guard.md)): an `AFTER INSERT … FOR EACH STATEMENT` guard refusing any statement that leaves a journal holding more `journal_line` rows than its header's `line_count` declares. It closes the late append `REVOKE UPDATE, DELETE` cannot reach; because `line_count` is itself mutable, it is complete only against a role that cannot `UPDATE journal_entry`, which `V42` (#54) makes the application role — see [the accounting schema](accounting-erd.md) and [ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md) |
| `V18__branch_opened_closed_on_backfill.sql` | Data-only, best-effort backfill of `branch.opened_on` / `closed_on` for branches that predate the release that stamps them on transition (#165): where still `NULL`, the date of the earliest `branch_transition_log` row entering `ACTIVE` / `CLOSED` in the organisation's timezone (UTC for a zone not in the IANA list (this includes offset ids such as `+03:00`, `UTC+03:00` or `GMT+3`, which are dated in UTC and can be a day off)). The dates are approximate, branches with no matching log row stay `NULL`, `closed_on` is clamped up to `opened_on` (and a derived `opened_on` down to a stored `closed_on`) to satisfy `chk_branch_dates`, and no other column is touched. Idempotent. `V14`–`V17` are described in `CLAUDE.md` |
| `V19__branch_update_permission.sql` | Reference data only (no DDL), #203: seeds the `branch.update` permission (`branch` module, `HIGH`, id `40000000-…-000000000064`) that now gates `PATCH /api/v1/branches/{id}` in place of `branch.create`. Granted to `PLATFORM_SUPER_ADMIN`, and **copied to every role and every direct membership override (same `ALLOW`/`DENY` effect) that holds `branch.create` at migration time**, so nobody who could `PATCH` loses the ability; a role without `branch.create` receives nothing. To take `PATCH` away from a role, revoke `branch.update`. Idempotent (`ON CONFLICT DO NOTHING`), with pre- and post-condition checks. See [authorization model](../security/authorization-model.md#branch-update) |
| `V20__platform_organisation_stays_active.sql` | One `CHECK`, no data, #205: `chk_organisation_platform_always_active` on `organisation` (`id <> '00000000-…-000000000000' OR status = 'ACTIVE'`) so the reserved `PLATFORM` organisation can never leave `ACTIVE`. Constrains that one row only; asserts in-file that it exists and is `ACTIVE`; fails an offending `UPDATE` with `check_violation` (23514). A CHECK, not a trigger ([ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md) does not apply); `DELETE` is not covered by it and is refused by the foreign keys instead. See [authorization model](../security/authorization-model.md#the-platform-organisation-is-never-a-tenant) |
| `V22__permission_catalogue_metadata.sql` | Catalogue metadata, no grant changes (ADR 0030): `permission.kind` (`VIEW` / `MUTATION` / `CONTEXT`), `permission.grant_scope` (`TENANT` / `PLATFORM`), both `NOT NULL` once the 81 live codes are classified (so a later permission migration must insert them), and the join table `permission_view_requirement` (`permission_id` and `required_view_permission_id`, both `permission (id)`, unique pair, never equal; 61 rows because `user.invite` needs two views). No role or override is touched. Re-runnable with in-file asserts. See [authorization model](../security/authorization-model.md#catalogue-metadata) |
| `V23__seeded_admin_roles_hold_every_permission_of_their_scope.sql` | Data only, no DDL: every existing seeded `TENANT_ADMIN` and the bootstrap `local-admin` hold every `ACTIVE` `grant_scope = 'TENANT'` permission (and lose the inert platform-only `tenant.*` rows); `PLATFORM_SUPER_ADMIN` holds every `ACTIVE` code; `PLATFORM_SUPPORT` gains the platform selection, profile and reads; `IAM_ADMIN`, `BRANCH_MANAGER` and `BRANCH_OPERATOR` gain the views their purpose needs. Tenant-customised roles are never touched; idempotent, asserted in-file |
| `V40__accounting_journal_line_header_agreement.sql` | Declarative only, no trigger, #360: a `journal_line` agrees with its `journal_entry` on period, posting date, both currency codes and branch (`branch_key`, a generated NOT NULL stand-in for "no branch" on both tables, `uq_journal_entry_line_agreement`, and `fk_journal_line_entry_agreement`, which replaces `fk_journal_line_entry`), and a line in the functional currency converts at par (`chk_journal_line_same_currency_identity`, relaxed deliberately by #122). It does not enforce that the lines sum to the header (#361) or immutability (#359); the three proof queries under `docs/operations/sql/` detect those — see [the accounting schema](accounting-erd.md) |
| `V41__accounting_fiscal_period_lock_permission.sql` | Reference data only, no schema, #364: `fiscal_period.lock` (`MUTATION`, `TENANT` scope, `HIGH`, module `accounting`, requires `fiscal_period.view`, id `41000000-…-000000000027`), checked by `FiscalPeriodLifecycleService.lock` through the break-glass path (no system-actor exemption, a mandatory reason, an actor other than the period's closer) in place of `fiscal_period.close`. Granted to `PLATFORM_SUPER_ADMIN`, every seeded `TENANT_ADMIN` and the bootstrap `local-admin` (V23's rule) and to nobody else, not `ACCOUNTING_APPROVER`. Writes `kind`, `grant_scope` and the view requirement with the row; idempotent, asserted in-file — see [accounting authorization](../security/accounting-authorization.md) |
| `V42__accounting_application_role_and_ledger_privileges.sql` | Roles and grants, no table, no data, no trigger, #359: creates the `NOLOGIN` group role named by the `app-role` placeholder (default `finaxis_app`) when absent; `USAGE` but no `CREATE` on `public` (revoked from `PUBLIC` too) and `USAGE, CREATE` on the owner-owned `platform_runtime`, where the starters create their tables; `SELECT, INSERT, UPDATE, DELETE` on every owner table in `public` (and by `ALTER DEFAULT PRIVILEGES` on later ones), narrowed to `SELECT, INSERT` on `journal_entry`, `journal_line` and the four accounting transition logs, a column-level `UPDATE` on `posting_request` and `control_account_reconciliation_run`, no `DELETE` on `gl_account`, no `UPDATE` on `audit_event` and `SELECT` only on `flyway_schema_history`. Supersedes `V13`'s "once #54 lands"; idempotent, asserted in-file — see [the accounting schema](accounting-erd.md#database-privileges) |
| `V43__accounting_rebuild_evidence_and_manual_journal_revisions.sql` | Two append-only tables, no data, no trigger, #387: `gl_account_daily_balance_rebuild` (the reason and counts of each accepted daily-balance rebuild) and `manual_journal_revision` (each draft version an amendment replaced), so free text kept off `audit_event` has an accounting home. The application role holds `SELECT, INSERT` on both, granted explicitly after a `REVOKE ALL`. Not idempotent: `CREATE TABLE` without `IF NOT EXISTS`, on purpose — see [the accounting schema](accounting-erd.md) |
| `V44__platform_runtime_owned_by_migrating_role.sql` | One assertion, no table, no data, no grant, no trigger, #391: schema `platform_runtime` exists and is owned by the role Flyway migrates as, or the migration raises with the operator step. Read-only, so idempotent |
| `V45__accounting_stranded_draft_cancellation.sql` | One permission, one widened CHECK and one rebuilt unique index, no data, no table, no trigger, #390: `accounting_draft.cancel` (`MUTATION`, `TENANT` scope, `HIGH`, module `accounting`, requires `gl_account.view` and `journal.view`, id `41000000-…-000000000028`, break-glass, granted by V23's rule and to nobody else); `chk_gl_account_status` admits `CANCELLED`; `uq_gl_account_organisation_code` becomes a partial unique index that does not count a `CANCELLED` row, so a cancelled draft frees its code. Re-runnable, asserted in-file — see [the accounting schema](accounting-erd.md) |
| `V46__accounting_journal_entry_balanced_at_commit.sql` | One function and one deferred constraint trigger, no table, no data, no grant, #361: `fn_journal_entry_balanced` and `trg_journal_entry_balanced` (`AFTER INSERT ON journal_entry DEFERRABLE INITIALLY DEFERRED FOR EACH ROW`), the repository's only trigger since `V50` dropped `V13`'s, refusing at commit (`23514`) any new journal whose lines do not number `line_count` or do not sum to its header totals. `SECURITY INVOKER` with a pinned `search_path`; proves the existing ledger with the same predicate before installing and refuses to install over a violation; asserts its shape in-file. Binds the application role, not the owner, so the header-versus-lines proof keeps running — see [the accounting schema](accounting-erd.md) and [ADR 0047](../adr/0047-commit-time-journal-balance-trigger.md) |
| `V47__accounting_fiscal_period_close_request.sql` | One table, no data, no trigger, #379: `fiscal_period_close_request`, a request to close one period that a second person approves or rejects and only its requester withdraws. CHECKs carry the second-actor, withdrawal and reason rules; the partial unique index `uq_fiscal_period_close_request_pending` allows one `PENDING` request per period. The application role holds `SELECT, INSERT` and a column-level `UPDATE` on the decision columns only. Written by `FiscalPeriodCloseRequestService` and the approval in `FiscalPeriodLifecycleService` — see [the accounting schema](accounting-erd.md) and [ADR 0048](../adr/0048-period-close-request-and-approval.md) |
| `V48__accounting_account_currency_and_designation.sql` | Columns, constraints and backfills, no table, no grant, no trigger, #122: `gl_account.currency_code` (`NOT NULL`, backfilled from the organisation's base currency, `chk_gl_account_currency`, `uq_gl_account_currency_key`) and `fk_journal_line_account_currency`, which replaces `fk_journal_line_account`, so a line is in its account's currency and an account's currency cannot move under a line; `V40`'s agreement key rebuilt without `currency_code` (same names), so one journal may hold lines in several currencies; `gl_account.designation` (`FX_ROUNDING` only, its shape `CHECK` and the partial unique index `uq_gl_account_designation`); and the nullable `manual_journal_line` conversion pair (`exchange_rate`, `functional_amount`), backfilled to `(1, amount)` for every functional-currency line. Refuses, naming the first line, a ledger holding a line outside its organisation's base currency — see [the accounting schema](accounting-erd.md) and [ADR 0050](../adr/0050-per-account-currency-and-declared-exchange-rates.md) |
| `V50__accounting_journal_line_count_constraint.sql` | One column, one `CHECK`, a rebuilt key and the drop of `V13`'s trigger, no table, no grant, #419: `journal_line.entry_line_count` (backfilled from the header, `NOT NULL`), `chk_journal_line_number_within_count`, and the agreement key rebuilt over seven columns with the header's declared `line_count`, so a journal cannot hold more lines than it declares and the header's count cannot move under its lines. Drops `trg_journal_line_append_guard` and `fn_journal_line_append_guard`: the repository now has one trigger, `V46`'s. One transaction, refuses a ledger already breaking the rule — see [the line-count key](accounting-erd.md#the-line-count-key-v50) and [ADR 0052](../adr/0052-journal-line-count-constraint-replaces-append-guard.md) |
| `V53__accounting_exchange_rates_and_tolerance.sql` | Two tables, five permissions, no trigger, #444: `exchange_rate` (a reference rate by currency, type and date) and `exchange_rate_tolerance` (the approved band and rate age), each a request that a second person approves, rejects or the proposer withdraws, with CHECKs for the second-actor and withdrawal rules and partial unique indexes allowing one `PENDING` and one `APPROVED` row per key. The application role holds `SELECT, INSERT` and a column-level `UPDATE` on the decision columns. Seeds `exchange_rate.view`, `.propose`, `.approve` and `exchange_rate_tolerance.propose`, `.approve` (ids `41000000-…-029` to `-033`) with their kind, scope and view requirements; the administrators get all five, `ACCOUNTING_OPERATOR` the rate view and propose, `ACCOUNTING_APPROVER` the rate view and approve — see [the accounting schema](accounting-erd.md) and [ADR 0054](../adr/0054-reference-exchange-rates-and-tolerance.md) |

`V1`–`V3` will never be edited again. Every future change is a forward-only `V4+` migration.

States are stored as text with `CHECK` constraints rather than PostgreSQL enums, so adding a state
is an ordinary forward-only migration instead of an enum rewrite.

> Accounting tables (from `V6`) are designed separately and are not drawn here. See
> [the accounting schema](accounting-erd.md).

## Entity relationships

```mermaid
erDiagram
    ORGANISATION ||--o{ BRANCH : owns
    USER_ACCOUNT ||--o{ KEYCLOAK_IDENTITY_LINK : authenticates
    USER_ACCOUNT ||--o{ USER_ORGANISATION_MEMBERSHIP : joins
    ORGANISATION ||--o{ USER_ORGANISATION_MEMBERSHIP : scopes
    USER_ORGANISATION_MEMBERSHIP ||--o{ USER_BRANCH_ASSIGNMENT : receives
    BRANCH ||--o{ USER_BRANCH_ASSIGNMENT : targets
    USER_ORGANISATION_MEMBERSHIP ||--o{ MEMBERSHIP_PERMISSION : overrides
    PERMISSION ||--o{ MEMBERSHIP_PERMISSION : is_overridden
    ORGANISATION ||--o{ ROLE : owns
    ROLE ||--o{ ROLE_PERMISSION : grants
    PERMISSION ||--o{ ROLE_PERMISSION : is_granted
    PERMISSION ||--o{ PERMISSION_VIEW_REQUIREMENT : requires_view
    USER_ORGANISATION_MEMBERSHIP ||--o{ USER_ROLE_ASSIGNMENT : receives
    ROLE ||--o{ USER_ROLE_ASSIGNMENT : assigns
    ORGANISATION ||--o{ ORGANISATION_SETTING : configures
    ORGANISATION ||--|| BUSINESS_DATE : has
    ORGANISATION ||--o{ BUSINESS_DATE_HISTORY : records
    ORGANISATION ||--o{ REFERENCE_SEQUENCE : counts
    ORGANISATION ||--o{ AUDIT_EVENT : audits
    ORGANISATION ||--o{ ORGANISATION_TRANSITION_LOG : changes
    BRANCH ||--o{ BRANCH_TRANSITION_LOG : changes
    USER_ACCOUNT ||--o{ USER_ACCOUNT_TRANSITION_LOG : changes
    USER_ORGANISATION_MEMBERSHIP ||--o{ USER_ORGANISATION_MEMBERSHIP_TRANSITION_LOG : changes
    ORGANISATION ||--o| ORGANISATION_INITIAL_ADMINISTRATOR_BOOTSTRAP : bootstraps
    USER_ACCOUNT ||--o{ IDENTITY_DISPATCH_LOG : dispatches
```

## Identifier conventions

Every table carries two UUIDs, and the distinction matters —
[ADR 0015](../adr/0015-client-suppliable-guid-alternate-key.md) has the full reasoning.

| Column | Who generates it | Purpose |
| --- | --- | --- |
| `id` | **The application, never a client.** `id UUID PRIMARY KEY DEFAULT uuidv7()` — the database generates it and the application reads it back with `RETURNING`. | Primary key |
| `guid` | **The client may supply it**; the database fills it with `uuidv7()` when omitted. `guid UUID NOT NULL DEFAULT uuidv7()` with a unique constraint. | Stable external alternate key for cross-service writes and updates |

`uuidv7()` is a PostgreSQL 18 built-in (spelled `uuidv7`, not `uuid7`). Time-ordered keys append to
the right edge of the index instead of scattering. `UUID.randomUUID()` is banned in production code
and guarded by `IdentifierGenerationRuleTests`.

No API currently accepts a client-supplied `guid` — the column exists so the migration is behind us.

Two tables have no `id` and did not gain one: `api_idempotency_record` (composite primary key
`(scope_organisation_id, idempotency_key)`) and `organisation_initial_administrator_bootstrap`
(primary key `organisation_id`). Both still carry `guid`.

## Tenant isolation

`user_account` is global and has no organisation foreign key. Everything else that is
tenant-scoped carries `organisation_id`, and the boundary is enforced by **composite foreign keys**
rather than by application filtering, so a cross-tenant write is impossible even with an
application bug:

| Constraint | Prevents |
| --- | --- |
| `fk_branch_parent_same_organisation (organisation_id, parent_branch_id)` | A branch hierarchy spanning organisations |
| `fk_user_branch_assignment_branch (organisation_id, branch_id)` | Assigning a user to another organisation's branch |
| `fk_user_branch_assignment_membership (organisation_id, user_id)` | A branch assignment without a membership |
| `fk_user_role_assignment_role (organisation_id, role_id)` | Assigning another organisation's role |
| `fk_membership_permission_membership (organisation_id, membership_id)` | An override crossing organisations |

These require an extra unique index on each parent (`uq_branch_organisation_id`,
`uq_membership_organisation_id`, `uq_role_organisation_id`) purely as a target for the composite
key. That write cost is deliberate. See
[ADR 0011](../adr/0011-global-user-with-tenant-membership.md).

## Table notes

| Table | Ownership and purpose |
| --- | --- |
| `organisation` | Top-level isolation boundary. `tenant_code` is the stable external code. `00000000-…-000000000000` is the reserved `PLATFORM` organisation. |
| `branch` | Organisation-owned operating location. The composite parent FK prevents hierarchies crossing organisations. |
| `user_account` | Global platform user, no organisation FK. Unique on `LOWER(email)` and `LOWER(username)` platform-wide. |
| `keycloak_identity_link` | Binds a user to a Keycloak subject. Stores no secret. Keycloak authenticates; the application authorizes. |
| `user_organisation_membership` | The user's access boundary for one organisation, plus invite-pending flags and optional primary branch. No membership means no access. |
| `user_branch_assignment` | Active operational branch scope. A partial unique index permits historical revoked rows while blocking duplicate active grants. |
| `permission` | Global, platform-defined permission catalogue with `risk_level` (`LOW`…`CRITICAL`). Codes, not role names, drive runtime authorization. Since `V22` each code also carries a `kind` (`VIEW`/`MUTATION`/`CONTEXT`) and a `grant_scope` (`TENANT`/`PLATFORM`), both `NOT NULL`. |
| `permission_view_requirement` | Pairs a `MUTATION` permission with each `VIEW` permission it requires (ADR 0030), so a role or caller holding the mutation must also hold the views. A join table because `user.invite` needs two. Reference data, changed only by a forward migration; that the ends are a mutation and a view is asserted by the migration and `PermissionCatalogueMetadataTests`, not by a constraint (no trigger, ADR 0024). |
| `role` | Organisation-owned. The same `role_code` may exist independently per organisation. |
| `role_permission` | Grants a catalogue permission to an organisation's role. |
| `membership_permission` | Direct `ALLOW`/`DENY` override on one membership, layered over role-derived grants. `DENY` wins. |
| `user_role_assignment` | Organisation- or branch-scoped role assignment. Two partial unique indexes prevent duplicate active grants at each scope. |
| `organisation_setting` | Effective-dated configuration. Values flagged sensitive must be encrypted before persistence. |
| `business_date` | One optimistic-locked controlled business date per organisation. |
| `business_date_history` | Append-only log of business-date and COB status changes. |
| `reference_sequence` | Organisation-scoped reference counters; survives metadata-only deprovisioning. |
| `identity_dispatch_log` | Idempotency ledger for Keycloak provisioning and application invites, keyed by a deterministic `dispatch_key`. |
| `organisation_initial_administrator_bootstrap` | Maker-checker detail and asynchronous status for the first administrator of a new tenant. |
| `api_idempotency_record` | Durable `Idempotency-Key` store, scoped per organisation, with a `CHECK` that a `COMPLETED` row has a coherent stored response. |
| `*_transition_log` (5 tables) | Append-only lifecycle history, one per aggregate (`V33` added `role_transition_log`), each tenant-scoped with composite FKs. |
| `audit_event` | Append-only business/security audit evidence. Must never contain credentials, bearer tokens, cookies, or raw sensitive PII. |

## Audit columns and optimistic locking

Mutable tables carry UTC `created_at`, `updated_at`, `created_by`, `updated_by`, and `row_version`.
Two intentional exceptions: `business_date` tracks `last_advanced_at`/`advanced_by` because
advancing is its only mutation, and `audit_event` is append-only so it has no `updated_*` columns —
its `event_time` records when it occurred.

`created_by`/`updated_by` are populated either by Spring Data JDBC auditing or explicitly by the
jOOQ adapters, both resolving the same actor and falling back to `SystemActor.ID`
(`00000000-…-000000000001`). See
[ADR 0014](../adr/0014-spring-data-jdbc-auditing.md).

## Indexing

Beyond primary keys and the unique constraints above, `V1` indexes three things and nothing else:

1. **Every foreign key.** PostgreSQL does not index FKs automatically, and an unindexed FK turns
   parent deletes and cascade checks into sequential scans.
2. **Tenant-scoped listing paths**, as `(organisation_id, status)` and
   `(organisation_id, created_at DESC, id DESC)` for keyset-friendly pagination.
3. **Append-only log reads**, as `(organisation_id, entity_id, created_at DESC)`.

No speculative indexes were added. Every index costs write throughput, and this schema has no
production query telemetry yet — indexes should be added in response to measured plans, not
guesses.

## Tables deliberately outside Flyway

`outbox_record` (Namastack), `event_publication` (Spring Modulith), and the JobRunr tables are
created by their own starters at runtime, in the schema `platform_runtime` (`V42`: the pool's
search path puts it first, and it is the only schema the application role may create in). They
are not in these migrations, do **not** carry
`guid`, and their schema is owned by the library version. `OutboxSchemaAndRetryIntegrationTests`
asserts the columns the application depends on, acting as a canary for a starter upgrade that
changes the contract. See
[transactional-outbox-amqp.md](../architecture/transactional-outbox-amqp.md).

## Resetting a local database

Flyway will refuse to start against a database holding the pre-reset history. Wipe and recreate:

```bash
docker compose down -v && docker compose up -d postgres redis rabbitmq keycloak
```
