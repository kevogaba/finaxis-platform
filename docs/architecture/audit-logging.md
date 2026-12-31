# Audit Logging

> **Architecture overview.** This document covers *what* to audit and how the pieces fit together.
> For the implementation reference — redaction mechanics, the `AuditService` API, and the query
> service — see [audit logging](../security/audit-logging.md).

Audit trails are for security-sensitive and business-critical actions. They are not a replacement
for access logs, metrics, traces, or event logs.

## What To Audit

Audit these actions when they are implemented:

- admin changes;
- role, permission, membership, and scope changes;
- critical state transitions;
- manual overrides;
- security-sensitive actions;
- rate-limit policy changes;
- critical configuration changes.

Do not persist every normal successful `GET` request as an audit event. Two reads audit. One
is the audit CSV export (`GET /api/v1/tenant/audit-events/export`, #167): it is a bulk
extraction of the log itself, so each request writes one `audit.export` row (see
[Audit export](#audit-export-167) and [ADR 0039](../adr/0039-global-search-and-audit-export.md)).
The other is a member search by identifier (#537), which asks who holds a national ID or phone
number: one `member.identifier_search` row (see [Member register](#member-register-532)).
The policy is unchanged for every other read: a search, a page or a single event writes nothing.

## Event Shape

The common audit foundation records:

- actor type and actor ID;
- tenant/organisation ID and branch ID;
- the subject user ID: the user the event is about, never the actor by default (see
  "The subject user" below);
- action, and the event type derived from it (`event_type` is the action itself, the domain
  event name such as `organisation.activate`; it no longer repeats the resource type);
- resource type and resource ID (stored as `entity_type`/`entity_id`; the ID only when it is a
  UUID);
- outcome and severity;
- reason/comment;
- before/after state summaries;
- metadata (including source module, command name, and external system reference);
- request/correlation ID;
- source IP and user agent;
- timestamp.

Redaction is enforced structurally, not by convention: `AuditService.record(...)` redacts
metadata, before, and after before an event reaches its repository. Do not store passwords,
bearer tokens, session cookies, API keys, raw authorization headers, or sensitive PII in audit
metadata regardless — see [audit logging](../security/audit-logging.md) for the full redaction
policy, the seven `AuditService` methods, and the query service.

### One row per transition (#186, ADR 0031)

A user or membership transition writes one audit row, the lifecycle FSM's row. It is keyed by the
aggregate the transition acts on: `USER_ACCOUNT` with the account id for a user, `MEMBERSHIP` with
the membership id for a membership. Its action is `<aggregate>.<transition>` (for example
`user_account.suspend`, `membership.suspend`, `membership.revoke_pending`) and it carries the
from-state and to-state. An application service never repeats that row. It may add a companion
row under its own action name, only for a fact the FSM row cannot carry (a checker marker, an
approval intent, cascade counts); ADR 0031 Decision 1 lists them.

A membership revoke also writes `membership.assignments_revoked` (`MEMBERSHIP`, the membership id),
after the FSM row. It carries `userId`, `branchAssignmentsRevoked` and `roleAssignmentsRevoked` in
`metadata_jsonb`, the number of assignments the revoke ended.

These rows are about a user or a membership, so `branch_id` is null on each of them (see "Reading
the log" for the branch rule). Rows written before this release keep the older shape and are not
rewritten; ADR 0031 lists the old and new keys for every consumer that must switch.

### The subject user (#186)

An event about a user names that user in `subject_user_id`. The writer sets it from the typed
`AuditCommand.subjectUserId`, never from metadata. The column is nullable and has no foreign key,
because an audit row outlives the user it names (`V29`; its partial index is `V30`). The user is
an identity Keycloak owns and `user_account` mirrors, so the column is a plain reference to
`user_account.id`, indexed only where it is not `NULL` (owner ruling). The subject
query returns the events the writers name as being about one user, one row per transition
(ADR 0031). It is not a complete history of a user; the exclusion below and "Subject and actor"
say where it stops.

**Known exclusion (pre-existing, a follow-up).** The roles that `user.invite` grants to the
invitee are written through the store (`store.assignRole`) and write no audit row. The
`user.invite` row (subject = the invitee) records the membership id only, not the role ids
granted, so those grants appear in no subject query. The invitee's branch assignments are
audited (`branch.assign_user`, subject = the invitee). Auditing the invitation's role grants as
`user.assign_role` rows is a follow-up change, not part of this one.

The rule:

- **The subject is the user the event is about, and never the actor by default.** When an
  administrator assigns a role, the row's actor is the administrator and its subject is the
  assignee. A revocation names the user whose access it ends.
- **A user-account row names the account; a membership row names the member.** A membership row
  is keyed by the membership, but the member is its subject, so the member's history is one query
  on the subject.
- **An event about no user carries `NULL`.** That covers organisations, branches (their
  lifecycle, amendments and refusals), tenant settings, business dates, role definitions, and the
  accounting records (fiscal periods, GL accounts, posting rules, journals, reconciliations and
  balance rebuilds).
- **A subject that is not a UUID is stored as `NULL`**, like a non-UUID branch or entity id.

**The actor's external subject is the authenticated caller's.** It is stored only when the row's
user actor is that caller. A row written for another user in their request, as the maker's rows of
a chart-template approval are (#523), has a `NULL` subject, while its IP address, user agent and
request id are those of the request.

**Subject and actor are different questions.** The actor (`actor_user_id`, and
`actor_external_subject`, which the `actor_subject` search filter matches) answers "who did it".
The subject answers "who is it about". A user's own manual-journal activity (create, amend,
approve, reject) carries no subject, because each of those events is about a journal; it is found
by the actor filter, not by the subject query. `tenant.bootstrap_retry` is about the organisation,
so it carries no subject either. The administrator that bootstrap invites has their own
`user.invite` row, whose subject is that administrator.

The writers, by event family (the action names are the ones the writer records):

| Event family | Actions | Subject |
| --- | --- | --- |
| User account transitions (FSM, `USER_ACCOUNT`) | `user_account.submit`, `.start_idp_provisioning`, `.invite`, `.activate`, `.suspend`, `.reactivate`, `.start_deactivation`, `.complete_deactivation`, and their `DENIED` or `FAILURE` rows | the account (its id) |
| Membership transitions (FSM, `MEMBERSHIP`) | `membership.activate`, `.suspend`, `.reactivate`, `.revoke`, `.revoke_pending`, `.revoke_suspended`, and their `DENIED` or `FAILURE` rows | the member (the membership's user) |
| Membership revoke cascade | `membership.assignments_revoked` | the member |
| Invitation and approval | `user.invite`, `user.approve` | the invitee or approved user (the invite's role grants: see the exclusion) |
| Identity and invitation dispatch (success and failure) | `user.keycloak_provisioning`, `user.application_invite`, `user.welcome_email`, `user.keycloak_invitation_email` (failure only); of a job's failures only the first and the final one (`failureKind`, `retrying`) | the user the dispatch is for |
| First login | `user.first_login_activation` (and the `user_account.activate` row beside it) | the user |
| Branch assignment | `branch.assign_user`, `branch.revoke_user` | the target user, not the actor |
| Role assignment | `user.assign_role`, `user.revoke_role` | the target user, not the actor (not the roles `user.invite` grants: see the exclusion) |
| Deactivation cascade | `user.deactivation_assignment_revoked` | the deactivated user |
| Deprovisioning cascade | `organisation.deprovision_assignment_revoked` | the user whose assignment was revoked |
| Organisation, branch lifecycle, role definitions, tenant settings, business date, accounting, bootstrap | every other action | none (`NULL`) |

A deprovisioning revocation keeps the organisation as its resource, as before. Its row also names
the user whose assignment it ended, so that user's rows are found by the subject query.

Rows written before `V29` keep a `NULL` `subject_user_id`, and nothing is backfilled: a subject
recovered from metadata would be a guess, not evidence. A query by subject therefore finds only
the rows written from the release that contains `V29`. Older user rows are still found by their
older keys (`entity_id` for the account and membership rows, `metadata_jsonb.userId` for the
cascades, by SQL: no API filter reads metadata), and ADR 0031 lists the old shapes. The cut-over is
recorded in
[audit index migrations](../operations/audit-index-migrations.md). The `subject_user_id` search
filter answers that query on the tenant route and on both platform routes (see
[search filters](#search-filters-183)). A user's platform lifecycle rows (`user_account.suspend`,
`.reactivate`,
`.start_deactivation`, `.complete_deactivation`) are written under the PLATFORM organisation, so
the tenant log never holds them and the subject query finds them on the platform log only. The
onboarding rows (`user_account.submit`, `.start_idp_provisioning`, `.invite`, `.activate`) are
written under the tenant and are found by a tenant subject search.

## Accounting audit rows (#366)

This classifies what an accounting audit row may hold, against
[ADR 0007](../adr/0007-append-only-audit-log-and-redaction-policy.md).
ADR 0007's redaction masks values by **key name** (`token`, `email`, ...) and cannot recognise a
sentence: it never touches `reason`, and a narrative stored under an innocent key passes straight
through. For identity rows that is acceptable, because their text is names and codes an
administrator already sees. For the ledger it is not:

- `audit_event` is append-only and kept for at least 2,555 days
  ([ADR 0042](../adr/0042-audit-retention.md), `V36`; the retention job is `OFF` by default).
  Nothing writes it twice, so a narrative that lands in it **cannot be redacted later**.
- Every `audit.view` holder reads it, `reason` and `metadata_json` included (the platform detail
  route too, and `q` searches `reason`). `IAM_ADMIN` and `PLATFORM_SUPPORT` hold `audit.view` and no
  accounting permission, and the accounting model says platform staff must not read tenant
  financial data by default ([accounting authorization](../security/accounting-authorization.md)).
  Narratives routinely name counterparties and amounts.

**Rule: an accounting audit row holds identifiers, enumerations, dates, counts and lengths, and
nothing else.** In particular it never holds a narrative, a reason body, an external reference, an
amount, a before or after summary, or a provider's detail. The free text stays in the aggregate
that owns it, where accounting permissions gate the read: the manual-journal draft, the reversal
journal's narrative, the transition logs, the fiscal period's `status_reason` and
`control_account_reconciliation_run.resolution_reason`. The audit row's `entity_id` is the key that
reaches it. Where a typed field matters to an investigator, the row says only that it exists and how
long it is (`reasonLength`, `narrativeLength`, `externalReferenceLength`): a missing reason on a
`CRITICAL` row is still visible, and its text is not.

**Enforcement.** One class, `AccountingAuditCommands`, builds every accounting audit command. It has
no `reason`, `before` or `after` parameter, hard-codes the actor type and outcome, and rejects (with
`IllegalArgumentException`, at the writer's first run, since keys are code constants and never data)
a metadata key outside its allow-list, `AccountingAuditCommands.ALLOWED_FACT_KEYS`, and (#386) a
value that does not fit its key's shape, `AccountingAuditCommands.FACT_SHAPES` (the "Shape" column
below), naming the key and the shape and never the value. It also refuses an action that
`AccountingAuditActions.ALL` does not register: that object is the single source of accounting
action names, including the routine ones (`gl_account.create`, `.update`, `.submit`, `.reject`,
`posting_rule.reject`). `AccountingAuditFreeTextRuleTests` makes it the only door: no other
accounting class may construct an `AuditCommand` or call an `AuditService` convenience writer, and
no accounting class, the factory included, may call `AuditCommand.copy` (a copy could put back the
`reason`, `before` or `after` the factory omits). `AccountingAuditScan` is the behavioural half,
used by the manual-journal, reversal, period, chart, rule, reconciliation and rebuild suites: it
reads every accounting row of a tenant back and fails on a `reason`, a before or after summary, a
metadata key off the allow-list, a value off its key's shape, or any text a test fed into the
operation, in any column. The action families it reads are derived from `AccountingAuditActions`
(`AccountingAuditScanCoverageTests`), so a new action is scanned by default.
`AccountingAuditFreeTextIntegrationTests` additionally reads the rows as an `audit.view`-only user
with no accounting permission.

**The allow-list** (metadata keys, camelCase as the writers spell them, and the shape each value
must have; widening it, by a key or a looser shape, is a reviewed change to the class, to its
pinning test and to this table):

| Key | Holds | Shape (`FactShape`) |
| --- | --- | --- |
| `accountId`, `journalEntryId`, `reversalJournalEntryId`, `postingRuleId`, `parentAccountId`, `fiscalYearId`, `fiscalPeriodId`, `closeRequestId` | a UUID | `UUID`: canonical lower-case UUID text |
| `accountCode` | the chart code (`GlAccountCode`, a bounded pattern; tenant configuration, not a posting). The shape proves 1-32 characters of `A-Z a-z 0-9 . _ -` with no space; it does NOT prove the code is free of words (`RENT.PAYABLE` fits) | `ACCOUNT_CODE`: `chk_gl_account_code`'s `^[A-Za-z0-9._-]{1,32}$` |
| `entryNumber`, `reversalEntryNumber` | the system-generated gapless journal reference | `JOURNAL_NUMBER`: a positive whole number as text |
| `sourceModule` | the posting's source module | `SOURCE_MODULE`: `chk_posting_request_source_module`'s `^[a-z][a-z0-9_]{0,63}$` |
| `sourceReference` | the posting's idempotency key: a caller-supplied identifier, 1-200 characters, no control or format characters (see below). It is bounded by the column and is NOT proven to be free of words: a product module must never put a narrative in its idempotency key | `SOURCE_REFERENCE`: 1-200 code points, not blank, no ISO control or `Cf` format character; spaces allowed (`INV 2026/001`) |
| `status`, `from`, `to`, `toleranceSource`, `layout` | an enumeration name (`layout`: the fiscal-year layout a year was built from, `CALENDAR_MONTHS`, `FOUR_FOUR_FIVE`, `THIRTEEN_FOUR_WEEK` or `EXPLICIT`, #394) | `ENUMERATION_NAME`: `^[A-Z][A-Z0-9_]{0,63}$` |
| `periodEndOverridden` | a flag: a fiscal period was closed before its last day, on an explicit override (#363). Two values, so an enumeration; never an amount or a reason | `FLAG`: a boolean |
| `asOfDate`, `postingDate`, `businessDate`, `fromDate`, `builtForBusinessDate`, `effectiveFrom`, `startDate`, `endDate` | an ISO date | `ISO_DATE`: `yyyy-MM-dd`, a real date |
| `amendedFromRowVersion`, `lineCount`, `seriesRebuilt`, `versionNumber`, `periodCount`, `accountCount`, `periodNumber`, `linesConsidered`, `linesAdjusted`, `journalsPosted` | a count | `COUNT`: a whole number 0 to 2^31-1, or a string of 1-18 decimal digits (`seriesRebuilt` is stored as `"3"`) |
| `reasonLength`, `narrativeLength`, `externalReferenceLength`, `nameLength` | the length of typed text in characters, present only when the text was | `LENGTH`: as `COUNT` |
| `changedFields` | a list of field names from a closed vocabulary (`GlAccountField`: `CODE`, `NAME`, `DESCRIPTION`, `USAGE`, `PARENT`, `MANUAL_POSTING`, `CONTROL_CLASSIFICATION`, `CURRENCY`, `DESIGNATION`, `MONETARY`): which fields an amendment changed, never what they held (#368) | `ENUMERATION_NAMES`: a list of at most 64 enumeration names |
| `currencyCode` | the foreign currency of a reference rate or tolerance (#444), three capitals; a code, never a rate | `ENUMERATION_NAME` |
| `rateType` | `DAILY` or `CLOSING` (#444) | `ENUMERATION_NAME` |
| `rateDate` | the business date a reference rate is for (#444) | `ISO_DATE` |
| `requestedBy` | the user id of the person who asked for a fiscal period's close (#379), on the rows a second person's decision writes, so a row names both people without a join | `UUID` |
| `refusalCode` | a `DENIED` row only (#364): the stable error code the refused caller received (`accounting.gl_account_self_approval`, `forbidden`, ...), a code constant and never the detail sentence | `CODE`: lower-case words of `a-z0-9_` joined by dots, at most 100 characters |
| `permissionCode` | a `DENIED` row only (#364): the catalogue code a permission refusal lacked (`fiscal_period.lock`) | `CODE` |
| `operationClass` | a `DENIED` row only (#508, ADR 0060 W5): the class of act an authority-limit refusal judged, `JOURNAL_APPROVE` or `JOURNAL_REVERSE`. Never the amount, the limit or the currency it was judged against | `ENUMERATION_NAME` |

A null value fits every shape (a reversal with no explicit posting date writes `postingDate: null`).

**What each action carries today.**

| Action | Resource | Metadata |
| --- | --- | --- |
| `journal.create_manual` | `MANUAL_JOURNAL` | `narrativeLength`, `externalReferenceLength` |
| `journal.amend_manual` | `MANUAL_JOURNAL` | `narrativeLength`, `externalReferenceLength`, `amendedFromRowVersion`, `lineCount` |
| `journal.approve` | `MANUAL_JOURNAL` | `reasonLength`, `externalReferenceLength`, `journalEntryId`, `entryNumber` |
| `journal.reject` | `MANUAL_JOURNAL` | `reasonLength` |
| `journal.cancel_stranded` (`HIGH`; #390: an administrator cancelled a `DRAFT` whose maker can no longer act; the maker's own cancel writes only its transition-log row) | `MANUAL_JOURNAL` | `reasonLength` |
| `journal.reverse` | `JOURNAL_ENTRY` (the primary) | `reasonLength`, `reversalJournalEntryId`, `reversalEntryNumber`, `postingDate`, `journalsPosted` (#519, a group of more than one journal only) |
| `journal.reverse_replayed` (`HIGH`; #405: a reversal asked for by an actor other than the one who made it, answered with that reversal's receipt; the reverser's own retry writes nothing) | `JOURNAL_ENTRY` (the original) | `reasonLength`, `reversalJournalEntryId`, `reversalEntryNumber`, `postingDate` |
| `journal.post_prior_period` | `FISCAL_PERIOD` | `postingDate`, `businessDate`, `sourceModule`, `sourceReference` |
| `fiscal_period.open`, `.reopen`, `.lock` | `FISCAL_PERIOD` | `from`, `to`, `reasonLength` |
| `fiscal_period.close` | `FISCAL_PERIOD` | `from`, `to`, `reasonLength`, `periodEndOverridden`; an approved close request's approval adds `closeRequestId` and `requestedBy` (#379), and `reasonLength` is then the request's |
| `fiscal_period.close_request` (`HIGH`; #379, ADR 0048: a person asked for the period's close, for a second person to approve) | `FISCAL_PERIOD` | `closeRequestId`, `reasonLength`, `periodEndOverridden` (whether the request asks to close before the period's last day) |
| `fiscal_period.close_request_reject` (`HIGH`; #379) | `FISCAL_PERIOD` | `closeRequestId`, `requestedBy`, `reasonLength` |
| `fiscal_period.close_request_withdraw` (`MEDIUM`; #379: only the requester withdraws) | `FISCAL_PERIOD` | `closeRequestId` |
| `exchange_rate.propose` (`MEDIUM`; #444, ADR 0054: one row per rate of a batch) | `EXCHANGE_RATE` | `currencyCode`, `rateType`, `rateDate`, `status` |
| `exchange_rate.approve` (`HIGH`; #444: a second person approved the rate, superseding the one in force) | `EXCHANGE_RATE` | `currencyCode`, `rateType`, `rateDate`, `status`, `requestedBy` |
| `exchange_rate.reject` (`HIGH`; #444) | `EXCHANGE_RATE` | `currencyCode`, `rateType`, `rateDate`, `status`, `requestedBy`, `reasonLength` |
| `exchange_rate.revoke` (`HIGH`; ADR 0054: someone other than its approver took an approved rate out of force) | `EXCHANGE_RATE` | `currencyCode`, `rateType`, `rateDate`, `status`, `requestedBy`, `reasonLength` |
| `exchange_rate.withdraw` (`MEDIUM`; #444: only the proposer withdraws) | `EXCHANGE_RATE` | `currencyCode`, `rateType`, `rateDate`, `status` |
| `exchange_rate_tolerance.propose` (`HIGH`; #444) | `EXCHANGE_RATE_TOLERANCE` | `currencyCode` (absent for the tenant default), `status` |
| `exchange_rate_tolerance.approve` (`HIGH`; #444: replaces the approved row of its scope) | `EXCHANGE_RATE_TOLERANCE` | `currencyCode`, `status`, `requestedBy` |
| `exchange_rate_tolerance.reject` (`HIGH`; #444) | `EXCHANGE_RATE_TOLERANCE` | `currencyCode`, `status`, `requestedBy`, `reasonLength` |
| `exchange_rate_tolerance.withdraw` (`MEDIUM`; #444) | `EXCHANGE_RATE_TOLERANCE` | `currencyCode`, `status` |
| `balance_watch_threshold.propose` (`MEDIUM`; #449) | `BALANCE_WATCH_THRESHOLD` | `status` |
| `balance_watch_threshold.approve` (`MEDIUM`; #449: supersedes the one in force) | `BALANCE_WATCH_THRESHOLD` | `status`, `requestedBy` |
| `balance_watch_threshold.reject` (`MEDIUM`; #449) | `BALANCE_WATCH_THRESHOLD` | `status`, `requestedBy`, `reasonLength` |
| `balance_watch_threshold.withdraw` (`MEDIUM`; #449) | `BALANCE_WATCH_THRESHOLD` | `status` |
| `account_mapping.create` (`MEDIUM`; #518) | `ACCOUNT_MAPPING_SET` | `lineCount` |
| `account_mapping.amend` (`MEDIUM`; #518: the author's draft amendment) | `ACCOUNT_MAPPING_SET` | `lineCount` |
| `account_mapping.submit` (`MEDIUM`; #518) | `ACCOUNT_MAPPING_SET` | `status`, `lineCount` |
| `account_mapping.approve` (`HIGH`; #518: a second person approved the set) | `ACCOUNT_MAPPING_SET` | `status`, `lineCount`, `requestedBy` |
| `account_mapping.return` (`MEDIUM`; #518) | `ACCOUNT_MAPPING_SET` | `status`, `reasonLength` |
| `account_mapping.cancel` (`MEDIUM`; #518) | `ACCOUNT_MAPPING_SET` | `status`, `reasonLength` |
| `account_mapping.retire` (`HIGH`; #518: never by the approver) | `ACCOUNT_MAPPING_SET` | `status`, `reasonLength` |
| `appropriation.create`, `appropriation.amend` (`HIGH`; #524) | `SURPLUS_APPROPRIATION` | `status`, `postingDate`, `lineCount`, `narrativeLength` |
| `appropriation.submit` (`HIGH`; #524) | `SURPLUS_APPROPRIATION` | `status`, `postingDate`, `lineCount` |
| `appropriation.approve` (`CRITICAL`; #524: posts the journal) | `SURPLUS_APPROPRIATION` | `status`, `postingDate`, `lineCount`, `journalEntryId`, `reasonLength` |
| `appropriation.reject`, `appropriation.cancel` (`HIGH`; #524) | `SURPLUS_APPROPRIATION` | `status`, `postingDate`, `lineCount`, `reasonLength` |
| `appropriation.cancel_stranded` (`HIGH`; an administrator, break-glass) | `SURPLUS_APPROPRIATION` | `status`, `postingDate`, `lineCount`, `reasonLength` |
| `appropriation.reverse` (`CRITICAL`; #524) | `SURPLUS_APPROPRIATION` | `status`, `postingDate`, `lineCount`, `reversalJournalEntryId`, `reasonLength` |
| `opening_balance.create` (`HIGH`; #520) | `OPENING_BALANCE_BATCH` | `status`, `postingDate` |
| `opening_balance.amend` (`HIGH`; #520: the maker's draft date or description) | `OPENING_BALANCE_BATCH` | `status`, `postingDate` |
| `opening_balance.replace_lines` (`HIGH`; #520: by JSON or CSV) | `OPENING_BALANCE_BATCH` | `status`, `postingDate`, `lineCount` |
| `opening_balance.submit` (`HIGH`; #520) | `OPENING_BALANCE_BATCH` | `status`, `postingDate` |
| `opening_balance.approve` (`CRITICAL`; #520: the checker's approval posts the journals) | `OPENING_BALANCE_BATCH` | `status`, `postingDate`, `journalEntryId` (the primary journal), `journalsPosted`, `lineCount`, `reasonLength` |
| `opening_balance.reject` (`HIGH`; #520) | `OPENING_BALANCE_BATCH` | `status`, `postingDate`, `reasonLength` |
| `opening_balance.withdraw` (`HIGH`: the maker takes a waiting batch back) | `OPENING_BALANCE_BATCH` | `status`, `postingDate` |
| `opening_balance.cancel` (`HIGH`; #520: the maker's withdrawal) | `OPENING_BALANCE_BATCH` | `status`, `postingDate`, `reasonLength` |
| `opening_balance.cancel_stranded` (`HIGH`; #520: an administrator, break-glass) | `OPENING_BALANCE_BATCH` | `status`, `postingDate`, `reasonLength` |
| `opening_balance.reverse` (`CRITICAL`; #520: break-glass, before trading) | `OPENING_BALANCE_BATCH` | `status`, `postingDate`, `reversalJournalEntryId` (the primary reversal), `journalsPosted`, `reasonLength` |
| `exchange_rate_tolerance.retire` (`HIGH`; #444: the band is switched off) | `EXCHANGE_RATE_TOLERANCE` | `currencyCode`, `status`, `requestedBy`, `reasonLength` |
| `fx_revaluation.run` (`MEDIUM`; #445, ADR 0055: one row per run, written in the run's transaction, so a rolled-back run leaves none. The balances, the closing rate and every adjustment stay on `fx_revaluation_line`) | `FX_REVALUATION_RUN` | `fiscalPeriodId`, `endDate` (the revaluation date), `linesConsidered`, `linesAdjusted`, `journalsPosted` |
| `chart_template.adopt` (`MEDIUM`; #523) | `CHART_TEMPLATE_ADOPTION` | `status` |
| `chart_template.approve` (`HIGH`; #523: the approval creates the chart) | `CHART_TEMPLATE_ADOPTION` | `status`, `accountCount` |
| `chart_template.reject` (`MEDIUM`; #523) | `CHART_TEMPLATE_ADOPTION` | `status`, `reasonLength` |
| `chart_template.withdraw` (`MEDIUM`; #523) | `CHART_TEMPLATE_ADOPTION` | `status` |
| `fiscal_year.materialise` (`MEDIUM`; #394) | `FISCAL_YEAR` | `startDate`, `endDate`, `nameLength`, `periodCount`, `layout` |
| `fiscal_year.create` (`MEDIUM`; #394) | `FISCAL_YEAR` | `startDate`, `endDate`, `nameLength` |
| `fiscal_period.add` (`MEDIUM`; #394) | `FISCAL_PERIOD` (the new period) | `fiscalYearId`, `periodNumber`, `startDate`, `endDate`, `nameLength` |
| `gl_account.create` (`MEDIUM`; #368) | `GL_ACCOUNT` | `accountCode`, `status`, `nameLength`, `parentAccountId` (when placed) |
| `gl_account.update` (`HIGH` once the account has left `DRAFT`: an approved account's name is on every report and its rename has no checker; `MEDIUM` for a `DRAFT`; #368). **Not written for a no-op** (#395): an amendment whose `changedFields` would be empty, that is one that changes no `GlAccountField` (`CODE`, `NAME`, `DESCRIPTION`, `USAGE`, `PARENT`, `MANUAL_POSTING`, `CONTROL_CLASSIFICATION`, `CURRENCY`, `DESIGNATION`, `MONETARY`) against the stored account, is authorised and validated, then writes nothing (no row, no `row_version` bump) and records no row | `GL_ACCOUNT` | `accountCode` (after the change), `status`, `amendedFromRowVersion`, `changedFields`, `nameLength` (when the name changed), `parentAccountId` (when moved) |
| `gl_account.submit`, `.approve`, `.reject`, `.deactivate` | `GL_ACCOUNT` | `accountCode`, `status`, `reasonLength` |
| `gl_account.classify` (`HIGH` once the account has left `DRAFT`, `MEDIUM` for a `DRAFT`; #521). Not written when the set is unchanged; the changed lines are in `configuration_change` | `GL_ACCOUNT` | `accountCode`, `status` |
| `gl_account.cancel_stranded` (`HIGH`; #390: an administrator cancelled a `DRAFT` whose author can no longer act) | `GL_ACCOUNT` | `accountCode`, `status` (`CANCELLED`), `reasonLength` |
| `posting_rule.create`, `.create_version` | `POSTING_RULE` | none |
| `posting_rule.approve` | `POSTING_RULE` (the version) | `reasonLength`, `effectiveFrom`, `postingRuleId`, `versionNumber` |
| `posting_rule.retire`, `.cancel_version` | `POSTING_RULE` (the version) | `reasonLength` |
| `posting_rule.reject` (`DENIED` only, #389: a successful rejection is in the version's transition log) | `POSTING_RULE` (the version) | `refusalCode` |
| `reconciliation.resolve` | `CONTROL_ACCOUNT_RECONCILIATION_RUN` | `accountId`, `asOfDate`, `reasonLength` |
| `reconciliation.tolerance_match` (`HIGH`; actor type `USER`, or `SYSTEM` for a scheduled run) | `CONTROL_ACCOUNT_RECONCILIATION_RUN` | `accountId`, `asOfDate`, `toleranceSource` |
| `daily_balance.rebuild` | `GL_ACCOUNT_DAILY_BALANCE` (the account) | `fromDate`, `seriesRebuilt`, `builtForBusinessDate`, `reasonLength` |
| `accounting_report.export` (`MEDIUM`; ADR 0051 Q4: one per trial-balance CSV file produced; an over-cap refusal writes one `FAILURE` row of the same action with the actual `lineCount`; a permission or scope refusal writes none) | `TRIAL_BALANCE` (the fiscal period, or the organisation for a date window) | `fromDate`, `endDate`, `lineCount` (the rows exported, or on the `FAILURE` row the rows that exceeded the cap; never a cell). The row's branch is the exported branch, when one was named |
| any of the above, outcome `DENIED` (`HIGH`; #364) | as the attempted act | `refusalCode`, and `permissionCode` for a permission refusal, and `operationClass` for an authority-limit refusal (#508) |

**Refused attempts (#364).** A refused self-approval (GL approve and deactivate, period reopen and
lock, manual-journal approve, posting-rule approve and retire, reversal, reconciliation resolve, a
period close request's approval or rejection by its requester and its withdrawal by anyone else,
#379), a
refused break-glass attempt (reopen, lock, prior-period posting, a stranded draft's cancellation),
a missing reason on any act that requires one (below), and a system-actor attempt
at a person's act each write one `DENIED` row, built by `AccountingAuditCommands.denied` and written
through `AuditService.recordIndependently` before the refusal is raised, so the rollback the refusal
causes does not take it. Its action is the attempted act's own, so a search for an action finds its
refusals beside its successes; its actor type is `SYSTEM` for a sentinel. The write is best effort:
an actor with no `user_account` row cannot be recorded, and an exhausted pool cannot open its
transaction; neither may replace the caller's refusal with a 500, and each is logged at `ERROR` with
the exception's class name and the refusal code only.

A missing reason is audited on every act that requires one (#389,
`AccountingControls.requireReason`): period close, reopen and lock, a period close request and its
rejection (#379), GL account reject and
deactivation, manual-journal create and amend (a blank title or narrative) and reject, posting-rule
version reject, cancel and retire, reversal, reconciliation resolve and the daily-balance rebuild. A
refused manual-journal draft names no resource (`entity_id` is null), because the draft was never
created, but carries the branch it was for (ADR 0031); `posting_rule.reject` appears only as a
`DENIED` row, since a successful rejection is recorded in the version's transition log.

**Decisions worth knowing.**

- **Lengths, not hashes.** An unsalted hash of a short reason is a confirmation oracle: anyone who
  can guess "Duplicate deposit" can check it against the row. A length reveals nothing and still
  proves a reason was given.
- **A close's trial-balance proof is not audited either, for the same reason** (#363). The totals
  the close proved (debits, credits, accounts moved) are amounts, which the allow-list forbids, so
  they are recorded on the `CLOSE` row of `fiscal_period_transition_log` (`metadata_jsonb`, key
  `closeProof`), the period's own history, which accounting permissions gate. The audit row names
  the period and carries the one fact that fits the rule, `periodEndOverridden`. A reopen reads
  what was reported through `FiscalCalendarQueryService.closeEvidence` (`fiscal_period.view`).
- **Creating a fiscal year or a period writes no audit row** (known gap, SEC-16 of the #369
  review). `fiscal_period.open` (HIGH) names the `FUTURE` to `OPEN` transition of a period, not
  its creation: `FiscalCalendarService.materialiseYear`, `createYear` and `addPeriod` check the
  code and record `created_by` and `created_at` on the row and nothing else. A creation row would
  carry only identifiers, dates and counts, so it fits the allow-list; it is deferred to a change
  that also adds the action to `HighRiskOperationAuditCoverageTests`.
- **A reconciliation's difference is not audited.** It is an amount, and the run row (which
  `reconciliation.view` reads) carries it; the audit row names the run through `entity_id`. A run is
  audited only when a configured tolerance, and not equality, made it `MATCHED`
  (`reconciliation.tolerance_match`, #362): the one way a non-zero difference becomes a passing
  verdict. It carries the run, the account, the date and the tolerance's source, never an amount.
  `AccountingAuditCommands.system` builds the scheduled sweep's version, attributed to the system
  actor, under the same allow-list.
- **The daily-balance rebuild's reason lives on its evidence row** (#387). It is still required (a
  blank one is refused with `accounting.daily_balance_rebuild_reason_required` and recorded
  `DENIED`, before the tenant's build lock is taken; one over 500 characters is refused with
  `accounting.daily_balance_rebuild_reason_too_long`, also recorded `DENIED`) and the audit row
  carries its length. An
  account or branch the tenant does not have is refused next, still before the lock and unaudited
  (`accounting.gl_account_not_found`, `accounting.branch_not_in_organisation`): a malformed
  target, not a missing control. The text goes to `gl_account_daily_balance_rebuild` (`V43`),
  written in the rebuild's transaction with the actor, the account, the branch scope, `fromDate`
  and the counts, append-only to the application role, and read back by
  `DailyBalanceRebuildHistoryService.list` under `reconciliation.view`, never through
  `audit.view`.
- **A manual-journal amendment's replaced content lives on its revision row** (#387). The
  `journal.amend_manual` row names the row version it replaced (`amendedFromRowVersion`) and the
  lengths; the version itself (title, narrative, external reference, branch, dates and lines) is
  appended to `manual_journal_revision` (`V43`) in the amendment's transaction, before the draft is
  overwritten, and read back by `ManualJournalService.revisions` under `journal.view`. An
  investigator joins the two on `replaced_row_version`.
- **`sourceReference`** is the posting's idempotency key (`posting_request.source_reference`), which
  lets an auditor group the prior-period rows by posting. It is a caller-supplied identifier,
  1-200 characters with no control or format characters, admitted with spaces because the posting
  contract admits them (`INV 2026/001`). It is bounded by the column and is NOT proven to be free
  of words: a product module must never put a narrative or personal data in its idempotency key; a
  module that does breaks that contract, and this shape cannot catch it. Validating the key at the
  posting entry point is a contract change left to #398. The posting column's own CHECK trims only
  ASCII spaces, so a key made of other control or format characters is admitted by the contract
  and refused by this shape; no current writer produces one, and #398 decides whether the posting
  entry point validates the key.
- **The prior-period row has no `reason`.** It used to carry a constant sentence; the action name
  already says what happened, and a factory without a `reason` parameter is the stronger guarantee.
- **Provider detail never reached `audit_event`**; it is stored on the run row. It is bounded and
  checked there instead: see
  [`subledger_detail_jsonb`](../database/accounting-erd.md#subledger_detail_jsonb-what-a-provider-may-put-in-it-366).
- **Rows written by earlier builds keep their free text, permanently.** The rule was introduced on
  the assumption that the platform is greenfield with no live data (the owner's decision on #366:
  an assumption, not a checked fact). Any environment that ran an earlier build may hold accounting
  audit rows with a `reason`, or a `metadata_json` `externalReference` or `difference`. They cannot
  be edited (ADR 0007), and they never age out: every accounting writer records `MEDIUM`, `HIGH` or
  `CRITICAL`, while the retention job deletes only rows that are `INFO` **and** `SUCCESS`
  ([ADR 0042](../adr/0042-audit-retention.md)). **Operator step:** assess every environment that
  ran an earlier build (accounting-action rows with `reason IS NOT NULL`, or those metadata keys),
  and decide whether a controlled one-off data fix is warranted. This is why the rule is enforced
  at the write rather than at the read.

## Configuration change log (#504)

A configuration write has two records with two jobs. `audit_event` holds the **fact**: who did
what, to which entity, with what outcome, and no value. The configuration change log
(`configuration_change`, ADR 0060 D9) holds the **values**: one row per changed column with its old
and new value, written in the transaction of the write it records through
`ConfigurationChangeRecorder` (`common::audit`, `MANDATORY`). A value never goes to `audit_event`
through that path, and the change log never stores a reason.

- Read it with `GET /api/v1/tenant/configuration-changes`, under `config_change.view` (`MEDIUM`,
  administrators only). A reader sees the masked form of a catalogue-sensitive value
  (`***REDACTED***`, `value_masked`), never the raw one.
- An adopter keeps its existing audit row. Tenant settings still write their sensitivity-redacted
  values into `settings.update`; stripping them is a follow-up (ERD "Writing a change row",
  decision A).
- The table is append-only for the application role (`SELECT, INSERT`); there is no retention job.
- The encoding, masking and the one-row-per-column rule are in `docs/database/regulatory-erd.md`
  ("Writing a change row (#504)").

## Severity policy (#184)

A writer that knows the severity of its event passes it (`AuditCommand.severity`; accounting does
for its own actions). A writer that names none gets `AuditSeverityPolicy.resolve(action, outcome)`,
so lifecycle and IAM rows are classified in one place instead of all staying `INFO`:

| Outcome | Action | Severity |
| --- | --- | --- |
| `FAILURE` | any | `HIGH`: what the caller asked for broke (a bootstrap retry, an FSM transition that errored) |
| `DENIED` | any | `MEDIUM`: a rule refused it (an FSM guard, a maker-checker refusal) |
| `DENIED` | `api.access_denied` | `HIGH`: the authorization refusal itself, below |
| `SUCCESS` | verb `suspend*`, `close*`, `lock`, `deactivate`, `start_deactivation`, `complete_deactivation`, `deprovision`, `*_deprovisioning`, `revoke*`, `assign_permission`, `remove_permission`, `*_revoked`, `self_approve`, `archive` | `HIGH`: access is removed or ended, or authority is granted |
| `SUCCESS` | verb `approve`, `activate`, `reactivate`, `unlock`, `reject`, `return_for_changes`, `invite`, `assign_role`, `assign_branch`, `assign_user` | `MEDIUM`: access is decided or granted |
| `SUCCESS` | anything else (reads, edits, drafts, submissions, selections) | `INFO` |

The verb is the part of the action after the last `.`. An explicit severity always wins: the
maker-checker switch and platform-organisation refusals stay `HIGH`, and accounting keeps its own.
Rows written before this policy keep the `INFO` they were stored with.

## Denied access (#184)

An authenticated caller's `403` writes one `api.access_denied` row, `DENIED` / `HIGH`, through
`recordSecurityEvent` (`DeniedAccessAuditor`). It is written from the three places that answer
`403`: the application's `ForbiddenOperationException` (`MissingPermissionException` included),
method security's `AccessDeniedException`, and the filter chain's access-denied handler.

- **Content.** The actor, the tenant, the request id and client address (from the request
  context), `reason` = the problem code, and metadata `method`, `route` (the matched pattern such
  as `/api/v1/memberships/{id}`, never the raw path, which can carry ids), `permission` (the
  first missing code, when the refusal names one) and `tenant_context=none` when there was none.
  Never a header, a token, a query string or a body.
- **Tenancy.** A denial with no tenant context is recorded under the platform organisation
  explicitly, instead of through the repository's warned fallback (#157), and says so in metadata.
- **Not twice.** A refusal that already writes its own durable `DENIED` row
  (`lifecycle.approver_is_*`, and the self-access refusals `lifecycle.self_*` of ADR 0043) is not
  written again. An unauthenticated request is a `401` and is
  not audited here; neither is the active-organisation filter's own `403` for a tenant the
  caller does not belong to, which runs before the request context exists.
- **Before a context exists.** A JWT-only caller choosing an organisation has no request context
  yet; the selection service's refusal carries the user it is about
  (`ForbiddenOperationException.actorUserId`), so that `403` is audited too, under the platform
  organisation with `tenant_context=none`.
- **Flood bound.** A caller (actor and tenant) is limited to `finaxis.audit.denied-access.capacity`
  rows per `refill-period` (default 10 per minute) through the same distributed Bucket4j bucket as
  request rate limiting, so a hostile client collects `403`s without filling the log; the request
  rate limiter bounds the requests themselves. A skipped row is logged at `DEBUG` only. The
  capacity and refill period are validated when bound (a non-positive value fails the start). With
  `finaxis.rate-limit.enabled=false` there is no bucket, so every denial is written and a startup
  `WARN` says so, whatever image runs; see `rate-limiting.md`, "The `enabled` switch". No
  per-instance fallback is used, and the rows can be turned off with
  `finaxis.audit.denied-access.enabled=false`.
- **Never changes the answer.** A failed write or an unavailable bucket is a message-free `WARN`;
  the `403` is returned as it would have been. Set `finaxis.audit.denied-access.enabled=false` to
  turn the rows off.
- **Platform audit routes.** A tenant admin refused on `/api/v1/platform/audit-events` or a
  platform tenant route is written under the caller's own tenant (reason
  `platform_context_required`), so the row shows in that tenant's log, and a platform
  operator finds it there with `outcome=DENIED`; a refusal with no tenant context lands in the
  platform log. `PlatformAuditSupportReadIntegrationTests` covers this, and `PLATFORM_SUPPORT`
  reading both logs, which writes no row of its own.

## Failed background jobs

`background_job.rerun` (`HIGH`, under the `PLATFORM` organisation) records each re-run that happened:
the job's id as the entity, the operator's reason, and the metadata `requeued`, a count. When all of
a kind ran there is no entity id, and the metadata `kind` names the kind. A refused
re-run changes nothing and writes no such row.

`background_job.rerun_requested` (`HIGH`) comes before it, in its own transaction, with the same
fields except the count. JobRunr saves each job on a connection of its own, so a call that fails
part-way cannot take back the jobs it already queued: a request with no `background_job.rerun` after
it was refused, or failed and may have queued some jobs.

## Tenant data keys (#505)

The tenant data-key operations write these audit actions through the common audit service
(`TenantDataKeyAuditActions`):

- `tenant_data_key.rotate` (`HIGH`, a person): metadata `keyVersion` and `previousKeyVersion`.
- `tenant_data_key.destroy` (`HIGH`, a person): metadata `keyVersion`.
- `tenant_data_key.kek_rewrap` (`HIGH`, a person, under the `PLATFORM` organisation): metadata
  `rewrapped` and `remaining`.
- `tenant_data_key.rekey` (the system actor, severity chosen by the audit severity policy): counts
  only, written when a re-key of a retired version completes for a tenant.
- `tenant_data_key.view` with `outcome=DENIED`: a key-version read refused because the target is
  the `PLATFORM` organisation. A successful read writes no row.

Each row carries the operator's reason as free text. The reason is kept on purpose: it is the
evidence of why a key was rotated or destroyed, and the accounting rule that keeps free text off
audit rows (#366) is not applied here. Operators must not write secrets or personal data as a
reason. No row holds key material, wrapped or unwrapped, and the creation of an initial key writes
no audit row.

## Business calendar (#507)

The business calendar writes these audit actions through the common audit service
(`BusinessCalendarAuditActions`), each at severity `MEDIUM`:

- `business_calendar.closure_propose`, `business_calendar.closure_approve`,
  `business_calendar.closure_reject`, `business_calendar.closure_withdraw` and
  `business_calendar.closure_cancel` (resource type `BUSINESS_CALENDAR_CLOSURE`). Metadata is
  `scope` (`TENANT` or `BRANCH`) and `status` (the status the closure leaves), plus `reasonLength`
  on a propose, a reject and a cancel. The row carries the closure's branch when it has one.
- `market_holiday.create`, `market_holiday.rename` and `market_holiday.cancel` (resource type
  `MARKET_PUBLIC_HOLIDAY`, written under the `PLATFORM` organisation). Metadata is `marketCode` and
  `status`.
- A refused second-person act (self-decision, or a withdrawal by anyone but the proposer) is a
  `DENIED` row with the refusal code as its reason, at severity `HIGH`, written through
  `AuditService.recordIndependently` so the caller's rollback cannot remove it.

An audit row holds no value and no free text: no date, holiday name, source citation or reason.
Only the length of a reason is recorded. The values are kept in the configuration change log
(`configuration_change`, "Configuration change log (#504)" above), in the transaction of the act:
a proposal and a holiday's creation write `ADD` rows, and each later act writes `MODIFY` rows for
the columns it changed. The closure's columns are `branch_id` (only when set), `closure_date` and
`status`, plus `approved_by` on an approval; the holiday's are `market_code`, `holiday_date`,
`name`, `source_citation` and `status`. A reason is never written to the change log either.

## Authority limits (#508)

The authority limit lifecycle writes one `HIGH` row per successful act through the common audit
service (`AuthorityLimitAudit`, resource type `AUTHORITY_LIMIT`, the resource being the limit):

- `authority_limit.propose`, `authority_limit.approve`, `authority_limit.reject` and
  `authority_limit.withdraw`. Metadata is `status`, `subjectType` (`ROLE` or `USER`) and
  `operationClass` (`JOURNAL_APPROVE` or `JOURNAL_REVERSE`), plus `supersededLimitId` on an
  approval that superseded a predecessor, and `reasonLength` on a rejection. The typed
  `subjectUserId` (V29) is the user of a `USER` limit and null for a role limit.

A row holds no value: no amount, currency, date or reason text. The values are kept in the
configuration change log, in the transaction of the act: `ADD` on a proposal, `MODIFY` of `status`
on each later act, and on a supersession `MODIFY` of the predecessor's `effective_to` and `status`,
with `approved_by` on every row an approval writes.

A refused act (the self rule, a self decision, or a withdrawal by anyone but the proposer) is a
`DENIED` row at severity `HIGH`, with the refusal code as its reason (for example
`iam.authority_limit_self_requires_assign_self`), written through `AuditService.recordIndependently`
so the caller's rollback cannot remove it. A refused accounting act is recorded under its own action
(`journal.approve` or `journal.reverse`) with the `operationClass` fact named in the accounting
allow-list above; it never carries the amount or the limit.

## Member register (#532)

`MemberAuditCommands` is the only builder of a member audit command (`MemberAuditFreeTextRuleTests`):
no `reason`, `before` or `after`, and metadata keys limited to `memberType`, `status`,
`homeBranchId`, `previousHomeBranchId`, `rowVersion`, `identifierCount`, `identifierId`,
`identifierType`, `verificationSource`, `verificationOutcome`, `hitCount`, `relatedPartyCount`,
`employmentCount`, `proposal`, `signatoryCount`, `mandateRule`, `changeId`, `changeSections`,
`changeStatus`, `documentCount`, `reusedPaymentReferenceCount`, `reviewId`, `reviewStatus`, `dueOn`,
`selfApproved` and `refusalCode`, with the data-request and reason-length keys below (ADR 0062 P11).
Resource
type `MEMBER`, resource id the member, `branch_id` the home branch.

- `member.submit`, `member.complete_verification`, `member.return`, `member.reject`,
  `member.approve` and `member.withdraw` (#543), one row per accepted act; return, reject and
  withdraw add `reasonLength`, never the reason. A duplicate identity number at submission and a
  second-person act by the captor or a submitter are `DENIED` rows with the refusal code. With
  the act's switch off (#550), their act is accepted, `HIGH` with `selfApproved`, as is their
  admission or identifier verification. The
  change log records `member.status`; the transition log records the by-law version at submission.
- `member.admit` (#543), one row per accepted admission, without the member number; the captor's
  or a submitter's is a `DENIED` row. When a fee was posted and other members' proofs of payment
  hold the same reference, `reusedPaymentReferenceCount` (#544), never the reference or a member.
  The change log records `member.status`, `member.admitted_on` and `member.member_number`
  (masked); the transition log records the by-law version and the journal.
- `member.kyc_review_submit`, `_withdraw`, `_approve` and `_return` (#546), one row per accepted
  act with `reviewId`, `reviewStatus` and `dueOn`; approval adds `outcomeCode`, a return adds
  `reasonLength`, never the reason. A refused second-person act, or a withdrawal by anyone but the
  submitter, is a `DENIED` row. With the KYC-reviews switch off (#550), the submitter's own
  approval or return carries `selfApproved` and is `HIGH`. The review that admission or an approval opens has no row of its own.
- `member.status_request`, `_withdraw`, `_reject` and `_approve` (#547), one row per accepted act
  with `requestId`, `requestKind` and `outcomeCode`; a request and a rejection add `reasonLength`.
  A decision by the requester, allowed with the tenant's switch off, carries `selfApproved` and is
  `HIGH`; refused, it is a `DENIED` row, as a withdrawal by anyone else is.
- `member.exit_request`, `member.exit_resolution`, `member.exit_withdraw` (the act that returns the
  member), `member.exit_withdraw_request`, `_withdraw_reject` and `_withdraw_cancel` (#547b), one
  row per accepted act with `requestId` (the exit), `requestKind` and `outcomeCode`; a withdrawal
  adds `reasonLength`. A self-decision is `HIGH` with `selfApproved`, or a `DENIED` row. An
  evidence file is a `member.document_upload` row.
- `member.exit_complete` (#547c), one row per completion with `requestId`, `requestKind` and
  `outcomeCode`. A completion by a maker, allowed with the tenant's switch off, carries
  `selfApproved` and is `HIGH`; refused, it is a `DENIED` row. Each acknowledgement it cancels has
  its own row.
- `member.capture` and `member.amend`, one row per successful act; `previousHomeBranchId` only when
  the home branch moved.
- `member.identifiers_replace` (#537), one row per accepted replacement, with `identifierCount`
  and no identifier type or value.
- `member.identifier_search` (#537), one row per search by identifier, written independently, with
  `identifierType` and `hitCount`, no resource id and no `branch_id`, never the value or its index.
  It is written when nothing matches too. A name or number search writes nothing.
- `member.identifier_verify` (#538), one row per recorded check, with the identifier's id and type,
  the source and the outcome. A check by the captor or a submitter, or a number that does not
  match, is a `DENIED` row with the refusal code, never the number; the mismatch row also holds
  the identifier's id and type.
- `member.related_parties_replace` (#539), one row per accepted replacement, with
  `relatedPartyCount` and no name, contact or share. A second person's is a `DENIED` row.
- `member.signatories_replace` (#541), one row per accepted replacement, with `signatoryCount` and
  `mandateRule`, and no signatory or role. The change log records `member_signatory` rows (entity
  `MEMBER_SIGNATORY`, the role masked) and a changed `member.mandate_rule`.
- `member.document_upload`, `member.document_update` and `member.document_remove` (#543), one row
  per accepted act with `documentId` and `documentType`, never a file, reference or date. A second
  person's is a `DENIED` row. The change log records `member_document` rows (entity
  `MEMBER_DOCUMENT`) with the expiry date and payment reference masked.
- `member.change_approve` (#545), one row per approval with the change facts and the counts of what
  was written (`identifierCount`, `relatedPartyCount`, `employmentCount`, `signatoryCount`,
  `documentCount`). A refused second person, a mistyped number (with `identifierType`), a number
  another member holds and a payroll number already registered are `DENIED` rows. A verification
  the approval records also writes its `member.identifier_verify` row. With the member-changes
  switch off (#550), a proposer's own approval or rejection carries `selfApproved` and is `HIGH`,
  as do the verifications it records.
- `member.change_propose`, `member.change_withdraw` and `member.change_reject` (#545), one row per
  accepted act with `changeId`, `changeSections` and `changeStatus`, never a value or reason;
  `member.change_document_upload` and `member.change_document_remove` add `documentId` and
  `documentType`. A second person's refusal is a `DENIED` row, and so is a proposal refused as
  `member.change_empty` (the member and the section names; it can answer a guessed masked value,
  so it is written though the request rolls back). Opening a proposed file is a
  `member.document_view` row with `changeId`.
- `member.document_view` (#543), one row per opening of a document other than a photo or
  signature, written independently before the bytes leave; if it cannot be written the read fails.
- A second person's replacement is a `DENIED` `member.identifiers_replace` row; a second person's
  amendment is a `DENIED` `member.amend` row at severity `HIGH` with
  `refusalCode` `member.not_author`, written through `AuditService.recordIndependently`.

The changed values go to the configuration change log (module `member`, entity types `MEMBER` and
`MEMBER_ADDRESS`, `MEMBER_IDENTIFIER` for an identifier row added or superseded, and
`MEMBER_RELATED_PARTY` for a related party added or ended) in the same transaction, with every
personal column masked, `display_name` and identifier values included.

- `member.employments_replace` (#540), one row per accepted replacement, with `employmentCount`
  only; a second person's replacement or a duplicate payroll number is a `DENIED` row.

The employer register (#540) uses the same builder with resource type `EMPLOYER` and the facts
`status`, `rowVersion`, `proposal` and `refusalCode`, at severity `HIGH`: `employer.create`,
`employer.change`, `employer.deactivate`, `employer.reactivate`, `employer.approve`,
`employer.reject` and `employer.withdraw`, a `DENIED` `employer.approve` or `employer.reject` row
for a self-decision, and a `DENIED` `employer.withdraw` row for anyone but the proposer.
With `require_maker_checker_for_employers` off (#550), a proposer's own approval or rejection is
accepted and adds `selfApproved`.
No row holds a name, code or reason.

By-laws (#534) use the same builder with resource type `BYLAW_POLICY_VERSION` and the facts
`versionNumber`, `status`, `effectiveFrom`, `effectiveTo` and `refusalCode`, at severity `HIGH`:
`bylaw.propose`, `bylaw.approve`, `bylaw.reject` and `bylaw.withdraw`, one row per successful act,
and one `DENIED` row for a self-decision or a withdrawal by another person, written independently.
With `require_maker_checker_for_bylaws` off (#550), a proposer's own approval or rejection is
accepted and adds `selfApproved`.
The rejection reason stays on the version. The change log records one `ADD` per value with the
start and status, then `MODIFY` rows for each later act (entity type `BYLAW_POLICY_VERSION`,
`approved_by` on an approval and its supersession).

A message template change (#536) records `notification_template.manage` (resource
`NOTIFICATION_TEMPLATE`, severity `HIGH`) with the facts `eventCode`, `channel`, `language`,
`active` and `rowVersion`, never the text. The text is in the configuration change log (module
`notifications`, table `notification_template`).

A change of a platform default template records `notification_default_template.manage` in the
platform organisation (same resource, no text), with its changed columns in the change log under
that organisation.

## Payment configuration (#568)

`PaymentAuditCommands` is the only builder of a payments audit row
(`PaymentAuditFreeTextRuleTests`): no amount, no account number, no reason and no typed text.

- `file_profile.create` and `file_profile.retire`, resource type `FILE_PROFILE`, with `kind`,
  `format` and `status`.
- `settlement_account.propose`, `.update`, `.approve`, `.reject`, `.withdraw` and `.close`, resource
  type `SETTLEMENT_ACCOUNT`, severity `HIGH`, on the account's branch, with `kind`, `glAccountId`
  and `status`. An approval by the proposer carries `selfApproved` (ADR 0066). A refused
  self-decision, or a withdrawal by another person, is one `DENIED` row with `refusalCode`, written
  independently.

The values go to the change log (module `payments`), the account number masked. A rejection's reason
stays on the account.

## Tills and cash transfers (#570)

Through `PaymentAuditCommands`, on the till's branch, with no amount, count or reason:

- `till.create`, `.update` and `.close`, resource type `TILL`, with `kind` and `status`; the values
  go to the change log (module `payments`), never the balance.
- `till_session.open`, `.count`, `.resume`, `.close` and `.reopen`, resource type `TILL_SESSION`,
  with `tillId`, `businessDate`, `status` and `varianceStatus`, the holder being the subject user. A
  reopening is `HIGH`, and one refused to the holder is a `DENIED` row.
- `till_session.approve_variance` (#574), `HIGH`, with the same facts and the `journalEntryId`. An
  approval by the holder carries `selfApproved` (ADR 0066); one refused to them is a `DENIED` row.
- `till_opening.post` and `till_opening.reverse` (#574), `HIGH`, resource type
  `OPENING_BALANCE_BATCH` and no branch, with `tillCount` only.
- `cash_transfer.request`, `.approve`, `.reject`, `.withdraw`, `.cancel` and `.receive`, resource type
  `CASH_TRANSFER`, severity `HIGH`, on the source's branch, with both till ids, `status` and the
  `journalEntryId` once received. An approval by the requester carries `selfApproved` (ADR 0066). A
  self-decision, a withdrawal by another person and an amount above the approver's authority limit
  are `DENIED` rows with `refusalCode`, written independently; the last names neither the amount nor
  the limit.

## Statements (#571)

`statement.import`, resource type `STATEMENT_IMPORT`, on the settlement account's branch, through
`PaymentAuditCommands`: `settlementAccountId`, `fileProfileId`, `periodFrom` and `periodTo`, never a
line, a balance or a count. What the reading made of the file is the import's own status, not an
audit row.

## Payouts (#572)

`PayoutAuditCommands` builds every row: no amount, no account or phone number, no name and no reason.

- `member_payout_account.propose`, `.open`, `.approve`, `.reject`, `.withdraw` and `.end`, resource
  type `MEMBER_PAYOUT_ACCOUNT`, severity `HIGH`, on the member's home branch, with `memberId`,
  `channel` and `status`. `.open` is the reading of a proposal in full.
- `payout.choose_channel`, `.cancel`, `.confirm` and `.fail`, resource type `PAYOUT`, on the payout's
  branch, with `memberId`, `sourceModule`, `channel`, `status`, the `payoutBatchId` and, for a
  failure, the `failureCode`. Cancelling and failing are `HIGH`, because a product takes money back.
- `payout_batch.prepare`, `.approve`, `.reject`, `.withdraw`, `.export`, `.download` and `.settle`,
  resource type `PAYOUT_BATCH`, severity `HIGH`, with `settlementAccountId`, `payoutCount` and
  `status`. Every download of the file has its row.

An approval by the proposer carries `selfApproved` (ADR 0066). A refused self-decision, or a
withdrawal by another person, is a `DENIED` row with `refusalCode`, written independently. The job
that posts a batch writes no audit row: each posting is a journal in the approver's name.

## Receipts and held money (#573)

`ReceiptAuditCommands` builds every row on the receipt's branch: no amount, no reference, nothing the
payer typed and no reason.

- `receipt.record`, resource type `RECEIPT`, for money received and for held money applied (`channel`
  `INTERNAL`), with `channel`, `status`, `splitBy`, `partCount`, `memberId` and
  `settlementAccountId`.
- `receipt.request_reversal`, `.approve_reversal`, `.reject_reversal` and `.withdraw_reversal`,
  resource type `RECEIPT_REVERSAL`, severity `HIGH`, with the same facts, `receiptId` and
  `reversalStatus`. An approval by the person who asked carries `selfApproved` (ADR 0066), and a
  refused decision is a `DENIED` row with `refusalCode`, written independently.
- `held_money.pay_out`, resource type `PAYOUT`, with the facts of a payout.

A repeat that answers with the first receipt writes no row.

## Check-off (#575)

`checkoff_cycle.open`, `checkoff_cycle.request_schedule` and `checkoff_cycle.download`, resource
type `CHECKOFF_CYCLE`, built by `PaymentAuditCommands`, with `employerId`, `period`, `status` and,
once asked for, `scheduleRun`, `fileProfileId` and `lineCount`: no amount, name or payroll number.
The job that builds a schedule writes no row: the request did.

## Treasury transfers (#576)

`treasury_transfer.request`, `.approve`, `.reject`, `.withdraw`, `.send`, `.receive` and `.cancel`,
resource type `TREASURY_TRANSFER`, severity `HIGH`, built by `TreasuryAuditCommands` with the status,
the ends, the expected day and the journals: no amount, reference or reason. An approval by the
requester carries `selfApproved`, and a refused decision is a `DENIED` row with `refusalCode`,
written independently.

## Suspense (#577)

`suspense.request_resolution`, `.approve_resolution`, `.reject_resolution` and
`.withdraw_resolution`, severity `HIGH`, built by `SuspenseAuditCommands`: no amount, reason or
refund reference. An approval by the requester carries `selfApproved`, and a refused decision is a
`DENIED` row with `refusalCode`, written independently. The daily escalation writes no row: the item
keeps the day.

## Tellers (#578)

Cash taken is `receipt.record` and cash paid `payout.pay_cash`, both `HIGH`. A refusal above the
teller's limit is a `DENIED` row of the same action on the `TILL_SESSION`, with the operation, the
member and `refusalCode`. The requests are `teller_approval.request`, `.approve`, `.reject`,
`.withdraw` and `.use`, resource type `TELLER_APPROVAL`, severity `HIGH`, built by
`TellerAuditCommands`: no amount, no limit and no reason. An approval by the requester carries
`selfApproved`.

## Reconciliation exceptions (#579)

`reconciliation_exception.resolve`, resource type `RECONCILIATION_EXCEPTION`, severity `HIGH`, is
built by `ReconciliationAuditCommands`: the reason, the account, the ids of the line, the record and
the journal, and the resolution; no amount and no note. `independenceWaived` marks a settlement by
somebody who had a part in the money, and a refusal of one is a `DENIED` row with `refusalCode`.
`statement.request_matching` records that a person had a statement matched again. The matching
itself records the receipts it makes (`receipt.record`), in the uploader's name.

## Cheques (#580)

`ChequeAuditCommands` builds the row of each act on a cheque, resource type `CHEQUE`: the direction,
the status, and the ids of the bank account and of the receipt or payout. No amount, no number and
nothing about the drawer. A bounced or cancelled cheque is `HIGH`, any other act `INFO`. The receipt
or payout it belongs to keeps its own rows.

## Employers' payments for deductions (#581)

`checkoff_remittance.upload`, `.submit`, `.approve`, `.reject`, `.withdraw` and `.resume`, resource
type `CHECKOFF_REMITTANCE`, built by `RemittanceAuditCommands` with the ids of the cycle and the
payment, the status and counts: no amount, reason, name or payroll number. An approval by who
submitted it carries `selfApproved`, and a refused decision is a `DENIED` row with `refusalCode`,
written independently. `checkoff_cycle.close` ends the month. Each member's credit is a
`receipt.record` row in the name of who approved the payment, or who submitted an exact one.

## The end of the day (#582)

`business_date.override_request`, `.override_approve`, `.override_reject` and `.override_withdraw`,
resource type `BUSINESS_DATE_OVERRIDE`, all `HIGH`, built by `EndOfDayRecorder` with the business
date, the codes of the failed checks, the status and `selfApproved`: never a reason. A refused
decision, and a day ended by who authorised its override (under the action of that act), is a
`DENIED` row written independently. `day_end.carry_forward` names what stays open and the day, not
why.

## Deposit and savings products (#587)

`DepositAuditCommands` is the only builder of a deposits audit row (`DepositAuditFreeTextRuleTests`):
no amount, no rate, no reason and no typed text.

- `deposit_product.create`, resource type `DEPOSIT_PRODUCT`, with the facts `family` and
  `productType`.
- `deposit_product.propose`, `.approve`, `.reject` and `.withdraw`, resource type
  `DEPOSIT_PRODUCT_VERSION`, severity `HIGH`, with `family`, `depositProductId`, `versionNumber`,
  `status` and `effectiveFrom`, and `selfApproved` where the proposer approved. A self-decision or a
  withdrawal by another person is one `DENIED` row with `refusalCode`, written independently.

The terms go to the change log (module `deposits`, entity types `deposit_product` and
`deposit_product_version`), as a share product's do. A rejection's reason stays on the version.

## Deposit and savings accounts (#588)

- `deposit_account.open`, `.change`, `.interest_route` and `.contribution_plan`, resource type
  `DEPOSIT_ACCOUNT`, with `family`, `memberId` and `depositProductId`, and for a plan its
  `effectiveFrom`. The account's name, the child and the amounts are not facts.
- `deposit_account_request.create`, `.approve`, `.reject` and `.withdraw`, resource type
  `DEPOSIT_ACCOUNT_REQUEST`, severity `HIGH`, with `depositAccountId`, `kind` and `status`, and
  `selfApproved` where the person who asked approved. A self-decision or a withdrawal by another
  person is one `DENIED` row with `refusalCode`, written independently. A request about a legal hold
  names it (`depositHoldId`), never the order or its amount.
- `deposit_hold.place`, `.lower` and `.release` (#590), for a pledge, resource type
  `DEPOSIT_ACCOUNT`, with `depositHoldId` and `holdKind`, in the lender's name; never the amount or
  the obligation. A legal hold's record is its request's.
- `deposit_opening.state`, `.post` and `.reverse` (#591), resource type `OPENING_BALANCE_BATCH` and no
  branch, one row for each `family`: what accounts held was stated for a draft batch, with
  `lineCount`; its approval opened them, or its reversal took the money back, with `accounts` and
  `valueDate`.
- `deposit_movement.credit`, `.reverse` and `.transfer` (one row for each account), resource type
  `DEPOSIT_MOVEMENT`, severity `HIGH`, with
  `family`, `depositAccountId`, `memberId`, `movementType`, `valueDate` and `journalEntryId`, and
  `signedBy`, the member ids of the signatories, where some had to sign; never the amount.

## Lending set-up (#606, #605)

`LendingAuditCommands` is the only builder of a lending audit row (`LendingAuditFreeTextRuleTests`):
no amount, no reason and no typed text. Every row is `HIGH`, with `status`, and `selfApproved` where
the proposer approved. A self-decision or a withdrawal by another person is one `DENIED` row with
`refusalCode`, written independently.

- `loan_policy.propose`, `.approve`, `.reject` and `.withdraw`, resource type
  `LOAN_APPROVAL_POLICY`, with `policyCode`, `versionNumber`, `effectiveFrom` and `stageCount`.
- `loan_insider.propose`, `.approve`, `.reject`, `.withdraw`, `.end_propose`, `.end_approve` and
  `.end_cancel`, resource type `LOAN_INSIDER`, with `memberId`, `capacity`, `effectiveFrom`,
  `loginUserId` and `endsOn`. Whose relative the member is, and how, is not a fact.
- `core_capital.propose`, `.approve`, `.reject` and `.withdraw`, resource type
  `CORE_CAPITAL_FIGURE`, with `asOf`.
- `loan_product.create`, resource type `LOAN_PRODUCT`, with `productCode` and `currencyCode`, and
  `loan_product.propose`, `.approve`, `.reject` and `.withdraw`, resource type
  `LOAN_PRODUCT_VERSION`, with `productId`, `versionNumber`, `effectiveFrom` and `chargeCount`.

Products, policies and core capital figures also go to the change log (module `lending`). The insider register
does not: it is personal data about members, and the change log is never erased.

## Share products (#553)

`ShareAuditCommands` is the only builder of a shares audit row (`ShareAuditFreeTextRuleTests`): no
amount, no reason and no typed text.

- `share_product.create`, resource type `SHARE_PRODUCT`, with the fact `shareClass`.
- `share_product.propose`, `share_product.approve`, `share_product.reject` and
  `share_product.withdraw`, resource type `SHARE_PRODUCT_VERSION`, severity `HIGH`, with
  `shareProductId`, `versionNumber`, `status`, `effectiveFrom` and `effectiveTo`. A self-decision or
  a withdrawal by another person is one `DENIED` row with `refusalCode`, written independently.

The terms go to the change log (module `shares`, the same two entity types): one `ADD` per column,
then `MODIFY` rows for each decision, with `approved_by` on an approval and its supersession. A
rejection's reason stays on the version.

## Share movements (#554)

Every row is `HIGH`, names the account's branch and holds identifiers, dates and enumerations only:
never an amount, a source reference or a reason. A payment writes the same row whether an officer or
another module took it (#555).

- `share_movement.contribute` and `share_movement.reverse`, resource type `SHARE_MOVEMENT`, with
  `shareAccountId`, `memberId`, `movementType`, `valueDate` and `journalEntryId`. The journal has
  its own accounting rows.
- `share_reversal.request`, `share_reversal.approve`, `share_reversal.reject` and
  `share_reversal.withdraw`, resource type `SHARE_REVERSAL`, with `shareMovementId`,
  `shareAccountId` and `status`. An approval by the person who asked carries `selfApproved` (ADR
  0064 S19). A refused self-decision, or a withdrawal by another person, is one `DENIED` row with
  `refusalCode`, written independently.
- `share_movement.transfer` (#556), one row for each of a transfer's two movements, as above.
- `share_transfer.request`, `share_transfer.approve`, `share_transfer.reject` and
  `share_transfer.withdraw`, resource type `SHARE_TRANSFER`, in the shape of the reversal's rows.
  The committee's minute is on the transfer, never in an audit row.
- `share_opening.state`, `share_opening.post` and `share_opening.reverse` (#557), resource type
  `OPENING_BALANCE_BATCH` and no branch: what members had paid was stated for a draft batch, with
  `lineCount`; its approval opened the shares, or its reversal took them back, with `accounts` and
  `valueDate`.
- `share_movement.offset` (#558), one row for each part of a loan an offset pays, as above.
- `share_offset.request`, `share_offset.approve`, `share_offset.reject` and
  `share_offset.withdraw`, resource type `SHARE_OFFSET`, in the same shape with the offset's kind.
  The loan's reference and the officers are on the offset, never in an audit row.
- `dividend.declare`, `dividend.set_rates`, `dividend.recompute` and `dividend.cancel` (#559),
  resource type `DIVIDEND_DECLARATION`: the appropriation's id, the status and the run asked for,
  never a rate or an amount. The background computation writes no audit row.
- `dividend.attach_evidence`, `dividend.submit`, `dividend.withdraw`, `dividend.return`,
  `dividend.approve` and `dividend.reverse` (#562), in the same shape. A refused decision is a
  `DENIED` row with the refusal's code. An approval of one's own dividend, possible only while the
  tenant's switch is off, is `HIGH` with `selfApproved`. The reasons and the regulator's reference
  stay on the declaration. The posting job writes no audit row; its journals name the approver.
- `dividend.pay_out` (#564), in the same shape, when a payout is asked for. What it turns into
  shares writes `share_movement.reinvest`, as any movement.
- `share_account.set_payout_route` (#564), resource type `SHARE_ACCOUNT`: the member's id and the
  route, `BYLAW_DEFAULT` for none.
- `share_account.close` (#561), resource type `SHARE_ACCOUNT`, one for each empty account that a
  completed exit closes: the member's id and the exit's.

## Regulatory pack versions (#509)

Every act of a regulatory pack version writes one `HIGH` row through the common audit service
(`PackVersionAudit`), in the act's transaction. The action is
`regulatory_pack_version.<transition>`, the resource type is `REGULATORY_PACK_VERSION` and the
resource is the version (for a supersession, the predecessor). The organisation is the `PLATFORM`
organisation:

- `regulatory_pack_version.propose`, `.amend`, `.submit`, `.withdraw`, `.return`, `.reject`,
  `.approve` and `.supersede`, one per transition of the pack-version graph (ADR 0060 W1).

A row's metadata is one of the fixed keys below, each a number or an identifier:

- `packId`, on every row;
- `versionNumber` (propose); `parameterRevision` (amend, submit, approve); `parameterCount`
  (propose, amend, submit);
- `reasonLength` (withdraw only: the reason's length, never its text);
- `supersededVersionId` (approve, when it supersedes a predecessor) and `supersededBy` (supersede).

A refusal is a `DENIED` row at severity `HIGH`, written through `AuditService.recordIndependently`
so the caller's rollback cannot remove it. Its `reason` is the stable refusal code
(`regulatory.pack_version_system_actor`, `regulatory.pack_version_not_author`,
`regulatory.pack_version_checker_is_author`, `regulatory.pack_version_checker_is_submitter` or
`regulatory.pack_version_content_mismatch`), and its metadata is `packId` alone. Refusals of an
input (a reason, a summary, a size or a date) and of state (a retired pack, a stale version) are
not audited; see the refusal table in `docs/database/regulatory-erd.md` ("Errors").

No row holds a value, a citation, a reason, a content digest or a change summary. The reason and the
digest live in the version's own row and its transition log; the values of an approved change live
in the configuration change log (`configuration_change`, under the `PLATFORM` organisation).

Content-check findings and resolution refusals (#510) are telemetry, never `audit_event` rows: they
are meters and one `ERROR` log line (`docs/operations/regulatory-content-check.md`).

## Regulatory bindings (#512)

Every act of a tenant's regulatory binding writes one `HIGH` row through the common audit service,
in the act's transaction, under the **tenant's** organisation (the binding is tenant configuration).
The resource type is `ORGANISATION_REGULATORY_BINDING` and the resource is the binding:

- `regulatory_binding.request`, `.withdraw`, `.approve` and `.reject`. `withdraw` is written only by
  a tenant draft's pack change, never by a change request (a pending change is rejected, not
  withdrawn).

A row's metadata is one of these fixed keys, none of them free text:

- `bindingId`, `packId`, `packCode` and `origin` (`TENANT_DRAFT` or `CHANGE_REQUEST`), on every row;
- `effectiveFrom` (`dd-MM-yyyy`, approval only) and `predecessorBindingId` (approval, when it ended
  the binding in force);
- `reasonLength` (rejection only): the reason's length, never its text.

A refusal is a `DENIED` row at severity `HIGH`, written through `AuditService.recordIndependently`
so the caller's rollback cannot remove it. Its `reason` is the stable code (a `regulatory.binding_*`
constant of `RegulatoryBindingErrors`, such as `regulatory.binding_checker_is_requester` or
`regulatory.binding_system_actor`), and its `resource_id` is the binding when there is one. It
carries no pack code and no text, because a pack code can be caller input. A refusal of an unknown
tenant, or of the platform organisation, writes no row, because an audit row needs an existing
tenant.

Configuration change rows (`configuration_change`, module `regulatory`, table
`organisation_regulatory_binding`) hold the columns that changed and never the reason; see
`docs/database/regulatory-erd.md` ("As built (#512)").

## First platform administrators (#719)

The start-up setting of `docs/security/production-hardening.md` writes `HIGH` rows under the
`PLATFORM` organisation, actor type `SYSTEM`, resource and subject the user:

- `platform_administrator.provision_first`: an account and its platform grant were created;
- `platform_administrator.withdraw_unclaimed`: a grant nobody had signed in to was withdrawn. The
  membership's own `membership.revoke` row is written too.

Metadata is `membershipId`, `roleAssignmentId`, `source` (`startup_setting`) and `issuer`. A refused
subject that the application already knows is a `DENIED`
`platform_administrator.provision_first` row with reason `SUBJECT_ALREADY_KNOWN`, written through
`AuditService.recordIndependently`. No row holds a subject, email, username or name.

## Current Adapter

`AuditService` writes to an `AuditEventRepository` port. `JooqAuditEventRepository` is the durable
adapter, backed by the append-only `audit_event` table; the logging-only repository in
`AuditConfiguration` is a `@ConditionalOnMissingBean` fallback used only if no durable adapter is
registered. Domain modules call the application-level audit service directly — that is the only
mechanism; there is no annotation-driven alternative.

### Retention (#255)

Audit rows are also a **control input**, not only evidence. The maker-checker amender rules read
them: branch approval refuses anyone with a successful `branch.update` event on the branch
(`lifecycle.approver_is_branch_modifier`, ADR 0028), and approving or rejecting a pending tenant
refuses anyone with a successful `organisation.amend_draft` event on it
(`lifecycle.approver_is_tenant_modifier`, #221). A purged amendment row makes its amender eligible
again, so the rule fails open.

- **The retention job keeps them** (#278, [ADR 0042](../adr/0042-audit-retention.md)): it never
  deletes a `branch.update` event of a branch in `DRAFT`, `PENDING_APPROVAL` or `SUSPENDED`, nor an
  `organisation.amend_draft` event of a tenant in `DRAFT`, `PENDING_APPROVAL` or `PROVISIONING`,
  the states from which an approval, and so the amender rule, can still come.
  `AuditRetentionIntegrationTests` proves the amender is still refused after a purge.
- **Moving the amender fact into a dedicated table** the rules read instead (a durable column or
  table on `branch` and `organisation`) stays the long-term alternative, and would let those rows
  age out like any other.

### The retention job (#278)

`audit_retention_days` (platform-only, at least 2555 days, unset keeps everything) is applied by
the recurring JobRunr job `audit-retention` (`AuditRetentionJob`, daily at 02:30 UTC by default,
`finaxis.audit.retention.schedule`), which runs `AuditRetention`. ADR 0042 amends ADR 0007: this is
the one path that deletes from `audit_event` (`JooqAuditRetentionStore.deleteBatch`, held to that by
`AuditRetentionDeletePathTests`), and nothing updates a row. For each tenant that stores a period,
it deletes the rows that are **all** of:

- the tenant's own, and older than `now - max(audit_retention_days, 2555)` days: a value stored
  below the floor (possible before the floor existed, or by hand) keeps the floor and logs a
  `WARN`;
- `INFO` in severity and `SUCCESS` in outcome: every `DENIED` and `FAILURE` row, and every `LOW`,
  `MEDIUM`, `HIGH` and `CRITICAL` one, is kept;
- not an amendment the maker-checker rules still read (above).

It deletes in batches (`batch-size`, default 500; at most `max-batches-per-run` per tenant, default
20; the next run carries on), each batch one statement leading `idx_audit_event_organisation_time`
in a transaction of its own (`AuditRetentionBatch`), which bounds its lock wait (`lock-timeout`,
default 5 s), takes the tenant's retention advisory lock (`pg_try_advisory_xact_lock`, so two runs
never delete side by side), reads the tenant's period again under the lock every writer of
`audit_retention_days` takes (so a period raised or removed since the run listed the tenant is the
one that applies), deletes, and writes that batch's `audit.retention_purge` row: actor `SYSTEM`,
severity `HIGH` (so the job never deletes its own record), the cutoff and the number deleted in its
metadata. The rows and their record therefore commit together or not at all. When more tenants
store a period than `max-organisations-per-run` (default 500), each UTC day's run takes the next
window of them in organisation-id order. A failure stops only that tenant for this run and is
logged without its message.

**Operator switch.** `finaxis.audit.retention.mode` is `OFF` by default (nothing is read or
deleted); `DRY_RUN` counts what each tenant would lose and logs it; `ON` deletes. A delete cannot be
undone except from a backup, so run `DRY_RUN` in production first. A purged row is gone from every
read: `GET /audit-events/{id}` answers `audit_event_not_found`, and totals and exports shrink.

## Request Correlation

`HttpAccessLogFilter` preserves an inbound `X-Request-Id` of 8 to 64 characters of
`[A-Za-z0-9._-]` or generates one (a rejected value is never logged or stored). It returns the
header to clients and stores `requestId` in MDC for request logs. `ActiveOrganisationContextFilter`
separately installs `RequestContexts`, which carries tenant, branch, actor, correlation, user-agent
and the client address. The audit adapter falls back on the tenant, actor, correlation, user-agent
and client address when a caller does not supply them explicitly. It never falls back on the
branch: the context still holds the selected branch (for MDC), but `branch_id` comes only from
`AuditCommand.branchId` (#186). The correlation id is the client's `X-Correlation-Id` only when it
has the same 8 to 64 character `[A-Za-z0-9._-]` shape (#252); otherwise, as when the header is
absent, it is the request id, so `audit_event.correlation_id` and the `correlationId` MDC field
never hold a rejected value. The same holds for the request metadata made ambient while the
principal loads.

### Client address (#185)

`audit_event.ip_address` is the client address of the request that wrote the row. The rule is in
one place, `ClientIpResolver` (`iam.adapter.inbound.security`), called by
`ActiveOrganisationContextFilter` where the user agent is read; the result travels on
`RequestContext.clientIp`, and `JooqAuditEventRepository` stores `AuditCommand.sourceIp` when a
caller set one and the context's address otherwise. A row written outside an HTTP request (a
JobRunr handler, a listener) has no context, so its address is the command's or `NULL`.

- **Trust is configured, never assumed.** `finaxis.security.client-ip.trusted-proxies`
  (`FINAXIS_CLIENT_IP_TRUSTED_PROXIES`, `ClientIpProperties`) lists the reverse proxies as
  addresses or CIDR ranges, IPv4 or IPv6. It is **empty by default**: then `X-Forwarded-For` is
  ignored and the direct peer is the client. An entry that is not an address or a range, or a
  range of every address (`0.0.0.0/0`, `::/0`, `::ffff:0:0/96`), fails startup naming the
  property and the entry. An IPv4-mapped entry (`::ffff:10.0.0.0/104`) is the IPv4 range it maps.
- **The peer is the container's.** The resolver reads the remote address and the header from the
  innermost (container) request, past every wrapper, so no filter's view is ever used. Spring's
  `ForwardedHeaderFilter` (`server.request.header.forwarded.strategy: framework`), which rewrote
  `getRemoteAddr()` to the left-most entry of any peer, is gone: every strategy but `web-server`
  is refused at startup (#256).
- **Tomcat has already applied the same list**
  (`server.request.header.forwarded.strategy: web-server`, #256): from a listed peer its
  `RemoteIpValve` walks `X-Forwarded-For` from the right past the listed hops, makes the entry it
  stops at the container's remote address and leaves only the entries to its left in the header;
  from any other peer it changes nothing. The resolver continues that one walk with the same list,
  so it never trusts more than the list: an unlisted remote address is the client. It is kept as
  defence in depth and for what the valve does not do (strict parsing, normalisation, the hop cap,
  an entry with a port or brackets, where the valve stops). An entry that is no address at all, or
  an empty entry, which only a listed hop could have written as its own peer, leaves that text as
  the remote address and the row stores `NULL`. A listed IPv6 hop written with a `%zone` is passed
  over by the valve where the resolver alone would stop; its address is listed either way. See
  `docs/security/production-hardening.md` ("Forwarded headers").
- **Behind a trusted peer**, `X-Forwarded-For` is walked lazily from the right (several header
  lines are one list, in order): the client is the first entry that is not itself a trusted
  proxy; if every entry is trusted, the left-most. Entries to the left of the client are never
  read, so a forged left-most entry is neither believed nor able to veto the real one, however
  long or malformed it is. Only `X-Forwarded-For` is read; the RFC 7239 `Forwarded` header is not.
- **Bad input stops the walk, never an error.** A blank or malformed entry (not an IP literal,
  optionally with a port) reached during the walk, or more than 16 entries (`MAX_HOPS`), stops it
  and the trusted peer is the client. A peer address with an IPv6 zone id is read without it.
- **Normalised text**: IPv4 dotted quad; an IPv4-mapped IPv6 address as IPv4; other IPv6 in
  RFC 5952 form (lower case, longest zero run compressed), no zone or port; at most 39
  characters. The column is unbounded `TEXT`, so no migration was needed. A peer that is not an IP
  literal stores `NULL`.
- **Personal data.** The address is only stored on the audit row. It is not put into MDC, logs or
  metric tags by the resolver (the access log's `remoteAddress` and MDC `client.address` are
  `getRemoteAddr()`, which since #256 is the client the valve resolved, so the access log and the
  audit row name the same address whenever the listed proxy writes plain canonical IP literals, as
  Traefik does; an entry with a port, `::ffff:` or other non-canonical text is the access log's
  address verbatim while the row holds the normalised address). Only the tenant audit
  routes and the platform detail route of the platform's own log return it; both platform pages
  withhold it (owner ruling, #247). Rows, and with them addresses, are kept for the tenant's
  `audit_retention_days` once the retention job is on (#278, see "The retention job"), and for good
  otherwise.

### User agent (#185)

`audit_event.user_agent` is the `User-Agent` header of the request that wrote the row. It is read
in `ActiveOrganisationContextFilter` (`requestMetadata`) into `RequestContext.userAgent`, and
`JooqAuditEventRepository` stores the command's value when one is set and the context's otherwise,
as it does for the address. No caller sets the command's value today.

- **Capped at 512 characters.** V1 declares the column unbounded `TEXT`, so the cap is an
  application rule, `JooqAuditEventRepository.MAX_USER_AGENT_LENGTH`. A longer agent is cut to 512
  characters silently: the audited action is never refused or failed for it, and nothing is
  logged. `UserAgentAuditIntegrationTests` proves that a 614-character agent sent through a real
  mutation is stored as its first 512 characters while the request succeeds.
- **Known limit: no principal, no context.** `installRequestContext` installs the request metadata
  only when the request carries an `AppPrincipal`. A request without one (anonymous, a JWT with no
  resolved active-organisation context, or any point before the principal is loaded) runs with the
  context cleared, so a row written during it has `ip_address` and `user_agent` `NULL`. Nothing
  else fills them. The one exception is the first-login activation, which runs inside the load:
  the loader makes the metadata ambient for it, so that row keeps both.

## Reading the log

Audit events are read through `GET /api/v1/tenant/audit-events` (tenant users, active tenant
only) and `GET /api/v1/platform/audit-events` plus
`GET /api/v1/platform/tenants/{tenant_id}/audit-events` (platform operators: the PLATFORM
organisation's log and any tenant's). A page item and a detail response have the same fields
under the same names. Both reuse `audit.view`; the platform routes require it in
the PLATFORM organisation. See
[audit logging](../security/audit-logging.md#rest-read-endpoints-and-the-platform-permission-model).

### Audit export (#167)

The export is the exception to "do not audit normal reads" because it is a bulk extraction, the
one read whose purpose is to move data out of the system, and "who exported what, when" has no
other answer ([ADR 0039](../adr/0039-global-search-and-audit-export.md), points 12 to 17). It reads
through the same `AuditSearchParameters` and `JooqAuditEventQueries.searchCondition` as the search,
adds `occurred_from` (required) and a 31-day window, refuses more than 10,000 matching rows with
`400 audit.export_too_large`, and reads in keyset batches of 1,000 on `(event_time, id)` against
`idx_audit_event_organisation_time` (`AuditQueryPlanTests`). The columns are fixed and exclude the
address, user agent, actor subject, the JSON documents, the reason, the correlation id and the event
id; they are not selected at all.

**The audit row.** One per request, written through `AuditService` after the stream (so it is not in
the file it describes): action `audit.export`, resource type `AUDIT_EVENT` (the row is about the
export request, not the events in it, ADR 0031), no resource id, and metadata of exactly
`{filters, row_count}` plus `error_class` for an aborted stream.

- **`filters`** holds the filter parameters the caller sent, under their snake_case names and as
  sent (a repeated parameter's values joined by commas; a value is cut at 256 characters); never
  `page`, `size` or the pinned `occurred_to`. **`q` and `actor_subject` are stored as
  `[redacted]`**: `q` may be an email address and `actor_subject`
  is an identity subject, and audit metadata holds no sensitive personal data. The rest are kept,
  so a reader can still tell what window and filters were exported.
- **`row_count`** is always present: the rows of the batches written to the response.
- **`SUCCESS`** (severity `MEDIUM`, passed explicitly: the policy would say `INFO` for this verb) is
  written once the last row has been flushed. **`FAILURE`** (`HIGH`) is written for a stream that
  failed after it began (a client disconnect, a read error), with `error_class` the exception's
  simple class name, never its message (the V24 rule), and for the too-large refusal, which is
  written with `recordIndependently` so the `400` cannot roll it back, with `row_count` 0.
- **The audit write never changes the answer.** A failed write after the bytes were sent is one
  message-free `WARN` (class names and frames) and the response completes; a failed write for the
  refusal still answers `400`. Nothing is retried.
- **Request thread capture.** The stream runs on the virtual-thread application executor. Everything
  it needs (the organisation, the filter, the actor, and the request id, address, user agent and
  context snapshot) is captured as plain values on the request thread first, and the row carries
  them although it is written on the stream's thread.
- **No export row** for a `403` (it writes `api.access_denied`, as every refusal does) or for a
  `400` caused by a bad filter or a missing `occurred_from`. The HTTP access log redacts this
  route's query string, as it does the global search's.

### Search filters (#183)

The three searches share one filter set, parsed by `AuditSearchParameters` and bounded by
`AuditEventFilter.requireValid` in `AuditQueryService` (a bad value is a 400 naming the
parameter, never a 500). The owner delegated these defaults to the builder; they are the design:

- **`outcome`**: the closed set `SUCCESS`, `FAILURE`, `DENIED` (`AuditOutcome`), exact match.
- **`severity` and `min_severity`**: both, as `AuditSeverity`; `severity` is exact and
  `min_severity` is that value or above in the order `INFO` < `LOW` < `MEDIUM` < `HIGH` <
  `CRITICAL`. Supplying both is a 400.
- **`branch_id`**: the branch the event is **about**, and nothing else. It comes ONLY from
  `AuditCommand.branchId`; the audit adapter never reads a branch from the ambient
  `RequestContexts` (#186), so the caller's selected branch is never stamped. A row about one
  branch carries that branch even when the caller has another branch selected: its lifecycle,
  amendment or refusal (a refused branch approval's `DENIED` row, #251, names the target branch),
  its assignments, the head office draft, a branch-scoped role assignment, and each assignment a
  user deactivation or organisation deprovisioning revokes that is a branch assignment or a
  branch-scoped role; a journal reversal (the original journal's branch); a control-account
  reconciliation resolve (the reconciliation run's branch); and a daily-balance rebuild that names
  one branch (a rebuild of every branch carries none). Rows about a branch name it, so a
  branch-scoped `branch_id` search finds them.
  Every other row carries none: user, membership, organisation settings or lifecycle, tenant-scoped
  role, business date, external dispatch, and a tenant-scoped role assignment revoked by either
  cascade. A manual journal created without an explicit branch takes the caller's selected branch
  as its own branch, so its audit rows carry that branch; the writer itself still never stamps the
  caller's context. Rows written before #186 may carry the selected branch, stamped by the old
  request-context fallback; they are not rewritten, so a `branch_id` search can return a tenant-wide
  row from that period. Known limit: the prior-period posting authority audit written by
  `PostingPeriodResolver` carries no branch, because its resource is the fiscal period. The filter
  only narrows: `audit.view` is checked tenant-wide, as before, so no caller sees a row it could not
  already read.
- **`action_prefix`**: a literal prefix of `action` (LIKE wildcards escaped), 2 to 64 characters.
  It is the event-type filter, because `event_type` is the action (rows from before #187 keep the
  resource type in `event_type`, and filtering on `action` finds them too). `action` stays exact.
- **`q`**: a case-insensitive substring of `action`, `entity_type` or `reason` (the text columns
  the row has), 3 to 64 characters, wildcards escaped, bound as a parameter. It cannot use a
  B-tree index, so it **requires `occurred_from` no more than 31 days before `occurred_to` (or
  now)**, a window that bounds its cost on the tenant's `(organisation_id, event_time)` index. No
  trigram index.
- **`actor_type`**: `USER` or `SYSTEM` (`AuditActorType`), the two values the application
  writes, so system actors are findable. **`actor_subject`**: exact match on
  `actor_external_subject`, 1 to 255 characters.
- **`subject_user_id`** (#186): exact match on `audit_event.subject_user_id`, the user the event is
  about (see [the subject user](#the-subject-user-186)), a UUID bound like `actor_id`. It is
  accepted on the tenant route and on both platform routes, because it reveals no withheld
  field. A malformed value is a 400 naming `subject_user_id`. Rows written before `V29` keep a
  `NULL` subject and are not found by it.
- **`sort_dir`**: `ASC` or `DESC` on `event_time`, with the id as tie-break; `DESC` by default.
- **No side channel.** There is no filter over `before_jsonb`, `after_jsonb`, `metadata_jsonb`,
  `user_agent` or `ip_address`, and the platform searches refuse `actor_subject` with a 400,
  because their pages withhold `actor_external_subject` and a filter would reveal it one guess at
  a time.

Index support (`V25`-`V28` and `V30`, one migration per index): the selective filters (`branch_id`,
`actor_subject`, `subject_user_id`, an `outcome` other than `SUCCESS`, a severity above `INFO`) each
have a partial index after `organisation_id`, so their page count is an index-only scan of the
matching rows rather than a pass over the tenant's log. `actor_type`, `action_prefix`, `SUCCESS` and
`INFO` match too much of the log for an index to help and use `idx_audit_event_organisation_time`.
`JooqAuditEventQueries` renders the outcome and severity values as SQL literals, so the planner can
prove the partial predicates in a cached generic plan as well. `V30` (#186) adds the subject-user
index on `(organisation_id, subject_user_id, event_time DESC)`, partial on `subject_user_id IS NOT
NULL`, for the subject user the event is about. The subject filter's equality is a strict operator,
so the planner proves the partial predicate from it in a cached generic plan as well
(`AuditQueryPlanTests`). A row written before `V29` has no subject and is not in it; see the [audit
index migrations](../operations/audit-index-migrations.md) cut-over.

The five indexes are built `CONCURRENTLY` by non-transactional migrations (owner ruling), so
deploying them never blocks the audited writes of the running instances; the convention and the
recovery from a failed build are in
[audit index migrations](../operations/audit-index-migrations.md).
