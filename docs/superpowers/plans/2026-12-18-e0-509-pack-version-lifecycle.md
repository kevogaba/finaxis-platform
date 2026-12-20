# E0.3 (#509): Pack Version Lifecycle With Platform Maker-Checker Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

## Assumptions (read first; each is a decision taken without the owner, recorded in the PR)

1. **No migration.** `V59` already holds every table, CHECK, exclusion constraint, partial unique
   index, grant and permission this issue needs; `V63` (#508) is the newest file and #509 adds
   none. Where the database cannot enforce a rule with `V59`'s grants, the plan enforces it in the
   store, pins the grant with a test and asks the owner (O1), never adds `V64`.
2. **No REST routes, no read service.** E0.8 (#513) owns the routes, their DTOs and the DTO
   `@Size` bound; #509 ships application services only (the issue's "Out of scope"). Tests call
   the services directly, inside `TenantAdminOrganisationFixture.withRequestContext { }`.
3. **"Today" is ADR 0060 Q2's current date, read #507's way, widened to every tenant of the
   market** (decision I): `max(UTC date of the Clock, greatest business_date of any organisation
   whose country_code is the pack's market)`. Bindings (#512) do not exist, so "bound tenant"
   cannot be read; the market's tenants are its superset (O2). Unlocked read (#507 decision I).
4. **The author submits** (O3): submit is `regulatory_pack.propose` and the version's author only;
   therefore the submitter is always the author, and the `..._checker_is_submitter` refusal is
   reachable only for a row a fixture planted (or #511's sentinel rows). Both checks are built,
   because `chk_regulatory_pack_version_second_actor` holds both.
5. **Withdraw is `DRAFT -> CANCELLED` only** (W1, O5). A pending version is returned by a checker
   first.
6. **An approved version's content is immutable through the application; against the application
   role it is immutable for every column except `parameter_revision` and `content_digest`** (and
   a new key inserted at a new revision), which `V59`'s column grant leaves open by design (Q1).
   That residual is detected by #510's digest recomputation, not prevented (O1).
7. **`DRAFT` may carry a `status_reason`** (`chk_regulatory_pack_version_reason` forbids none):
   return writes the checker's reason there, submit clears it.
8. **Jackson 2** (`com.fasterxml.jackson`) is the JSON library, as `CanonicalJson` uses it.
9. **Every regulatory audit row is `HIGH`** (O6), set with `AuditCommand.copy(severity = HIGH)`:
   these acts change the rules every bound tenant runs under.

**Goal:** Let a platform maker propose, amend, submit and withdraw a regulatory pack version and a
second platform person return, reject or approve it, the approval validating every parameter
against the #506 catalogue, re-proving the submitted `content_digest`, refusing an
`effective_from` on or before the current date and superseding the previous version so dates stay
contiguous; each act writing one transition-log row, one audit row (no values) and its change rows
(values) in one transaction.

**Architecture:** The `regulatory` module (D13) gains a domain FSM
(`RegulatoryPackVersionLifecycle`, executed by `common.transitions`), two application services in
`regulatory.application.packs` (`PackVersionProposalService`: propose, amend, submit, withdraw;
`PackVersionDecisionService`: return, reject, approve with supersede) over shared components (the
transition runner, the separation-of-duties controls, the audit and change-row writers), and a
regulatory-owned permission port (`regulatory.RegulatoryPermissionGuard`) that `iam` implements,
as `iam` implements accounting's. The stores from #506 gain three queries, constraint translation
and immutability guards. Discharging #504's audit ratchet (`HighRiskOperationAuditCoverageTests`)
is part of the change.

**Tech Stack:** Kotlin, Java 25, Spring Boot Web MVC, Spring Modulith, jOOQ (generated from the
migrations), PostgreSQL 18 via Testcontainers (`SharedTestContainers`), Jackson 2, JUnit 5 and
kotlin.test, ArchUnit.

**Spec (read all three; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: D3 (versioned, immutable once approved,
  exclusion constraint), D5 (the catalogue), **W1** (the graph, approval validates and requires
  citations, the predecessor's `effective_to`), W4 (the change log), **Q1** (parameter revisions,
  detection of the residual), **Q2** (current date), **Q4** (global change rows under `PLATFORM`).
- `docs/database/regulatory-erd.md`: "Column definitions" for `regulatory_pack_version`,
  `regulatory_parameter` and the transition log; `content_digest`'s definition; "Writing a change
  row (#504)"; #506's open item 4 (cap the list); the "As built (#507)" and "(#508)" sections as
  the shape of this issue's own.
- Issue #509 (`gh api repos/kevogaba/finaxis-platform/issues/509 --jq .body`).

### Decisions this plan takes on the owner's behalf (advisor recommendations; record in the PR)

- **A. Placement.** Domain: `regulatory/domain/RegulatoryPackVersionLifecycle.kt` (enum
  `RegulatoryPackVersionTransition {PROPOSE, AMEND, SUBMIT, WITHDRAW, RETURN, REJECT, APPROVE,
  SUPERSEDE}`, `RegulatoryPackVersionAggregate : Transitionable<RegulatoryPackVersionStatus>`,
  `object RegulatoryPackVersionLifecycle { val GRAPH }`, the `GlAccountLifecycle` shape). PROPOSE is
  declared `DRAFT -> DRAFT` (the ERD's creation row), AMEND `DRAFT -> DRAFT`. Application:
  `regulatory.application.packs`. Alternative (rejected): one service of eight methods; it breaks
  detekt's `LargeClass`/`TooManyFunctions` and mixes the maker's and checker's permission.
- **B. Permission port owned by regulatory, implemented in iam.** Interface
  `com.finaxis.platform.regulatory.RegulatoryPermissionGuard` (module root package, so it is the
  module's API),
  implemented by `iam.adapter.outbound.authorization.RegulatoryPermissionGuardAdapter`
  through `AuthorizationService.requirePermissionWithViews(actorId, PlatformOrganisation.ID,
  code)`. `iam` adds `"regulatory"` to `allowedDependencies`; `regulatory` adds `common::audit`,
  `common::context`, `common::persistence`. Alternatives (rejected): calling lifecycle's
  `PermissionGuard` (lifecycle will depend on regulatory with #512: a cycle), placing the services
  in lifecycle (D13 puts packs in regulatory).
- **C. Permission per act, checked first.** propose, amend, submit, withdraw:
  `regulatory_pack.propose`; return, reject, approve: `regulatory_pack.approve` (V59's
  descriptions). The guard runs before any lookup, so an unknown id answers the named 403 to a
  caller without the code (CLAUDE.md "A mutation implies its view": the adapter requires
  `regulatory_pack.view` too). Then a system actor (`SystemActor.isSystemActor`) is refused 403
  `regulatory.pack_version_system_actor`, audited `DENIED`: a person makes and checks rules.
- **D. Who may act on a version.** amend, submit, withdraw: its author only (403
  `regulatory.pack_version_not_author`). return, reject, approve: never its author (403
  `regulatory.pack_version_checker_is_author`) nor its submitter (403
  `regulatory.pack_version_checker_is_submitter`), author checked first. Each refusal is recorded
  `DENIED` through `AuditService.recordIndependently` (REQUIRES_NEW), metadata the code only, then
  thrown. Read under the version's `FOR UPDATE` lock, after the transition is found legal.
- **E. Reasons and summary.** return, reject, withdraw require a reason: blank 422
  `regulatory.pack_version_reason_required`, over 500 code points 422
  `regulatory.pack_version_reason_too_long`. `change_summary`: blank or over 2000 code points 422
  `regulatory.pack_version_change_summary_invalid`. Reasons go to the log's `reason` column and
  `status_reason`, never to audit or change rows.
- **F. Parameter bound.** `PackVersionLimits.MAX_PARAMETERS = 100` (17 catalogue keys today; room
  for growth, small enough to bound a version's change rows); more is 422
  `regulatory.pack_version_too_many_parameters`, checked before the catalogue. Closes #506 open
  item 4 at the application layer; #513's DTO `@Size` repeats it.
- **G. Catalogue at every content act.** `RegulatoryParameterCatalog.checkVersion(licenceClass,
  parameters).requireValid()` at propose, amend, submit and approve; at submit and approve the
  input is the stored rows of `parameter_revision` mapped to `ProposedParameter(key, valueType,
  valueJson, sourceCitation)`, so the canonical value comes out of the catalogue, never from
  jsonb's key order. An amend whose validated set equals the stored one is a no-op that writes
  nothing and returns the version unchanged. Otherwise it inserts the whole set at revision + 1 and
  moves `parameter_revision` (Q1).
- **H. Content digest.** `PackVersionDigest.of(packCode, versionNumber, effectiveFrom,
  parameters)`: lower-case hex SHA-256 over the UTF-8 bytes of `CanonicalJson.write` of the
  object `{"effective_from": "<yyyy-MM-dd>", "pack_code": ..., "parameters": [...sorted by key:
  {"key", "source_citation", "value": <the canonical value as a JSON node>, "value_type": <enum
  name>}], "version_number": <int>}` (sorted keys, compact, no whitespace). Revision and summary
  are excluded: they are not content. Computed at submit, recomputed at approve; a mismatch is 409
  `regulatory.pack_version_content_mismatch`, audited `DENIED`. Vectors in Task 2.
- **I. Current date.** `PackVersionCurrentDate.of(utcToday, greatestBusinessDate) = max`, through
  a regulatory port `MarketBusinessDates.greatestBusinessDateIn(marketCode): LocalDate?` and its
  jOOQ adapter (#507's query, rewritten in regulatory because #507's lives in lifecycle).
  `effective_from <= current date` is 422 `regulatory.pack_version_effective_from_not_future`, at
  propose, submit and approve.
- **J. Approve order** (`ex_regulatory_pack_version_no_overlap` is not deferrable, so the
  predecessor closes first): permission -> lock version `FOR UPDATE` -> legal -> system actor ->
  author/submitter -> pack `FOR SHARE`, `ACTIVE` (409 `regulatory.pack_retired`) -> catalogue
  over stored rows -> digest -> current date -> lock latest `APPROVED` version of the pack
  `FOR UPDATE` -> its `effective_from` must be before ours (422
  `regulatory.pack_version_starts_before_predecessor`) -> its `effective_to`, when set, must be at
  least our `effective_from - 1` (409 `regulatory.pack_version_not_contiguous`: a closed
  predecessor that would leave a gap; it cannot arise from the services, only from planted rows)
  -> SUPERSEDE predecessor (`effective_to = effective_from - 1`, log, audit, change rows) ->
  APPROVE (log, audit, change rows). The first approval of a pack has no predecessor.
- **K. Constraint names, never a 500.** The jOOQ store catches `DataAccessException` from
  `insert`/`updateLifecycle`, finds the quoted constraint name in the cause chain's
  `SQLException` message (the driver is `runtimeOnly`; no `PSQLException` import) and throws
  `PackVersionConstraintViolation(constraint: PackVersionConstraint)`:
  `uq_regulatory_pack_version_number` -> `NUMBER_TAKEN`, `uq_regulatory_pack_version_open` ->
  `OPEN_VERSION_EXISTS`, `ex_regulatory_pack_version_no_overlap` -> `DATES_OVERLAP`; anything else
  rethrown. Services map them to 409 `regulatory.pack_version_number_taken`,
  `regulatory.pack_version_in_preparation`, `regulatory.pack_version_dates_overlap`. The services
  pre-check the same conditions (open version, next number, contiguity), so the translation is the
  concurrent-race backstop; the transaction is aborted then, and nothing is written after it.
- **L. Immutability without a migration.** Store guards (programming errors,
  `IllegalStateException`): `updateLifecycle` on an `APPROVED` current refuses any change other
  than `status SUPERSEDED` plus `effective_to` (every other granted column equal), and on a
  `SUPERSEDED`, `REJECTED` or `CANCELLED` current refuses all; `RegulatoryParameterStore.insertAll`
  reads its version's status `FOR SHARE` and refuses unless `DRAFT`. An ArchUnit rule allows only
  `PackVersionTransitions` and the two services to call `updateLifecycle`/`insertAll`. Database
  tests pin what the application role can and cannot do (Task 6), including the Q1 residual (O1).
- **M. Audit rows.** `lifecycleTransitionCommand(actorId, tenantId = PlatformOrganisation.ID,
  aggregateType = "REGULATORY_PACK_VERSION", aggregateId, transition.name, from, to, outcome,
  metadata = …)`, severity `HIGH`. Actions are therefore `regulatory_pack_version.<transition>`.
  Metadata keys only: `packId`, `versionNumber`, `parameterRevision`, `parameterCount`,
  `reasonLength`, `supersededVersionId` (APPROVE), `supersededBy` (SUPERSEDE). No value, no
  citation, no reason text, no digest, no summary. A `DENIED` row carries the refusal code as its
  `reason` and `packId` in metadata; for a propose its resource id is null.
  `RegulatoryAuditActions` gains the six missing constants. The ratchet is discharged in Task 3.
- **N. Transition-log metadata.** PROPOSE `{versionNumber, parameterRevision, parameterCount}`;
  AMEND `{parameterRevision, parameterCount}`; SUBMIT `{contentDigest, parameterRevision}`; APPROVE
  `{contentDigest, parameterRevision, supersededVersionId?}`; SUPERSEDE `{supersededBy}`; RETURN,
  REJECT, WITHDRAW `{}`. Reasons only in the log's `reason`. Never a value (ERD).
- **O. Change rows (#504).** One `ConfigurationChange` per table per act, organisation
  `PlatformOrganisation.ID` (Q4), module `"regulatory"`, entity type `"REGULATORY_PACK_VERSION"`,
  entity id the version. Table `regulatory_pack_version` columns: PROPOSE adds `pack_id`,
  `version_number`, `effective_from`, `change_summary`, `status`, `parameter_revision`; AMEND
  modifies `parameter_revision`; SUBMIT modifies `status`, `content_digest`; RETURN modifies
  `status`, `content_digest` (to null); REJECT, WITHDRAW modify `status`; APPROVE modifies
  `status`; SUPERSEDE (entity the predecessor) modifies `status`, `effective_to`. Table
  `regulatory_parameter`, `column_affected` = the key, value `{"value_type", "value",
  "source_citation"}`: PROPOSE all ADDED; AMEND the diff against the previous revision; APPROVE the
  diff against the predecessor's parameters (all ADDED for a first version), `approvedBy` set on
  APPROVE's and SUPERSEDE's rows. `JsonValues.toPlain(JsonNode): Any?` converts a value before the
  recorder sees it: text -> String, boolean -> Boolean, integral -> Long (out of range ->
  `IllegalArgumentException("A JSON integer is out of range.")`, no value), decimal ->
  BigDecimal, null -> null, array -> List, object -> LinkedHashMap in sorted field order.
- **P. Separate test reservations.** Regulator `R509`; markets `XA`-`XH` (one per class, table in
  Global Constraints); `effective_from` years 2041-2047; licence classes from a class prefix plus
  an `AtomicInteger` (`"P5A" + n`), never a truncated UUID. Assertions filter by version id, pack
  id or `resource_id`; a change row's `old_value`/`new_value` is compared parsed (jsonb reorders
  keys).
- **Q. Error vocabulary.** `RegulatoryPackVersionErrors` (`regulatory.application.packs`), table:

  | Code | Exception (status) | Audited `DENIED` |
  | --- | --- | --- |
  | `regulatory.pack_not_found` | `ResourceNotFoundException` (404) | no |
  | `regulatory.pack_retired` | `ConflictException` (409) | no |
  | `regulatory.pack_version_not_found` | `ResourceNotFoundException` (404) | no |
  | `regulatory.pack_version_transition_not_allowed` | `ConflictException` (409) | no |
  | `regulatory.pack_version_stale` | `ConflictException` (409) | no |
  | `regulatory.pack_version_in_preparation` | `ConflictException` (409) | no |
  | `regulatory.pack_version_number_taken` | `ConflictException` (409) | no |
  | `regulatory.pack_version_dates_overlap` | `ConflictException` (409) | no |
  | `regulatory.pack_version_not_contiguous` | `ConflictException` (409) | no |
  | `regulatory.pack_version_content_mismatch` | `ConflictException` (409) | yes |
  | `regulatory.pack_version_starts_before_predecessor` | `InvalidOperationException` (422) | no |
  | `regulatory.pack_version_effective_from_not_future` | `InvalidOperationException` (422) | no |
  | `regulatory.pack_version_too_many_parameters` | `InvalidOperationException` (422) | no |
  | `regulatory.pack_version_change_summary_invalid` | `InvalidOperationException` (422) | no |
  | `regulatory.pack_version_reason_required` | `InvalidOperationException` (422) | no |
  | `regulatory.pack_version_reason_too_long` | `InvalidOperationException` (422) | no |
  | `regulatory.pack_version_system_actor` | `ForbiddenOperationException` (403) | yes |
  | `regulatory.pack_version_not_author` | `ForbiddenOperationException` (403) | yes |
  | `regulatory.pack_version_checker_is_author` | `ForbiddenOperationException` (403) | yes |
  | `regulatory.pack_version_checker_is_submitter` | `ForbiddenOperationException` (403) | yes |

  Plus the #506 catalogue codes from `requireValid()` (422) and `MissingPermissionException` (403
  `Missing permission: <code>.`). Every `safeDetail` is fixed text with no value.

## Global Constraints

- Kotlin only; lines at most 100; KDoc on every public production class and function; detekt zero
  findings (LongMethod 59 lines, `TooManyFunctions`, `LargeClass`, `ThrowsCount` honoured by
  splitting into the components in the file map, never by suppressing).
- Zero compiler or Gradle warnings; check with
  `./gradlew compileKotlin compileTestKotlin --rerun-tasks --no-build-cache --warning-mode all`.
- Identifiers: the database default (`.returning(...)`) or `uuidV7()`; never `UUID.randomUUID()`.
- Hand-written SQL qualifies every application table with `public.` and every function with
  `pg_catalog.` (`RawSqlSchemaQualificationIntegrationTests`); prefer the jOOQ DSL.
- Module boundaries: `ModulithArchitectureTest` and the ArchUnit hexagonal rules pass; the
  regulatory descriptor lists exactly `common::transitions`, `common::application`,
  `common::audit`, `common::context`, `common::persistence`, `jooq`; iam adds `regulatory`.
- Audit: no free text, no value, no reason in any regulatory audit row; DENIED rows through
  `AuditService.recordIndependently`; `HighRiskOperationAuditCoverageTests` passes with
  `MAXIMUM_PENDING_ENFORCEMENT = 0`.
- Change rows only through `ConfigurationChangeRecorder`
  (`ConfigurationChangeStoreAccessRuleTests`).
- Every write of one act (version row, parameter rows, transition log, audit, change rows) is in
  one transaction: services are `@Transactional`; the recorder is `MANDATORY`.
- No REST route, no DTO, no `@GatedRead` method, no migration.
- Test hygiene: `@Import(PostgresTestConfiguration::class) @SpringBootTest
  @TestConstructor(autowireMode = ALL)`; packs inserted as the owner (`IsolatedPostgresDatabase
  .ownerDsl`, the app role has no `INSERT` on `regulatory_pack`); operators from
  `TenantAdminOrganisationFixture.createPlatformOperator(label)` (full UUID in the username);
  reservations:

  | Test class | Market | Years |
  | --- | --- | --- |
  | `RegulatoryPackVersionStoreIntegrationTests` (additions) | `XA` | 2041 |
  | `JooqMarketBusinessDatesIntegrationTests` | `XB` | 2042 |
  | `PackVersionProposalServiceIntegrationTests` | `XC` | 2043 |
  | `PackVersionDecisionServiceIntegrationTests` | `XD` | 2044 |
  | `PackVersionLifecycleMatrixIntegrationTests` | `XE` | 2045 |
  | `PackVersionAuthorizationIntegrationTests` | `XF` | 2046 |
  | `PackVersionImmutabilityIntegrationTests` | `XG` | 2047 |
  | `PackVersionChangeRowIntegrationTests` | `XH` | 2045 (own packs) |

  A test that needs "today" in the future sets a tenant of its own market's business date by the
  owner DSL (`XB`-`XH` tenants exist only in that class). Dates far beyond 2041 are always in the
  future on the real clock (`Clock.systemUTC()`).
- One conventional commit for the whole branch at the end (Task 7); intermediate task commits are
  squashed before push. Trailers: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and
  `Claude-Session: https://claude.ai/code/session_01BmAN9msZ3fkw7g93pyNwGp`.
- `./gradlew qualityGate` passes before push (Docker daemon up: `docker ps`).

## Review Focus

1. **The approve ordering under the non-deferrable exclusion constraint**: closing the predecessor
   must precede the approved row's update, and a concurrent second approval must answer 409
   `dates_overlap`/`stale`, not a 500 (Task 5's two-transaction test).
2. **Values leaking into audit or log rows**: a citation or value string chosen to be unique
   (`"CITE-<n>"`, a currency) must not appear in any `audit_event` or transition-log row of the
   version (`AccountingAuditScan`-style scan in Task 6).
3. **Digest stability across jsonb**: a parameter whose object value Postgres reorders (MONEY
   `{"currency","amount"}`) must give the same digest at approve as at submit (Task 5).
4. **The Q1 residual**: the app role can still re-point `parameter_revision` on an approved row;
   the test pins it so a later grant change is a visible decision (Task 6, O1).
5. **An approval after a return-and-amend**: the digest is recomputed at the new submit; the old
   digest in the RETURN-cleared row never survives (Task 5).

---

## File map

Create (main, `src/main/kotlin/com/finaxis/platform/regulatory/`):
- `RegulatoryPermissionGuard.kt` (module API)
- `domain/RegulatoryPackVersionLifecycle.kt`
- `application/packs/PackVersionDigest.kt`, `JsonValues.kt`, `PackVersionCurrentDate.kt`,
  `PackVersionLimits.kt`, `RegulatoryPackVersionErrors.kt`, `MarketBusinessDates.kt`,
  `PackVersionConstraintViolation.kt`
- `application/packs/PackVersionTransitions.kt` (lock, legal, update, execute, audit)
- `application/packs/PackVersionControls.kt` (permission, system actor, author, checker, DENIED)
- `application/packs/PackVersionAudit.kt`, `PackVersionChangeRows.kt`
- `application/packs/PackVersionProposalService.kt`, `PackVersionDecisionService.kt`,
  `PackVersionCommands.kt`
- `adapter/outbound/persistence/JooqMarketBusinessDates.kt`
- `iam/adapter/outbound/authorization/RegulatoryPermissionGuardAdapter.kt`

Modify: `regulatory/package-info.java`, `iam/package-info.java`,
`regulatory/domain/RegulatoryAuditActions.kt`, `application/packs/RegulatoryPackPorts.kt`,
`adapter/outbound/persistence/JooqRegulatoryPackVersionStore.kt`,
`JooqRegulatoryParameterStore.kt`, test `common/audit/HighRiskOperationAuditCoverageTests.kt`,
test `regulatory/RegulatorySchemaFixture.kt`, docs (Task 7).

---

### Task 1: Store queries, constraint translation, immutability guards, market business dates

**Files:**
- Modify: `regulatory/application/packs/RegulatoryPackPorts.kt`,
  `regulatory/adapter/outbound/persistence/JooqRegulatoryPackVersionStore.kt`,
  `JooqRegulatoryParameterStore.kt`, test `regulatory/RegulatorySchemaFixture.kt`
- Create: `regulatory/application/packs/PackVersionConstraintViolation.kt`,
  `MarketBusinessDates.kt`, `regulatory/adapter/outbound/persistence/JooqMarketBusinessDates.kt`
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/adapter/outbound/persistence/`
  `RegulatoryPackVersionStoreIntegrationTests.kt` (extend; market `XA`),
  `JooqMarketBusinessDatesIntegrationTests.kt` (market `XB`)

**Interfaces:**
- Consumes: #506's `RegulatoryPackVersionStore`, `RegulatoryParameterStore`, jOOQ
  `REGULATORY_PACK_VERSION`, `REGULATORY_PARAMETER`, `ORGANISATION`, `BUSINESS_DATE`.
- Produces:
  - `RegulatoryPackVersionStore.nextVersionNumber(packId: UUID): Int` (max + 1 over every status,
    1 when none)
  - `RegulatoryPackVersionStore.findOpenVersion(packId: UUID): RegulatoryPackVersion?` (`DRAFT` or
    `PENDING_APPROVAL`)
  - `RegulatoryPackVersionStore.lockLatestApproved(packId: UUID): RegulatoryPackVersion?`
    (`APPROVED`, greatest `effective_from`, `FOR UPDATE`)
  - `enum class PackVersionConstraint { NUMBER_TAKEN, OPEN_VERSION_EXISTS, DATES_OVERLAP }`
  - `class PackVersionConstraintViolation(val constraint: PackVersionConstraint, cause: Throwable)
    : RuntimeException("A regulatory pack version constraint was violated: $constraint.", cause)`
    thrown by `insert` and `updateLifecycle`
  - `interface MarketBusinessDates { fun greatestBusinessDateIn(marketCode: String): LocalDate? }`
  - fixture `insertPack(marketCode: String, regulator: String, licenceClass: String,
    status: String = "ACTIVE"): UUID`

- [ ] **Step 1: Write the failing tests** (store class, `XA`, `effective_from` in 2041)
  - `nextVersionNumber is one for a new pack and max plus one after a cancelled version`
  - `findOpenVersion returns the pending version and null once it is approved`
  - `lockLatestApproved returns the approved version with the latest start and ignores superseded`
  - `insert of a second open version throws OPEN_VERSION_EXISTS` — `assertEquals(
    PackVersionConstraint.OPEN_VERSION_EXISTS, assertFailsWith<PackVersionConstraintViolation> {
    … }.constraint)`
  - `insert of a taken version number throws NUMBER_TAKEN` (first version `CANCELLED` by fixture)
  - `updateLifecycle into an overlapping approved window throws DATES_OVERLAP`
  - `updateLifecycle refuses to change the revision of an approved version` —
    `assertFailsWith<IllegalStateException>`, and the row is unchanged
  - `updateLifecycle allows APPROVED to SUPERSEDED with effective_to only`
  - `updateLifecycle refuses any change to a superseded, rejected or cancelled version`
  - `insertAll refuses a version that is not DRAFT` (`PENDING_APPROVAL` and `APPROVED`)
  - Market dates (`XB`): `greatestBusinessDateIn is null for a market with no tenant`; `… returns
    the greatest business date across the market's tenants` (two tenants by
    `TenantAdminOrganisationFixture`, `country_code` set to `XB` and business dates `05-01-2042`,
    `07-01-2042` by the owner DSL: `assertEquals(LocalDate.of(2042, 1, 7), …)`); `… ignores
    another market's tenant`.

- [ ] **Step 2: Run them to see them fail**

  Run: `./gradlew test --tests '*RegulatoryPackVersionStoreIntegrationTests' --tests
  '*JooqMarketBusinessDatesIntegrationTests'`
  Expected: compilation failure on the missing members.

- [ ] **Step 3: Implement.** Constraint translation per decision K (walk `cause` to the first
  `java.sql.SQLException`, search its message for each name). Guards per decision L, comparing the
  loaded `current` with `change`; `insertAll` selects the version's status `FOR SHARE` for each
  distinct `packVersionId` first. `JooqMarketBusinessDates`: `@Repository`, jOOQ `max(
  BUSINESS_DATE.CURRENT_BUSINESS_DATE)` joined to `ORGANISATION` on its id where
  `ORGANISATION.COUNTRY_CODE.eq(marketCode)`; copy #507's `JooqCalendarProfileSource
  .greatestBusinessDateIn` (lifecycle) for the join keys.

- [ ] **Step 4: Run them to see them pass** (same command). Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): pack version store queries and guards"`

---

### Task 2: Pure pieces: digest, JSON values, current date, limits, errors

**Files:**
- Create: `regulatory/application/packs/PackVersionDigest.kt`, `JsonValues.kt`,
  `PackVersionCurrentDate.kt`, `PackVersionLimits.kt`, `RegulatoryPackVersionErrors.kt`
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/application/packs/`
  `PackVersionDigestTests.kt`, `JsonValuesTests.kt`, `PackVersionCurrentDateTests.kt`

**Interfaces:**
- Consumes: `CanonicalJson.write(JsonNode): String`, `CanonicalJson.parseOrNull(String)`,
  `ValidatedParameter`.
- Produces:
  - `object PackVersionDigest { fun of(packCode: String, versionNumber: Int, effectiveFrom:
    LocalDate, parameters: List<ValidatedParameter>): String }` (64 lower-case hex)
  - `object JsonValues { fun toPlain(node: JsonNode): Any?; fun citedValue(valueType:
    RegulatoryParameterValueType, canonicalValueJson: String, sourceCitation: String):
    Map<String, Any?> }` (the change-row value of decision O, keys `value_type`, `value`,
    `source_citation`, `value_type` as the enum)
  - `object PackVersionCurrentDate { fun of(utcToday: LocalDate, greatestBusinessDate:
    LocalDate?): LocalDate }`
  - `object PackVersionLimits { const val MAX_PARAMETERS = 100; const val MAX_REASON = 500; const
    val MAX_SUMMARY = 2000 }`
  - `object RegulatoryPackVersionErrors` with one `const val` per code of decision Q and one
    factory per code (`fun notAuthor(): ForbiddenOperationException`, …).

- [ ] **Step 1: Write the failing tests.** The digest vectors (computed independently with
  Python `json.dumps(sort_keys=True, separators=(",", ":"))` and `hashlib.sha256`):

  ```kotlin
  private val docA = listOf(
      ValidatedParameter("default_language", LANGUAGE, "\"en\"", "ADR 0060 W7"),
      ValidatedParameter("market_currency", CURRENCY, "\"TZS\"", "ISO 4217"),
      ValidatedParameter("market_timezone", TIMEZONE, "\"Africa/Dar_es_Salaam\"",
          "IANA time zone database"),
      ValidatedParameter("supported_languages", LANGUAGE_LIST, "[\"en\",\"sw\"]", "ADR 0060 W7"),
  )
  // of("XA-R509-DIGEST", 1, 2041-01-01, docA)
  //   == "7ba8765751b596d1c4e9f631934dac6f6d3c2f84b6aeaea1879600bc88fed76d"
  // version 2 == "28f8cb8656e0add0f0078ed21c2907d00419261186a8768fd57c350e0db7d880"
  // market_currency citation "ISO 4217:2015"
  //   == "b561985d81eeb7356d2cf29bddb5c7682b90583bf1d6dd51bc4006d1d7e304eb"
  // empty list, version 1 == "248530934017bc73b9aa01e44412fb94b7fa7730e5486edb89eaad7fc930789f"
  // one MONEY: min_core_capital_amount, "{\"amount\":\"10000000\",\"currency\":\"TZS\"}",
  //   "GN 675 of 2019, reg 18(1)"
  //   == "c1050744ae08b77236269f12e12a3e110eaa5b393ef631ada0898709b95bf1a5"
  ```

  Tests: `digest matches the vector for document A`, `… for version 2`, `… for a changed
  citation`, `… for an empty list`, `… for a money value`, `digest ignores parameter order`
  (reversed `docA` gives the first vector), `digest of a money value whose fields arrive
  reordered is unchanged` (`{"currency":"TZS","amount":"10000000"}` canonicalised first through
  `CanonicalJson` gives the MONEY vector). Canonical document of vector A, for the implementer's
  reference:
  `{"effective_from":"2041-01-01","pack_code":"XA-R509-DIGEST","parameters":[{"key":"default_language","source_citation":"ADR 0060 W7","value":"en","value_type":"LANGUAGE"},…],"version_number":1}`.

  `JsonValuesTests`: text -> `"en"`; `true` -> `true`; `12` -> `12L`; `1.50` ->
  `BigDecimal("1.50")`; JSON null -> `null`; `["en","sw"]` -> `listOf("en","sw")`;
  `{"b":1,"a":2}` -> map whose `keys.toList() == listOf("a","b")`; `123456789012345678901234567890`
  -> `IllegalArgumentException` whose message does not contain `"1234"`; `citedValue` round-trips
  through `ConfigurationValues.normalise` without throwing (call it in the test).

  `PackVersionCurrentDateTests`: null business date -> UTC today; earlier -> UTC today; later ->
  the business date.

- [ ] **Step 2: Run them to see them fail**: `./gradlew test --tests
  '*PackVersionDigestTests' --tests '*JsonValuesTests' --tests '*PackVersionCurrentDateTests'`.
  Expected: compilation failure.

- [ ] **Step 3: Implement** per decisions H and O. `MessageDigest.getInstance("SHA-256")`,
  `HexFormat.of().formatHex(...)`. Build the document with `JsonNodeFactory.instance`; parse each
  `canonicalValueJson` with `CanonicalJson.parseOrNull` (`checkNotNull`, it was validated).

- [ ] **Step 4: Run them to see them pass** (same command). Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): digest, json values, current date"`

---

### Task 3: The FSM, the permission port, the audit and change-row writers, the ratchet

**Files:**
- Create: `regulatory/domain/RegulatoryPackVersionLifecycle.kt`,
  `regulatory/RegulatoryPermissionGuard.kt`,
  `iam/adapter/outbound/authorization/RegulatoryPermissionGuardAdapter.kt`,
  `regulatory/application/packs/PackVersionAudit.kt`, `PackVersionChangeRows.kt`
- Modify: `regulatory/package-info.java`, `iam/package-info.java`,
  `regulatory/domain/RegulatoryAuditActions.kt`, test `HighRiskOperationAuditCoverageTests.kt`
- Test: `regulatory/domain/RegulatoryPackVersionLifecycleTests.kt`,
  `iam/adapter/outbound/authorization/RegulatoryPermissionGuardAdapterIntegrationTests.kt`

**Interfaces:**
- Consumes: `TransitionDefinition`, `TransitionGraph`, `Transitionable`,
  `AuthorizationService.requirePermissionWithViews`, `lifecycleTransitionCommand`, `AuditService`,
  `ConfigurationChangeRecorder`, `ColumnChange`, `JsonValues` (Task 2).
- Produces:
  - `enum class RegulatoryPackVersionTransition` (decision A), `class
    RegulatoryPackVersionAggregate(val versionId: UUID, initialStatus)`, `object
    RegulatoryPackVersionLifecycle { val GRAPH: TransitionGraph<RegulatoryPackVersionStatus,
    RegulatoryPackVersionTransition, RegulatoryPackVersionAggregate> }` with exactly the eight
    edges of W1 (PROPOSE `DRAFT->DRAFT`, AMEND `DRAFT->DRAFT`, SUBMIT `DRAFT->PENDING_APPROVAL`,
    WITHDRAW `DRAFT->CANCELLED`, RETURN `PENDING_APPROVAL->DRAFT`, REJECT
    `PENDING_APPROVAL->REJECTED`, APPROVE `PENDING_APPROVAL->APPROVED`, SUPERSEDE
    `APPROVED->SUPERSEDED`)
  - `interface RegulatoryPermissionGuard { fun requirePlatformPermission(actorId: UUID,
    permissionCode: String) }` (throws `MissingPermissionException`)
  - `@Component class PackVersionAudit { fun transition(actorId: UUID, version:
    RegulatoryPackVersion, transition: RegulatoryPackVersionTransition, from:
    RegulatoryPackVersionStatus, metadata: Map<String, Any?>); fun denied(actorId: UUID, packId:
    UUID, versionId: UUID?, transition: RegulatoryPackVersionTransition, code: String) }`
    (`denied` through `recordIndependently`)
  - `@Component class PackVersionChangeRows { fun versionColumns(actorId: UUID, versionId: UUID,
    columns: List<ColumnChange>, approvedBy: UUID? = null); fun parameters(actorId: UUID,
    versionId: UUID, differences: List<ParameterDifference>, approvedBy: UUID? = null) }`
    (empty lists record nothing)
  - `RegulatoryAuditActions`: add `PACK_VERSION_AMEND`, `_SUBMIT`, `_WITHDRAW`, `_RETURN`,
    `_REJECT`, `_SUPERSEDE` (`"regulatory_pack_version.<name>"`)

- [ ] **Step 1: Write the failing tests**
  - `graph declares exactly the eight W1 edges` (each `requireDefinition(t).from/to`), `graph
    refuses submit from PENDING_APPROVAL`, `… approve from DRAFT`, `… any transition from
    REJECTED, CANCELLED or SUPERSEDED` (every transition × those sources ->
    `TransitionNotAllowedException`).
  - Adapter (in `withRequestContext`): an operator granted `regulatory_pack.propose` and its view
    passes; one granted `regulatory_pack.propose` *exactly* (no view) fails with
    `MissingPermissionException` naming `regulatory_pack.view`; one with nothing fails naming
    `regulatory_pack.propose`.
  - `HighRiskOperationAuditCoverageTests` edits: `lifecycleDerivedAuditActions()` adds
    `RegulatoryPackVersionTransition.entries` under prefix `"regulatory_pack_version."`;
    `pendingEnforcement = emptyMap()`; `MAXIMUM_PENDING_ENFORCEMENT = 0`; its KDoc says #509
    discharged both entries.

- [ ] **Step 2: Run to see them fail**: `./gradlew test --tests
  '*RegulatoryPackVersionLifecycleTests' --tests '*RegulatoryPermissionGuardAdapterIntegrationTests'
  --tests '*HighRiskOperationAuditCoverageTests'`. Expected: compilation failure.

- [ ] **Step 3: Implement.** Graph per the `GlAccountLifecycle` shape. Adapter `@Component`
  delegating to `requirePermissionWithViews(actorId, PlatformOrganisation.ID, code)`. Descriptors:
  regulatory `{"common::transitions", "common::application", "common::audit", "common::context",
  "common::persistence", "jooq"}`; iam adds `"regulatory"`. Audit per decision M (severity HIGH);
  change rows per decision O, organisation `PlatformOrganisation.ID`, module `"regulatory"`,
  entity type `RegulatoryPackVersion.AGGREGATE_TYPE`, table `"regulatory_pack_version"` or
  `"regulatory_parameter"`; ADDED/CHANGED/REMOVED -> `ColumnChange.added`/`modified`/`deleted`
  with `JsonValues.citedValue`.

- [ ] **Step 4: Run to see them pass** (same command plus `--tests '*ModulithArchitectureTest'`).
  Expected: PASS. The ratchet passes only once Task 4 adds a call site; until then
  `HighRiskOperationAuditCoverageTests` may fail on "no audit call site for
  regulatory_pack_version.propose": acceptable inside the stack, must be green at Task 4.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): pack version FSM, guard and audit"`

---

### Task 4: The shared runner and controls, and the proposal service

**Files:**
- Create: `regulatory/application/packs/PackVersionTransitions.kt`, `PackVersionControls.kt`,
  `PackVersionCommands.kt`, `PackVersionProposalService.kt`
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/application/packs/`
  `PackVersionProposalServiceIntegrationTests.kt` (market `XC`, 2043)

**Interfaces:**
- Consumes: Tasks 1-3; `RegulatoryParameterCatalog.checkVersion`, `RegulatoryParameterDiff`,
  `TransitionExecutor`, `Clock`.
- Produces:
  - Commands (all `data class`, actor first): `ProposePackVersionCommand(actorId, packId,
    effectiveFrom: LocalDate, changeSummary: String, parameters: List<ProposedParameter>)`,
    `AmendPackVersionCommand(actorId, versionId, parameters: List<ProposedParameter>)`,
    `SubmitPackVersionCommand(actorId, versionId)`, `WithdrawPackVersionCommand(actorId,
    versionId, reason: String)`, `ReturnPackVersionCommand(actorId, versionId, reason)`,
    `RejectPackVersionCommand(actorId, versionId, reason)`, `ApprovePackVersionCommand(actorId,
    versionId)`
  - `@Component class PackVersionControls { fun requirePermission(actorId: UUID, code: String);
    fun requirePerson(actorId: UUID, packId: UUID, versionId: UUID?, transition); fun
    requireAuthor(actorId, version, transition); fun requireChecker(actorId, version,
    transition); fun requireReason(reason: String): String; fun currentDate(marketCode: String):
    LocalDate; fun requireFuture(effectiveFrom: LocalDate, marketCode: String) }` (refusals audited
    per decision Q)
  - `@Component class PackVersionTransitions { fun lockLegal(versionId: UUID, transition):
    RegulatoryPackVersion; fun move(actorId: UUID, current: RegulatoryPackVersion, transition,
    change: RegulatoryPackVersionLifecycleChange, reason: String?, logMetadata: Map<String, Any?>,
    auditMetadata: Map<String, Any?>): RegulatoryPackVersion }` (`lockLegal`: 404 then 409
    `transition_not_allowed`; `move`: conditional update (null -> 409 `stale`,
    `PackVersionConstraintViolation` -> its 409), executor with `persist = { it }`, audit row)
  - `@Service class PackVersionProposalService { fun propose(command): RegulatoryPackVersion; fun
    amend(command): RegulatoryPackVersion; fun submit(command): RegulatoryPackVersion; fun
    withdraw(command): RegulatoryPackVersion }`, each `@Transactional`

- [ ] **Step 1: Write the failing tests** (a valid set is `CatalogueSamples.validVersion(
  "TIER3A")` for the class's own `TIER3A` pack, `XC`; an unknown class needs only the four
  identity keys):
  - `propose creates a DRAFT version 1 at revision 1 with its parameters, one PROPOSE log row,
    one audit row and change rows` — status, `versionNumber == 1`, `parameterRevision == 1`,
    `contentDigest == null`; log `transition_name == "PROPOSE"`, `status_from == status_to ==
    "DRAFT"`, metadata `parameterCount`; one `audit_event` with action
    `regulatory_pack_version.propose`, `organisation_id == PLATFORM`, severity `HIGH`; change
    rows: six version columns ADD and one parameter ADD per key under `PLATFORM`.
  - `propose numbers a second version after the first is approved` (first approved by fixture).
  - `propose refuses a retired pack` (409 `pack_retired`), `… an unknown pack` (404), `… while a
    version is open` (409 `pack_version_in_preparation`), `… effective_from today or earlier`
    (an `XC` tenant at business date 2043-06-01; `effective_from` 2043-06-01 -> 422
    `effective_from_not_future`; 2043-06-02 accepted), `… 101 parameters` (422
    `too_many_parameters`, before any catalogue code), `… a blank summary` and `… 2001 code
    points` (422 `change_summary_invalid`), `… a missing required key` (#506's code), `…
    effective_from on or before the latest approved start` (422 `starts_before_predecessor`).
  - `amend replaces the set at revision 2 and records only the difference` — one CHANGED key
    gives one `MODIFY` parameter row and one `parameter_revision` MODIFY; revision 1 rows remain.
  - `amend with an identical set writes nothing` — log, audit and change row counts unchanged.
  - `submit computes the digest and moves to PENDING_APPROVAL` — digest equals
    `PackVersionDigest.of` of the stored set; log metadata `contentDigest`; `status_reason`
    cleared.
  - `withdraw cancels a draft with its reason` — status `CANCELLED`, `status_reason` the reason,
    log `reason` the reason, audit metadata `reasonLength` and no reason text.
  - `amend, submit and withdraw by another proposer are refused and audited DENIED` (403
    `not_author`; a `DENIED` `audit_event` survives the rollback with `reason` the code).

- [ ] **Step 2: Run to see them fail**: `./gradlew test --tests
  '*PackVersionProposalServiceIntegrationTests'`. Expected: compilation failure.

- [ ] **Step 3: Implement** in decision C/D/E/F/G order: permission -> (lookup/lock) -> legal ->
  person -> author -> inputs -> catalogue -> dates -> write. `propose` locks the pack
  `FOR SHARE` (`lockForShare`), pre-checks `findOpenVersion`, numbers with `nextVersionNumber`.

- [ ] **Step 4: Run to see them pass**, plus `--tests '*HighRiskOperationAuditCoverageTests'`.
  Expected: PASS (the ratchet is now satisfied).

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): pack version proposal service"`

---

### Task 5: The decision service: return, reject, approve and supersede

**Files:**
- Create: `regulatory/application/packs/PackVersionDecisionService.kt`
- Test: `regulatory/application/packs/PackVersionDecisionServiceIntegrationTests.kt` (market `XD`,
  2044)

**Interfaces:**
- Consumes: Task 4's commands, controls and runner.
- Produces: `@Service class PackVersionDecisionService { fun returnToDraft(command:
  ReturnPackVersionCommand): RegulatoryPackVersion; fun reject(command): RegulatoryPackVersion;
  fun approve(command): RegulatoryPackVersion }`, each `@Transactional`. A private
  `supersede(actorId, predecessor, successor)` is the only way SUPERSEDE runs.

- [ ] **Step 1: Write the failing tests** (maker and checker are two platform operators):
  - `approve of a first version sets APPROVED, approver, open end and writes APPROVE rows` —
    `approvedBy == checker`, `effectiveTo == null`; log metadata `contentDigest` equal to the
    stored digest and `parameterRevision`, no `supersededVersionId`; audit `HIGH`; change rows
    one `status` MODIFY and one parameter ADD per key, each with `approved_by == checker`.
  - `approve of version 2 supersedes version 1 the day before` — v1 `SUPERSEDED`,
    `effectiveTo == v2.effectiveFrom.minusDays(1)`; v1 log SUPERSEDE metadata `supersededBy ==
    v2.id`; v2 APPROVE metadata `supersededVersionId == v1.id`; v2 parameter change rows are the
    diff against v1 only.
  - `three successive approvals leave contiguous non-overlapping windows` — for each adjacent
    pair `prev.effectiveTo!!.plusDays(1) == next.effectiveFrom`, last open.
  - `approve refuses the author` (403 `checker_is_author`, DENIED survives),
    `… the submitter` (fixture row with `submitted_by` a third operator; 403
    `checker_is_submitter`), `… a digest that no longer matches` (owner DSL rewrites
    `content_digest` to `DIGEST`; 409 `content_mismatch`, DENIED), `… an effective_from now in
    the past` (an `XD` tenant's business date moved past it; 422), `… a start not after the
    predecessor's` (fixture approved row with a later start; 422 `starts_before_predecessor`), `…
    a gap left by a closed predecessor` (fixture `APPROVED` with `effective_to` two days before;
    409 `not_contiguous`), `… a retired pack` (409).
  - `approve after a jsonb reorder of a money value succeeds` (Review Focus 3: a MONEY key stored
    by the service; assert the stored `value::text` differs from the canonical text, or skip that
    assertion if Postgres keeps it, and approve succeeds).
  - `return sends it back to DRAFT with the reason and clears submission` — `submittedBy`,
    `submittedAt`, `contentDigest` null, `statusReason` the reason; then amend, submit, approve
    succeeds and the new digest matches the new set (Review Focus 5).
  - `reject is terminal and keeps its reason` — `REJECTED`, then every transition is 409
    `transition_not_allowed`.
  - `two concurrent approvals of one version give one approval and a 409, never a 500` — a pack
    holds one open version (`uq_regulatory_pack_version_open`), so two checkers race the **same**
    pending version (with an approved predecessor) on two threads, each in its own
    `TransactionTemplate`, started together by a latch; the loser fails with `ConflictException`
    whose code is `transition_not_allowed` or `stale`; exactly one APPROVE and one SUPERSEDE log
    row exist (Review Focus 1). The `DATES_OVERLAP` translation itself is proved in Task 1.

- [ ] **Step 2: Run to see them fail**: `./gradlew test --tests
  '*PackVersionDecisionServiceIntegrationTests'`. Expected: compilation failure.

- [ ] **Step 3: Implement** in decision J's order. The catalogue input for approve is
  `parameterStore.findByRevision(version.id, version.parameterRevision)` mapped to
  `ProposedParameter`; the predecessor's parameters for the change diff are its own revision's.

- [ ] **Step 4: Run to see them pass.** Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): pack version decision service"`

---

### Task 6: The matrix, authorization, immutability, value-leak and write-path tests

**Files:**
- Test: `regulatory/application/packs/PackVersionLifecycleMatrixIntegrationTests.kt` (`XE`),
  `PackVersionAuthorizationIntegrationTests.kt` (`XF`),
  `PackVersionImmutabilityIntegrationTests.kt` (`XG`), `PackVersionChangeRowIntegrationTests.kt`
  (`XH`), `src/test/kotlin/com/finaxis/platform/regulatory/PackVersionWritePathRuleTests.kt`
  (ArchUnit over `ProductionClasses.all`)

**Interfaces:** Consumes everything above; produces nothing.

**The edge and refused-edge matrix** (one parameterised test per row group; each refused cell is
409 `regulatory.pack_version_transition_not_allowed`, version and log unchanged):

| From \ act | propose | amend | submit | withdraw | return | reject | approve | supersede* |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| (none) | DRAFT | 404 | 404 | 404 | 404 | 404 | 404 | n/a |
| DRAFT | 409 in_preparation | DRAFT | PENDING | CANCELLED | 409 | 409 | 409 | n/a |
| PENDING_APPROVAL | 409 in_preparation | 409 | 409 | 409 | DRAFT | REJECTED | APPROVED | n/a |
| APPROVED | new DRAFT v+1 | 409 | 409 | 409 | 409 | 409 | 409 | SUPERSEDED |
| SUPERSEDED | new DRAFT v+1 | 409 | 409 | 409 | 409 | 409 | 409 | never |
| REJECTED | new DRAFT v+1 | 409 | 409 | 409 | 409 | 409 | 409 | never |
| CANCELLED | new DRAFT v+1 | 409 | 409 | 409 | 409 | 409 | 409 | never |

\* supersede has no service entry; its row is proved by Task 5's approvals and by the
graph test. Every allowed cell asserts its log row (`transition_name`, `status_from`,
`status_to`), one audit row of `regulatory_pack_version.<act>` and at least one change row, all
filtered by the version id.

- [ ] **Step 1: Write the matrix test** (`XE`, 2045): states built through the services (or the
  fixture's `asStatus` for terminal states), every act in every row.

- [ ] **Step 2: Write the authorization tests** (`XF`, 2046), each asserting the version is
  unchanged and, for 403s raised before lookup, that an unknown id gives the same named 403:
  - every act without its permission -> `MissingPermissionException` naming the act's code
    (propose code for four acts, approve code for three); with the code but not
    `regulatory_pack.view` -> naming `regulatory_pack.view` (`grantPlatformPermissionsExactly`);
  - a holder of `regulatory_pack.propose` only cannot return, reject or approve; a holder of
    `regulatory_pack.approve` only cannot propose;
  - `SystemActor.ID` is refused 403 `system_actor` on propose and approve, audited `DENIED`;
  - a tenant-only `TENANT_ADMIN` of an ordinary tenant (no platform grant) is refused.

- [ ] **Step 3: Write the immutability tests** (`XG`, 2047), approved version built through the
  services:
  - through the services: amend, submit, withdraw, return, reject, approve of the approved
    version -> 409; a re-proposal creates version 2 and leaves version 1's rows byte-identical
    (compare `regulatory_parameter` rows and the version row before and after).
  - against the application role (the application `DSLContext`, not the owner), each in
    `assertFailsWith<DataAccessException>` with SQLSTATE `42501`: `UPDATE regulatory_parameter SET
    value = …`, `DELETE FROM regulatory_parameter`, `UPDATE regulatory_pack_version SET
    effective_from = …`, `… SET change_summary = …`, `… SET proposed_by = …`, `DELETE FROM
    regulatory_pack_version`, `UPDATE`/`DELETE` on `regulatory_pack_version_transition_log`.
  - **the Q1 residual, pinned** (inside a rolled-back transaction): the application role *can*
    `UPDATE regulatory_pack_version SET parameter_revision = 2, content_digest = <other>` and
    `INSERT` a revision-2 parameter of an approved version. Name: `the application role can still
    re-point an approved revision, which #510's digest detection must catch (ADR 0060 Q1, O1)`.
    The store guard (Task 1) refuses the same through the application.
  - the exclusion constraint as the app role: inserting an overlapping `APPROVED` row via raw
    `INSERT` -> `23P01`.

- [ ] **Step 4: Write the change-row and value-leak tests** (`XH`): a unique citation
  `"CITE-XH-<n>"` and value through propose, amend, submit, return, submit, approve; assert no
  `audit_event` row with `resource_id` = the version (or `metadata->>'packId'` = the pack) contains
  the citation, the value, the reason text or the digest in `metadata::text`/`reason`; no
  transition-log row's `metadata_jsonb::text` contains the citation or the value; every
  `configuration_change` row of the version has `organisation_id = PLATFORM`, module
  `regulatory`; a parameter row's parsed `new_value` equals `{"value_type": …, "value": …,
  "source_citation": "CITE-XH-<n>"}`. And one atomicity test: an approval that fails on the
  digest after superseding nothing leaves no APPROVE log, audit `SUCCESS` or change row
  (only the independent `DENIED` row).

- [ ] **Step 5: Write `PackVersionWritePathRuleTests`**: only `PackVersionTransitions`,
  `PackVersionProposalService` and `PackVersionDecisionService` call
  `RegulatoryPackVersionStore.updateLifecycle`, `RegulatoryPackVersionStore.insert` or
  `RegulatoryParameterStore.insertAll` (callers outside `..adapter..` and tests).

- [ ] **Step 6: Run all regulatory tests**: `./gradlew test --tests
  'com.finaxis.platform.regulatory.*' --tests '*HighRiskOperationAuditCoverageTests' --tests
  '*ModulithArchitectureTest' --tests '*ConfigurationChangeStoreAccessRuleTests'`.
  Expected: PASS.

- [ ] **Step 7: Commit** `git commit -m "wip(regulatory): pack version lifecycle test matrix"`

---

### Task 7: Documentation, quality gate and the single commit

**Files:**
- Modify: `CLAUDE.md` (the regulatory paragraph under "Implementation status": #509 built,
  application services only, routes with #513; the `V59` bullet's "#509 wires" phrasing),
  `docs/database/regulatory-erd.md` (new "As built (#509)" section: decisions A-Q in one line each,
  the error table, the change-row table, the Q1 residual and its pinning test),
  `docs/adr/0060-regulatory-packs-and-market-policy.md` (status line: E0.3 built; Q2 read over the
  market's tenants until #512),
  `docs/architecture/fsm-transitions.md` and `docs/architecture/lifecycle-fsm.md` (the pack-version
  graph, Mermaid from `RegulatoryPackVersionLifecycle.GRAPH.toMermaid()`),
  `docs/architecture/audit-logging.md` (the eight `regulatory_pack_version.*` actions, `HIGH`,
  no values), `docs/security/authorization-model.md` (the regulatory permission port and the
  per-act codes).

- [ ] **Step 1: Write the docs** (lines at most 100; no claim that routes exist).
- [ ] **Step 2: Warnings check**: `./gradlew compileKotlin compileTestKotlin --rerun-tasks
  --no-build-cache --warning-mode all` — expected: no `w:` lines, no deprecation output.
- [ ] **Step 3: Quality gate**: `docker ps` answers, then `./gradlew qualityGate` — expected:
  `BUILD SUCCESSFUL` (spotless, ktlint, detekt, checkstyle, PMD, SpotBugs, tests, both JaCoCo
  verifications, `bootJar`).
- [ ] **Step 4: Squash to one commit** over `769a5d9`:
  `git reset --soft 769a5d9 && git commit` with message
  `feat(regulatory): pack version lifecycle with platform maker-checker (#509)`, a body listing
  decisions A-Q in one line each and the open questions, then the two trailers.

---

## Open questions for the owner (with recommendations)

- **O1. The application role can still re-point an approved version's `parameter_revision` and
  `content_digest`, and insert parameters at a new revision.** Options: (a) accept Q1's design:
  the store refuses it, a test pins it, #510 detects it on load and daily; (b) a `V64` that splits
  the column grant by status (impossible in a grant) or adds a trigger (ADR 0024 bar).
  **Recommend (a)**; the issue's "cannot change through the application role" is met for values
  and citations (no `UPDATE`/`DELETE` on `regulatory_parameter`) and detected for the pointer.
- **O2. Current date over the market's tenants, not the bound tenants.** Bindings come with #512.
  **Recommend** the superset now (stricter, never laxer), and #512 narrows the port's query.
- **O3. Submit by the author only.** Alternative: any `regulatory_pack.propose` holder. **Recommend
  author only** (as GL accounts and manual journals); it keeps the submitter refusal reachable only
  for seeded rows.
- **O4. Approval change rows show the difference against the predecessor**, not the version's
  own amendments (those were recorded at each amend). **Recommend** as planned.
- **O5. Withdraw only from `DRAFT`** (W1). **Recommend** as W1; a pending version is returned first.
- **O6. Every regulatory audit row `HIGH`.** Alternative: the default policy (approve and reject
  `MEDIUM`, others `INFO`). **Recommend `HIGH`**: a pack change moves every bound tenant's rules.
- **O7. No read service until #513.** **Recommend** as planned; #513 adds `@GatedRead` reads with
  its routes.
