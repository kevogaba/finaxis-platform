# Accounting authorization

## Overview

Accounting uses the platform's existing authorization machinery unchanged: Keycloak authenticates,
Finaxis authorizes, and every runtime check evaluates a permission **code**, never a role name.
This document records the accounting permission catalogue seeded by
`V5__accounting_permission_catalogue.sql`, argues the grouping decisions behind it, and states
precisely what the default role bundles do — and do not — guarantee.

`V5` is reference data only: no tables, no columns, no constraints. It seeds 26 codes under a new
`accounting` module code, raising the platform catalogue from 54 codes to 80. The vocabulary is
deliberately seeded *ahead* of the accounting schema (GitHub issue #34) so that the
chart-of-accounts, fiscal-calendar, journal and posting-rule work in Phase B inherits a settled
authorization vocabulary instead of adding codes piecemeal, one migration per feature.

Two Kotlin constants objects name what the migration seeds:

- `com.finaxis.platform.accounting.domain.AccountingPermissions` — the permission codes (26
  from `V5`, `fiscal_period.lock` from `V41`, `accounting_draft.cancel` from `V45`, the five
  exchange-rate codes from `V53`, the two revaluation codes from `V54` and the four opening-balance
  codes from `V71`), plus the
  grouped subsets (`CHART_OF_ACCOUNTS`, `FISCAL_PERIOD`, `JOURNAL`, `POSTING_RULE`,
  `RECONCILIATION`, `REPORTING`, `DRAFT_RECOVERY`, `BREAK_GLASS`, `ALL`). This is the repository's
  first central permission-code constants object; foundation code still uses inline string
  literals.
- `com.finaxis.platform.accounting.domain.AccountingAuditActions` — the registry of every audit
  action accounting emits: each privileged operation's, and since #386 the routine ones too
  (`gl_account.create`, `gl_account.update`, `gl_account.submit`, `gl_account.reject`,
  `posting_rule.reject`). `AccountingAuditCommands` refuses an action outside its `ALL`, and the
  free-text scan derives its families from it.

What those audit rows may hold is a security boundary of its own (#366): `audit.view` is held by
roles with no accounting permission (`IAM_ADMIN`, `PLATFORM_SUPPORT`), and `audit_event` is
append-only and kept for at least seven years. Accounting audit rows therefore carry identifiers,
enumerations, dates, counts and lengths, never a narrative, a reason body, an external reference or
an amount, so an `audit.view` holder without `journal.view` or `reconciliation.view` learns that
an operation happened and which record it concerned, not what it said. See
[audit logging](../architecture/audit-logging.md#accounting-audit-rows-366). What it said is kept on
the accounting record it belongs to and read under that record's own view (#387): a daily-balance
rebuild's reason on `gl_account_daily_balance_rebuild` (`reconciliation.view`), and the versions a
manual-journal amendment replaced on `manual_journal_revision` (`journal.view`).

Every code is enforced: each accounting service checks its code through
`AccountingPermissionGuard`, together with every view the catalogue pairs with it (ADR 0030),
before it reads or writes anything. `accounting_report.export` was the last exception, seeded and
held but checked by nothing until the bounded trial-balance export (#52, ADR 0051):
`TrialBalanceExportService` checks it first, branch-aware, with its view, and writes one
`accounting_report.export` audit row per file. `AccountingPermissionEnforcementCoverageTests`'
allow-list (`KNOWINGLY_UNENFORCED`) is now empty and stays as the mechanism (#398, #52): that test
fails while any accounting code has neither a check in production accounting code nor an allow-list
entry with its reason and issue, and fails as soon as an allow-listed code gains one. Issue #34
shipped the vocabulary, the default bundles and the tests that keep them honest ahead of the
behaviour, and the phases after it wired each other code in. "Runtime Enforcement" below describes
the check, not the call site of each code.

## Permission Catalogue

| Code | Name | Module | Risk | Identifier |
| --- | --- | --- | --- | --- |
| `gl_account.view` | View chart of accounts, its classifications and the reporting lines (#521) | `accounting` | LOW | `41000000-0000-0000-0000-000000000001` |
| `gl_account.create` | Create GL account | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000002` |
| `gl_account.update` | Update GL account, including its classifications (#521) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000003` |
| `gl_account.submit` | Submit GL account for approval | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000004` |
| `gl_account.approve` | Approve GL account | `accounting` | HIGH | `41000000-0000-0000-0000-000000000005` |
| `gl_account.deactivate` | Deactivate GL account | `accounting` | HIGH | `41000000-0000-0000-0000-000000000006` |
| `fiscal_period.view` | View fiscal periods | `accounting` | LOW | `41000000-0000-0000-0000-000000000007` |
| `fiscal_period.open` | Open fiscal period | `accounting` | HIGH | `41000000-0000-0000-0000-000000000008` |
| `fiscal_period.close` | Close fiscal period | `accounting` | CRITICAL | `41000000-0000-0000-0000-000000000009` |
| `fiscal_period.reopen` | Reopen fiscal period | `accounting` | CRITICAL | `41000000-0000-0000-0000-000000000010` |
| `fiscal_period.lock` | Lock fiscal period (`V41`, #364) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000027` |
| `accounting_draft.cancel` | Cancel stranded accounting draft (`V45`, #390) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000028` |
| `journal.view` | View journals | `accounting` | LOW | `41000000-0000-0000-0000-000000000011` |
| `journal.create_manual` | Create manual journal | `accounting` | HIGH | `41000000-0000-0000-0000-000000000012` |
| `journal.submit` | Submit journal for approval | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000013` |
| `journal.approve` | Approve and post journal | `accounting` | CRITICAL | `41000000-0000-0000-0000-000000000014` |
| `journal.reverse` | Reverse journal | `accounting` | CRITICAL | `41000000-0000-0000-0000-000000000015` |
| `journal.post_prior_period` | Post into a prior period | `accounting` | CRITICAL | `41000000-0000-0000-0000-000000000016` |
| `journal.post_inter_branch` | Post across branches; reverse such a group (`V70`, ADR 0061 B2) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000041` |
| `posting_rule.view` | View posting rules | `accounting` | LOW | `41000000-0000-0000-0000-000000000017` |
| `posting_rule.create` | Create posting rule | `accounting` | HIGH | `41000000-0000-0000-0000-000000000018` |
| `posting_rule.update` | Create posting-rule version | `accounting` | HIGH | `41000000-0000-0000-0000-000000000019` |
| `posting_rule.submit` | Submit posting rule for approval | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000020` |
| `posting_rule.approve` | Approve and activate posting rule | `accounting` | CRITICAL | `41000000-0000-0000-0000-000000000021` |
| `reconciliation.view` | View reconciliations | `accounting` | LOW | `41000000-0000-0000-0000-000000000022` |
| `reconciliation.run` | Run reconciliation | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000023` |
| `reconciliation.resolve` | Resolve reconciliation | `accounting` | CRITICAL | `41000000-0000-0000-0000-000000000024` |
| `accounting_report.view` | View accounting reports | `accounting` | LOW | `41000000-0000-0000-0000-000000000025` |
| `accounting_report.export` | Export accounting reports | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000026` |
| `exchange_rate.view` | View reference exchange rates (`V53`, #444) | `accounting` | LOW | `41000000-0000-0000-0000-000000000029` |
| `exchange_rate.propose` | Propose reference exchange rates (`V53`, #444) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000030` |
| `exchange_rate.approve` | Approve, reject or revoke reference exchange rates (`V53`, #444) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000031` |
| `exchange_rate_tolerance.propose` | Propose or withdraw a rate tolerance (`V53`, #444) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000032` |
| `exchange_rate_tolerance.approve` | Approve, reject or retire a rate tolerance (`V53`, #444) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000033` |
| `balance_watch_threshold.propose` | Propose or withdraw a suspense or clearing threshold (`V56`, #449) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000036` |
| `balance_watch_threshold.approve` | Approve or reject one; approving supersedes the one in force (`V56`, #449) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000037` |
| `account_mapping.view` | Read the account-role mapping sets and their mappings (`V69`, #518) | `accounting` | LOW | `41000000-0000-0000-0000-000000000038` |
| `account_mapping.propose` | Create, amend, submit or cancel a draft mapping set (`V69`, #518; cancelling a set another person drafted needs `account_mapping.approve`) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000039` |
| `account_mapping.approve` | Approve, return, retire or cancel a mapping set; a person never approves one they created or submitted, and the approver never retires it (`V69`, #518) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000040` |
| `chart_template.adopt` | Request or withdraw the adoption of a pack's chart of accounts (`V73`, #523) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000046` |
| `chart_template.approve` | Approve or reject an adoption; the approval creates, classifies, submits and approves every account, so it needs neither `gl_account.create` nor `gl_account.approve`, and the requester never approves (`V73`, #523) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000047` |
| `fx_revaluation.view` | View foreign-currency revaluation (`V54`, #445) | `accounting` | LOW | `41000000-0000-0000-0000-000000000034` |
| `fx_revaluation.run` | Run foreign-currency revaluation (`V54`, #445) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000035` |
| `opening_balance.view` | Read the opening-balance batches and their lines (`V71`, #520) | `accounting` | LOW | `41000000-0000-0000-0000-000000000045` |
| `opening_balance.prepare` | Create, amend, replace the lines of, import, submit or withdraw one's own opening batch (`V71`, #520) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000043` |
| `opening_balance.approve` | Approve or reject a batch another person prepared; the approval posts the `OPENING` journals (`V71`, #520) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000042` |
| `opening_balance.reverse` | Reverse a posted opening batch before trading; break-glass, held by the administrators only (`V71`, #520) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000044` |
| `appropriation.view` | Read the surplus appropriations (`V74`, #524) | `accounting` | LOW | `41000000-0000-0000-0000-000000000048` |
| `appropriation.prepare` | Prepare, replace, submit or withdraw one's own appropriation (`V74`, #524) | `accounting` | MEDIUM | `41000000-0000-0000-0000-000000000049` |
| `appropriation.approve` | Approve or reject another person's appropriation; the approval posts it (`V74`, #524) | `accounting` | HIGH | `41000000-0000-0000-0000-000000000050` |

### The Identifier Block Rule

`V2__platform_reference_data.sql` froze `40000000-0000-0000-0000-0000000000NN` as the **foundation**
permission block. It runs from `…01` to `…63` for 53 codes, leaving gaps at `…26`–`…29` and
`…34`–`…39`. The 54th foundation code, `iam.profile.read`, sits outside that block at
`66666666-6666-6666-6666-666666666601` — which is why 53 ids and a 54-code catalogue are both
correct.

Accounting does **not** fill those gaps. It takes its own block, `41000000-…`, contiguous from `…01`
through `…26` (`V5`), extended to `…27` by `V41` and to `…28` by `V45`, and every future domain
takes the next `4X000000-…` block in turn. Two reasons:

- Interleaving domain codes into the foundation numbering makes `ORDER BY id` unreadable — the
  catalogue stops grouping by owning module the moment a second domain borrows a foundation gap.
- A block boundary makes the "is this code mine?" question answerable from the identifier alone, in
  a migration, without joining to `module_code`.

`AccountingPermissionCatalogueTests` asserts the block is exactly `…01`–`…28` with no gaps, so a
code added out of sequence fails the build rather than quietly fragmenting the block.

## Grouping Decisions

The catalogue is deliberately smaller than a naive one-code-per-operation expansion. Every fold is
argued below; so is every code that survived a proposal to fold it.

### Folded In

- **`activate` folds into `approve`**, for both the chart of accounts and posting rules. The
  lifecycle FSM has one `PENDING_APPROVAL → ACTIVE` transition, so a separate
  `gl_account.activate` / `posting_rule.activate` code would gate nothing an approver does not
  already do. Worse, it would create a reachable state in which the holder of `approve` cannot
  complete the act they were authorized to perform.
- **`post` folds into `journal.approve`.** This is the only code the issue's own list asks for that
  was deliberately removed. Approving a manual journal *is* posting it, in the same transaction. An
  approved-but-unposted journal is a promise the ledger cannot audit: the trial balance disagrees
  with the journal register for an unbounded window, and nothing in the schema records when — or
  whether — the promise is kept. If deferred posting is ever genuinely needed, the right model is a
  scheduled `posting_request` with its own state, its own lifecycle and its own permission code,
  not an unposted journal parked in an approved state. This follows directly from the
  immutable-ledger position in
  [ADR 0020](../adr/0020-immutable-ledger-and-reversal-only-correction.md).
- **Fiscal year and period share four codes** (`fiscal_period.view`, `.open`, `.close`, `.reopen`).
  A fiscal year is a container for its periods, and no realistic role closes periods but not years.
  Separate `fiscal_year.*` codes would double that part of the vocabulary and then be granted
  together every single time.
- **Trial balance, GL ledger, financial statements and drill-down share
  `accounting_report.view`.** They are the same posted data at different aggregations: anyone who
  may read the trial balance can already derive the ledger behind it, so splitting the code would
  advertise a boundary the data does not actually have.

### Kept Separate

- **`create` vs `update`.** The right to bring a new account into existence is not the right to
  amend an existing one. This also matches the foundation precedent —
  `tenant.create`/`tenant.update_draft` and `role.create`/`role.update` are already split the same
  way.
- **`submit` vs `create`, everywhere.** This is what supports a three-eyes control: a clerk
  prepares, a supervisor submits, an approver approves. Removing `submit` collapses that to two
  eyes, and an institution that wants three-eyes on manual journals then has nowhere to express it.
- **`journal.post_prior_period` apart from `journal.approve`.** Break-glass must be independently
  grantable and independently revocable. Folded into `journal.approve`, prior-period posting would
  be inherited by every approver, permanently, and revoking it would mean revoking the ability to
  approve anything at all.
- **`reconciliation.run` (MEDIUM) apart from `reconciliation.resolve` (CRITICAL).** Running a proof
  is safe: it reads, computes and reports, and the worst outcome is a report nobody wanted.
  Accepting or overriding a break is the control failure itself — it is the moment a known
  discrepancy is declared acceptable — and it belongs to a different person at a different risk
  level. **That only holds if a run cannot accept a break by itself**, and it used to be able to:
  the run command carried a caller-chosen tolerance, so a `reconciliation.run` holder could record
  a `MATCHED` row for any difference (#362, SEC-01). It carries none now. The tolerance a run
  applies is the deployment's (`finaxis.accounting.reconciliation-tolerance`, zero by default, never
  more than 1), a run that used it to accept a non-zero difference is audited `HIGH` and counted by
  close-of-business readiness, and clearing a break is `reconciliation.resolve` alone. A scheduled
  run asks no actor and is recorded as the system, so a person holding `reconciliation.resolve` can
  resolve its break, which they could not if it were their own.

## Risk Classification

Risk levels follow the existing `LOW`/`MEDIUM`/`HIGH`/`CRITICAL` scale in `permission.risk_level`.

| Risk | Count | Codes |
| --- | --- | --- |
| LOW | 6 | `gl_account.view`, `fiscal_period.view`, `journal.view`, `posting_rule.view`, `reconciliation.view`, `accounting_report.view` |
| MEDIUM | 7 | `gl_account.create`, `gl_account.update`, `gl_account.submit`, `journal.submit`, `posting_rule.submit`, `reconciliation.run`, `accounting_report.export` |
| HIGH | 8 | `gl_account.approve`, `gl_account.deactivate`, `fiscal_period.open`, `fiscal_period.lock`, `journal.create_manual`, `posting_rule.create`, `posting_rule.update`, `accounting_draft.cancel` |
| CRITICAL | 7 | `fiscal_period.close`, `fiscal_period.reopen`, `journal.approve`, `journal.reverse`, `journal.post_prior_period`, `posting_rule.approve`, `reconciliation.resolve` |

Two classifications are worth explaining:

- **`journal.create_manual` is HIGH while `journal.submit` is MEDIUM.** Preparing a manual journal
  is the entry point for arbitrary hand-written ledger movement — the content of the entry is
  decided there, and everything downstream only says yes or no to it. Submitting merely moves a
  document that already exists into a queue.
- **`accounting_report.export` is MEDIUM while `accounting_report.view` is LOW.** Viewing keeps
  financial data inside the platform's access controls and audit trail; exporting takes it out of
  them. Nothing checks it yet (no export route exists), so today it grants nothing.

The 15 HIGH and CRITICAL codes each map to an `AccountingAuditActions` entry, and
`HighRiskOperationAuditCoverageTests` fails if a HIGH/CRITICAL permission is ever added without
deciding how it is audited. Note that `posting_rule.update` maps to the action
`posting_rule.create_version`, because amending a posting rule creates a new version rather than
mutating the active one.

The first 13 of those codes were seeded before the behaviour that emits their audit actions
existed, and the `pendingEnforcement` ratchet in `HighRiskOperationAuditCoverageTests` named each
unwired action against the issue that would wire it. That obligation is discharged: the map is empty
and its ceiling, `MAXIMUM_PENDING_ENFORCEMENT`, is 0, so every HIGH/CRITICAL action has a real call
site. Of the accounting codes, the ratchet covers only the 15 HIGH and CRITICAL ones (it spans every
HIGH and CRITICAL code of the catalogue): `accounting_report.export` is MEDIUM, sits outside it, and
is the one accounting code with no call site yet. The ratchet stays as a guard, and a new
HIGH/CRITICAL code shipped ahead of its behaviour would have to name itself there again.

## Privileged Operations And Maker-Checker

This is the part that is easiest to get backwards, so it is worth being exact.

**Separation of duties is enforced by actor identity at the transition — the approver must differ
from the submitter — not by splitting permissions across roles.** The foundation already works this
way: `UserProvisioningService.approveUser` rejects an approval whose actor is the inviter, and
`OrganisationProvisioningService.approveProvisioning` rejects an actor who requested or submitted
the organisation. The accounting FSM guards will follow the same pattern.

It follows that **a role holding both `submit` and `approve` is legitimate**. It means the holder
may perform either act on *different* records — not both acts on the same one, which the transition
guard refuses regardless of what the role grants. `TENANT_ADMIN` deliberately holds both sides of
the chart-of-accounts and posting-rule approvals, and the bootstrap `local-admin` role holds both
sides of the chart-of-accounts approval, so a two-actor maker-checker flow works out of the box
without an administrator first having to design a role split.

What the default bundles still guarantee is narrower, and still worth guaranteeing:

1. The two *dedicated* roles, `ACCOUNTING_OPERATOR` and `ACCOUNTING_APPROVER`, genuinely model the
   split — neither holds any code from the other side of an approval.
2. No *non-admin* default bundle carries a break-glass code (the administrator roles hold every
   code of their scope, see "Break-Glass Permissions").

Because runtime authorization never evaluates a role name, these bundles are conveniences rather
than a security boundary. The boundary is the permission check plus the actor-identity guard.

The approval pairs `AccountingSeparationOfDutiesPolicyTests` enforces across the two dedicated
roles are:

| Submit code | Approve code |
| --- | --- |
| `gl_account.submit` | `gl_account.approve` |
| `journal.submit` | `journal.approve` |
| `posting_rule.submit` | `posting_rule.approve` |

### Posting rules

Posting rules decide which accounts every automated posting lands in, so their maker-checker rule is
the manual journal's, not merely the chart of accounts', and it is enforced unconditionally in
`PostingRuleService` (issue #127):

| Act | Who may do it | Refusal |
| --- | --- | --- |
| Amend a `DRAFT` version | Its author (`posting_rule_version.created_by`), from the current `row_version` | `POSTING_RULE_NOT_THE_MAKER`, `POSTING_RULE_VERSION_STALE` |
| Submit a version | Its author, with sample facts the service previews the legs against | `POSTING_RULE_NOT_THE_MAKER`, `POSTING_RULE_PREVIEW_REQUIRED` |
| Approve | A holder of `posting_rule.approve` who is neither the author nor the last submitter, for a version that starts strictly after the business date when it supersedes a head (or, with no head to close, does not take over dates another rule of the event has governed), and that does not tie another rule in force at the same specificity | `POSTING_RULE_SELF_APPROVAL`, `POSTING_RULE_WINDOW_INVALID`, `POSTING_RULE_SELECTOR_OVERLAP` |
| Cancel a `DRAFT` version | Its author under `posting_rule.update`, or anyone under `posting_rule.approve`, with a reason | `POSTING_RULE_REASON_REQUIRED` |
| Reject back to `DRAFT` | A holder of `posting_rule.approve`, with a reason; rejection activates nothing, so it carries no actor rule | `POSTING_RULE_REASON_REQUIRED` |
| Retire the active head | A holder of `posting_rule.approve` who did not approve it, on or after the business date | `POSTING_RULE_SELF_APPROVAL`, `POSTING_RULE_WINDOW_INVALID` |

There is **no shared drafting pool**: a second administrator who disagrees with a draft rejects it
or writes their own version once it is settled, rather than editing or submitting someone else's.
Cancellation is the recovery path that rule would otherwise remove: a rule admits one draft or
pending version at a time, so a draft whose author has left would block it for good. Letting a
checker withdraw it grants no one the power to approve their own legs, because a cancelled version
never governs anything.
Because only the author submits, the author and the submitter are the same actor for every version,
and the approval's author check is defence in depth - it still refuses the author of a version
submitted by someone else before the author guard existed. Every refusal is decided under the
rule's row lock, which every version transition takes.

**Fiscal-period open and close are deliberately not a maker-checker pair.** They are two operations
in a lifecycle, not two halves of an approval of the same act, so one role legitimately holds both
— `ACCOUNTING_APPROVER` does. Treating them as a pair would force a second actor to open the period
that the first actor just closed, which is bookkeeping, not control.

### Separation of duties (#364)

One rule for every accounting state change, applied through `AccountingControls` rather than
re-derived per service (D8):

| Control | Where | Refusal |
| --- | --- | --- |
| The command's actor and organisation are the request's | Every state-changing service, first (`AccountingContextLookup.reconcile`); with no ambient context (a background job) the command's identity stands; a partial one (an actor without a tenant, or a tenant without an actor) is refused (#388) | `accounting.context_mismatch` (403) |
| Commands are built from the ambient caller context | Every accounting inbound adapter (`AccountingCallerContextRuleTests`, before the first route of #52) | build failure |
| A checker is a person | Period close, GL approve and deactivate, manual-journal approve, posting-rule approve and retire, reversal, reconciliation resolve: the system-actor sentinels are refused even though the ordinary permission check authorises them | `accounting.system_actor_refused` (403) |
| A `DRAFT` is its author's | GL account (`gl_account.created_by`): only the author amends or submits it; manual journals and posting-rule versions already worked this way | `accounting.gl_account_not_the_maker` (403) |
| The approver wrote none of it | GL approve refuses the author and the latest submitter; manual-journal approve refuses the maker and the latest submitter; posting-rule approve refuses the author and the latest submitter | `..._self_approval` (403) |
| An approval needs a recorded submission | GL, manual-journal and posting-rule approve fail **closed** when the transition log holds no `SUBMIT` row (RUL-06) | `..._self_approval` (403) |
| A manual journal's maker never reverses it | Reversal refuses the poster (the approver, for a manual journal) **and** the draft's maker (PST-15) | `accounting.journal_self_reversal` (403) |
| A branch journal is approved, as it is reversed, from its own branch | Manual-journal approve (like reversal) refuses a session that is tenant-wide or selected on another branch, when the journal names a branch; a plain refusal, not a `DENIED` row | `accounting.manual_journal_branch_mismatch` (403), `accounting.reversal_branch_mismatch` (403) |
| Every close has a reason | Period close, as reopen and lock always had | `accounting.fiscal_period_reason_required` (400) |
| Lock has its own break-glass code | `fiscal_period.lock` (`V41`), checked with no system-actor exemption, by someone other than the closer | named 403, `accounting.fiscal_period_self_approval` |
| A stranded draft is cancelled by an administrator only | `accounting_draft.cancel` (`V45`, #390), checked with no system-actor exemption, a person, a reason of 1-500 characters; a GL account or manual-journal `DRAFT` only, whoever its author | named 403 for `accounting_draft.cancel`, `accounting.draft_cancel_reason_required`, `accounting.draft_cancel_reason_too_long` (422) |
| Cancelling a rule draft is authorised first | `posting_rule.update` or `posting_rule.approve` before the reason, the lookup and the lock (SEC-08); which one applies is decided under the lock | named 403 for `posting_rule.approve` |

Every actor rule is decided under the row lock the transition takes, so the maker it reads cannot
change before the write (`FiscalPeriodSeparationOfDutiesIntegrationTests` proves it for a lock that
waits on a re-close).

**Refusals are audited.** A refused self-approval (reconciliation self-resolution included), a
refused break-glass attempt (reopen, lock, prior-period posting, a stranded draft's cancellation)
and a missing reason on any act
that requires one (listed below) each write a
`DENIED` `audit_event` row through `AuditService.recordIndependently`, before the refusal is raised,
so the rollback it causes does not take the row with it (COA-11). The row is built by
`AccountingAuditCommands.denied`: the attempted act's own action, the record's id, the refusal's
stable code (`refusalCode`) and, for a permission refusal, the missing code (`permissionCode`);
never a reason or a detail sentence. Writing it is best effort: an actor with no `user_account` row
cannot be recorded (`fk_audit_event_actor`), and an exhausted pool cannot open the `REQUIRES_NEW`
transaction (`CannotCreateTransactionException`); neither may turn the refusal into a 500, and each
is logged at `ERROR` with the exception's class name and the refusal code only. The
system-actor sentinels have no `user_account` row and need none: their rows are `SYSTEM` rows
with no `actor_user_id`.

**A missing or over-long reason is audited on every act that requires one** (#389), all through
`AccountingControls.requireReason`: period close, reopen and lock
(`accounting.fiscal_period_reason_required`), GL account reject and deactivation
(`accounting.gl_account_reason_required`), manual-journal create and amend with a blank title or
narrative, and manual-journal reject (`accounting.manual_journal_reason_required`), posting-rule
version reject, cancel and retire (`accounting.posting_rule_reason_required`), reversal
(`accounting.reversal_reason_required`), reconciliation resolve
(`accounting.reconciliation_reason_required`) and the daily-balance rebuild
(`accounting.daily_balance_rebuild_reason_required`). Each refusal writes one `DENIED` row under the
attempted act's own action (`gl_account.reject`, `journal.create_manual`, `journal.amend_manual`,
`journal.reject`, `posting_rule.reject`, `posting_rule.cancel_version`, `posting_rule.retire`,
`reconciliation.resolve`, ...), naming the record (none for a draft refused before it existed) and
carrying the refusal code and no text. The prior-period break-glass refusal in
`PostingPeriodResolver` is written by the same `AccountingControls`, so there is one `DENIED`
writer and one lost-record log line. A reason is capped at 500 code points in that one place: an
over-long one is refused `accounting.reason_too_long` (422), or the act's own code where it has one
(`accounting.reversal_reason_too_long`, `accounting.daily_balance_rebuild_reason_too_long`,
`accounting.fiscal_period_close_reason_too_long`, `accounting.draft_cancel_reason_too_long`), and
recorded `DENIED` like a missing one; an optional reason, once given, is bounded too
(`boundReason`, on submit, approve and cancel). A mandatory title or narrative is `requireText`: audited when
blank, with no cap of its own here. A new reason check uses `requireReason`; a plain refusal
that leaves no row is no longer an option.

**Period close takes a reason and a person; reopen and lock are the two-actor acts; and a tenant
may give close a second person too** (#364, then #379). A close is reversible by a reopen, which is
the two-actor control (a break-glass code, and never the closer), and the irreversible step after
it, the lock, has its own break-glass code and the same two-actor rule.

The second person *before* posting stops is the tenant's choice
([ADR 0048](../adr/0048-period-close-request-and-approval.md)): the switch
`require_maker_checker_for_period_close`, off unless the tenant stores `true`. A close request
(`fiscal_period_close_request`, `V47`) is made by one person and approved or rejected by another;
the approval **is** the close, run under the period lock with the same readiness policy, log row
and proof. Every act uses `fiscal_period.close`, with no new code, and the two halves are told
apart by identity:

| Act | Service | Refused when |
| --- | --- | --- |
| Request | `FiscalPeriodCloseRequestService.request` | the period is not `OPEN`; one is already pending (409 `accounting.fiscal_period_close_request_pending`); no reason, or one over 500 characters |
| Approve | `FiscalPeriodLifecycleService.approveCloseRequest` | the approver asked for it (403 `accounting.fiscal_period_close_self_approval`); it is not pending; the readiness policy refuses |
| Reject | `FiscalPeriodCloseRequestService.reject` | the rejecter asked for it (the same 403); no reason |
| Withdraw | `FiscalPeriodCloseRequestService.withdraw` | the actor did not ask for it (403 `accounting.fiscal_period_close_not_the_requester`) |
| Direct close | `FiscalPeriodLifecycleService.close` | the switch is on (409 `accounting.fiscal_period_close_requires_approval`); a request is pending |

Each act takes the period's lock, then the request's, and reads the requester under them; the close
reads the switch last, under the organisation row's shared lock. Every refusal of a person (system
actor, self-approval, someone else's withdrawal, a missing reason) is a `DENIED` row. Approval needs
a second person whatever the switch says: the switch decides whether the direct path exists. The
history is `FiscalPeriodCloseRequestService.list`, under `fiscal_period.view`; the reasons live on
the request, never in `audit_event`. The routes are
`/api/v1/accounting/fiscal-periods/{id}/close-requests` and
`/api/v1/accounting/fiscal-period-close-requests/{id}/approve|reject|withdraw` (#52).

**Reversal stays single-request** (a deliberate deviation from #43's request/approve wording): the
reverser is a second person against both the poster and, for a manual journal, its maker, which
closes the one-actor path PST-15 found. A `journal.reverse_request` pair needs a catalogue code and
a pending state, and is deferred to #43.

### Chart lifecycle rules (#368)

The chart's structure rules are conflicts and not permissions: none depends on what a role holds,
and `TENANT_ADMIN` is refused each of them. The full statement, with the locks, is in
[the accounting ERD](../database/accounting-erd.md#gl_account).

| Rule | Where | Refusal |
| --- | --- | --- |
| A child needs an `ACTIVE` parent | Creating an account beneath a parent, and moving a `DRAFT` | `accounting.gl_account_parent_not_active` (422) |
| A position is fixed once an account leaves `DRAFT` | `gl_account.update` of the parent of a pending, approved or withdrawn account; an approved account is never re-parented, because reports nest by the live parent chain | `accounting.gl_account_position_frozen` (409) |
| An account with a live child cannot be deactivated | `gl_account.deactivate`, under the account's lock | `accounting.gl_account_has_children` (409) |
| An account named by a manual-journal draft that could still post cannot be deactivated | the same, `DRAFT` and `PENDING_APPROVAL` drafts | `accounting.gl_account_has_open_drafts` (409) |
| An account with a balance in any `(branch, currency)` series cannot be deactivated | the same, per series and not the net, read through the daily-balance checkpoint plus a bounded delta | `accounting.gl_account_has_open_position` (409) |

Creating and amending an account are audited (`gl_account.create`, `gl_account.update`), and an
amendment of an account past `DRAFT`, a rename of an approved one above all, at `HIGH`. That rename
is still a single-actor act: `gl_account.update` has no checker, and the control is the audit row,
which records who renamed which account and when and never the name (#366).

### Authority limits (#508)

Two accounting acts are capped by the amount the actor may approve or reverse: manual-journal
approval (`JOURNAL_APPROVE`) and journal reversal (`JOURNAL_REVERSE`), both in the tenant's
functional currency (ADR 0060 W5, D10). The limits are `iam`'s (`authority_limit`, its routes and
its maker-checker; see the [authorization model](authorization-model.md)). Accounting consumes the
port `AuthorityLimits.check` in `common::authority` through `AuthorityLimitGuard`, and it adds no
permission of its own.

- **Manual-journal approval** is checked under the draft's header lock, after the maker and branch
  checks and before the engine posts, so a refused approval consumes no journal number. The amount
  is the sum of the debit lines' functional amounts as declared on the draft, scoped to the draft's
  branch.
- **Journal reversal** is checked under the original's advisory lock, after the reversibility, maker
  and date checks and before the replay branch, so a replay by another person is judged by that
  person's limit. The amount is the original's functional debit total, scoped to its branch.
- **The refusal** is `accounting.authority_limit_exceeded` (403, "The amount is above your authority
  limit for this act."), recorded as a `DENIED` `journal.approve` or `journal.reverse` row through
  `AccountingControls` and `AuditService.recordIndependently`, so it survives the rollback. The row
  carries the refusal code and the allow-listed `operationClass` fact (`JOURNAL_APPROVE` or
  `JOURNAL_REVERSE`). It never carries the amount, the limit or the currency.
- **Only `OVER` refuses.** An actor with no limit in force, or a tenant that set none, proceeds
  unchanged. The limit codes themselves (`authority_limit.view`, `.propose`, `.approve`) are held
  by the administrators only, so `ACCOUNTING_APPROVER` may approve a journal but may not set the
  limit that governs it (ADR 0060 Q12). The codes are not break-glass: nothing in the accounting
  bundles changes.
- **A new guarded act** is an `AuthorityOperationClass` value and its adopter. It calls the port
  inside its own transaction under its own lock, and refuses through `AccountingControls` only.

### Opening balances (#520)

A tenant opens its books from one approved batch (ADR 0061 D4, W3). The batch's maker holds
`opening_balance.prepare`, its checker `opening_balance.approve`, and the reverser
`opening_balance.reverse`. The seeded `ACCOUNTING_OPERATOR` holds the view and prepare, the seeded
`ACCOUNTING_APPROVER` the view and approve. The administrators hold all four, and no other
default bundle holds any of them.

- **Maker and checker are different people.** The approver may be neither the batch's creator nor
  its submitter (`accounting.opening_batch_self_approval`, 403). The approval is also the only act
  that posts, so the check and the posting run in one `SERIALIZABLE` transaction under the batch's
  lock, and the lines are judged again at approval.
- **Reversal is break-glass.** `opening_balance.reverse` takes a reason, and the approver may not
  reverse (`accounting.opening_batch_self_reversal`, 403). The reversal posts as a `REVERSAL`
  journal that the engine admits without the backdate break-glass or the session-branch match,
  and only for the batch's own journals.
- **No amount limit applies to an opening (#520 ruling 4).** An opening takes no amount limit:
  `opening_balance.approve` alone authorises it. The authority limits of ADR 0060 (above) apply to
  journals approved or reversed one at a time, and a batch is approved whole.
- **Every refusal is recorded `DENIED`** through `AccountingControls`, with its code and never its
  cells, reason or amounts.

### Surplus appropriation (#524)

A tenant appropriates a closed year's surplus from one approved request (ADR 0061 D11). The
maker holds `appropriation.prepare` and the checker `appropriation.approve`; the reverser needs
`journal.reverse` and `appropriation.view`. The seeded `ACCOUNTING_OPERATOR` holds the view and prepare, the seeded
`ACCOUNTING_APPROVER` the view and approve, and the administrators all three.

- **Maker, checker and reverser are different people.** The approver is neither the creator nor
  the submitter (`accounting.appropriation_self_approval`, 403); a reversal is by none of the
  creator, submitter or approver (`accounting.appropriation_self_reversal`, 403).
- **Amount limits apply** (unlike an opening): approval checks the `JOURNAL_APPROVE` limit and
  reversal the `JOURNAL_REVERSE` limit, on the journal's total.
- **The statutory minimum is the pack's** and cannot be overridden by any permission. Every
  refusal by maker-checker, permission or limit is recorded `DENIED`, with its code and never an
  amount or reason.

## Default Role Bundles

Organisation approval creates the organisation-local system roles in **Kotlin**, not in any
migration: `JooqOrganisationBranchProvisioningStore.createDefaultRoles` grants each bundle's
codes. The non-administrator bundles are the explicit lists in `OrganisationBootstrapDefaults`, and
`TENANT_ADMIN` is derived from the catalogue (every `ACTIVE` code with
`grant_scope = 'TENANT'`). The role codes below therefore appear in no migration, and — as
everywhere else in the platform — runtime authorization never evaluates one of them.

The accounting codes each default role receives:

- **`TENANT_ADMIN`** — **every accounting code**, all 28, because an administrator role holds every
  permission of its scope and every accounting code is tenant scope: the 19 configuration and
  oversight codes (`gl_account.*`, `fiscal_period.view`/`open`/`close`, `journal.view`,
  `posting_rule.*`, `reconciliation.view`/`run`, `accounting_report.view`/`export`) **and** the
  maker and checker codes `journal.create_manual`, `journal.submit`, `journal.approve`,
  `journal.reverse` and `reconciliation.resolve`, **and** the four break-glass codes
  `fiscal_period.reopen`, `fiscal_period.lock`, `journal.post_prior_period`,
  `accounting_draft.cancel` and `opening_balance.reverse`. Holding both sides
  of an approval is safe because separation of duties is enforced by actor identity at the
  transition, not by splitting permissions (see the class comment of
  `AccountingSeparationOfDutiesPolicyTests`): the administrator cannot approve what it prepared, and
  the break-glass codes keep their audited, lock-checked enforcement. This replaces the earlier
  "safe-by-default" posture, which withheld seven codes from an administrator who could grant them
  to itself anyway through `role.assign_permission`.
- **`TENANT_AUDITOR`** — read-only across the platform, including the six accounting reads:
  `gl_account.view`, `fiscal_period.view`, `journal.view`, `posting_rule.view`,
  `reconciliation.view`, `accounting_report.view`. It does **not** receive
  `accounting_report.export`: an auditor may read financial data inside the platform's audit trail
  without being able to take it out.
- **`BRANCH_MANAGER`** — one accounting code, `accounting_report.view`, **effective** for its own
  `ACTIVE` branch through the branch-aware report reads (#52): a role assignment at that branch
  reads that branch's reports (`branch_id` required) and nothing wider, and a tenant-wide
  assignment of the role reads the tenant's. No migration was needed.
- **`BRANCH_OPERATOR`** — no accounting codes at all.
- **`ACCOUNTING_OPERATOR`** — the maker. Prepares and submits, never approves: `gl_account.view`,
  `gl_account.create`, `gl_account.update`, `gl_account.submit`, `fiscal_period.view`,
  `journal.view`, `journal.create_manual`, `journal.submit`, `posting_rule.view`,
  `posting_rule.create`, `posting_rule.update`, `posting_rule.submit`, `reconciliation.view`,
  `reconciliation.run`, `accounting_report.view`, `accounting_report.export` — plus the session
  codes `auth.select_organisation`, `auth.select_branch` and `iam.profile.read`.
- **`ACCOUNTING_APPROVER`** — the checker. Approves and posts, never prepares: `gl_account.view`,
  `gl_account.approve`, `gl_account.deactivate`, `fiscal_period.view`, `fiscal_period.open`,
  `fiscal_period.close`, `journal.view`, `journal.approve`, `journal.reverse`, `posting_rule.view`,
  `posting_rule.approve`, `reconciliation.view`, `reconciliation.resolve`,
  `accounting_report.view` — plus the same three session codes. It does not receive
  `accounting_report.export`, which stays with the maker and the administrator, nor
  `fiscal_period.lock` (#364): it may close a period, which a reopen can undo, but not finalise
  one. Its codes are unchanged by `V41`; until `V41` a lock was authorised by `fiscal_period.close`,
  which is why this role could freeze a tenant's books (SEC-03). `GL_ACCOUNT_DEACTIVATE` and
  `JOURNAL_REVERSE` stay: both are two-actor acts against the record's own maker, the checker's
  ordinary work rather than break-glass.

**Period-end revaluation (`V54`, #445, ADR 0055).** `fx_revaluation.run` requires
`fx_revaluation.view`, `gl_account.view` and `journal.view` (ADR 0030) and is `MEDIUM`, not `HIGH`
(the audit-coverage ratchet failed a `HIGH` code with no audit call site when `V54` landed; the run
service now has one, `fx_revaluation.run`, so a forward migration may raise it, which is an owner
decision). The administrators and the seeded `ACCOUNTING_APPROVER` hold both codes, **no other
bundle does**. `FxRevaluationService` checks `fx_revaluation.view` for the preview, the run listing
and a run's detail and `fx_revaluation.run` for the run. Running a revaluation carries the right to
post `REVALUATION` journals into the period being revalued without `journal.post_prior_period` (ADR
0055 decision 6; the engine waives the break-glass gate for that entry type alone, and the period is
still locked `FOR SHARE` and must be `OPEN`). The `FX_REVALUATION` account takes no manual journal and no posting rule
(422 `accounting.fx_revaluation_account_restricted`), and the `FX_REALISED` account (#489, ADR
0058) takes only the engine's derived line and a reversal's mirror of it (422
`accounting.fx_realised_account_restricted`); `V57` adds no permission.

**The year-end close (`V58`, #370, ADR 0059)** adds no permission, table or grant. It runs under
`fiscal_period.close` (the direct close or a request's approval, with ADR 0048's second person) and
the readiness policy, which are the authority for the `CLOSING` journals it posts: the engine waives
the backdate break-glass, the session-branch match and branch postability for that entry type alone,
and refuses a `CLOSING` request from any module but accounting. `YearEndCloseRuleTests` keeps
`YearEndCloseService` to the period lifecycle's close. The preview reads under
`fiscal_period.view`. Reopening a final period stays the `fiscal_period.reopen` break-glass act.

**Reference exchange rates and the tolerance (`V53`, #444, ADR 0054).** The administrators hold all
five codes (V23's rule). `ACCOUNTING_OPERATOR` gets `exchange_rate.view` and `exchange_rate.propose`
and `ACCOUNTING_APPROVER` gets `exchange_rate.view` and `exchange_rate.approve`. **No non-admin
bundle holds a tolerance code**: loosening the band is an administrator's act. Every act is a
person's and a second person decides: the proposer never approves or rejects (403
`accounting.exchange_rate_self_approval`, `accounting.exchange_rate_tolerance_self_approval`), only
the proposer withdraws, and a tolerance approved over an earlier approved one is not approved by the
person who approved the earlier (403 `accounting.exchange_rate_tolerance_retirer_is_approver`). A
refusal is recorded `DENIED` through `AuditService.recordIndependently`, a rejection needs a reason
(at most 500 characters) and the audit rows hold no rate, band or reason.

`IAM_ADMIN` receives no accounting codes (it gained `branch.view` in `V23`): identity administration
and financial operations are separate concerns, and an IAM administrator who needs ledger access
should be granted an accounting role rather than have one silently folded into theirs.

## Period close, its override and the calendar reads (#363)

Closing a period needs `fiscal_period.close` and, since #363, the books must be ready to close (see
[accounting dates and
periods](../architecture/accounting-dates-and-periods.md#closing-a-period-363)). Closing **before
the period's last day** is an explicit override (`closeBeforePeriodEnd`) that needs the same
`fiscal_period.close`, and it is audited: the `CLOSE` row carries `periodEndOverridden`. Since #364
**every** close needs a non-blank reason, not only an early one, and a person (see "Separation of
duties"). Locking a closed period needs `fiscal_period.lock` (`V41`), a break-glass code; the
close-request pair remains a follow-up. Creating years and periods needs `fiscal_period.open`.
Listing years and periods, a year's derived status and a close's recorded proof need
`fiscal_period.view`; the proof holds amounts, so it is read through accounting permissions and
never through `audit.view`.

## Break-Glass Permissions

Break-glass codes are enforced through a separate port method,
`AccountingPermissionGuard.requireBreakGlassPermission`, which does **not** honour the platform's
system-actor short-circuit. Their use is audited at the point of enforcement, and a build rule
fails if enforcement and audit are ever separated. See
`docs/architecture/accounting-dates-and-periods.md` for the reasoning.

That method also reads **no cache and takes a lock**. It resolves one code through
`PermissionResolutionQueries.lockedBreakGlassGrant`, which holds every row the answer rests on
`FOR SHARE` until the caller's transaction commits, so a revocation committed while a backdated
posting is in flight either waits for it or aborts it. Until issue #123 it resolved through the
cache-first `EffectivePermissionResolver` from inside the posting's `SERIALIZABLE` transaction,
where a cache hit answered from before the revocation and a cache *miss* — which revoking produces,
because revoking evicts — fell through to a database read taken from the posting's pre-revocation
snapshot. Ordinary `requireTenantPermission` checks are unchanged and keep the cache; the asymmetry
is argued in
[ADR 0026](../adr/0026-real-time-gates-on-the-serializable-posting-path.md).

Four codes are classified break-glass and appear in **no non-admin default tenant role bundle**
(`TENANT_ADMIN`, the bootstrap `local-admin` and `PLATFORM_SUPER_ADMIN` are administrator roles and
hold every code of their scope, break-glass included):

- `fiscal_period.reopen` — reopening a closed accounting period.
- `fiscal_period.lock` — permanently locking a closed period (`V41`, #364). Nothing transitions out
  of `LOCKED`, so the code that gates it is break-glass even though its risk level is `HIGH`.
- `journal.post_prior_period` — posting into a period earlier than the business date.
- `accounting_draft.cancel` — cancelling a GL account or manual-journal `DRAFT` whose author can no
  longer act (`V45`, #390). A draft is its author's alone (#364), and this is the one act that
  overrides that rule, so only the administrators hold it. It requires `gl_account.view` and
  `journal.view`, and is checked by `GlAccountLifecycleService.cancelStranded` and
  `ManualJournalService.cancelStranded`, and by the same method of the opening-balance and surplus
  appropriation preparation services, through
  `AccountingControls.requireStrandedDraftCancellation` (the break-glass check, the person rule,
  a mandatory reason of at most 500 characters). Those two services also ask for
  `opening_balance.view` or `appropriation.view`, because they answer with the whole record. A
  stranded `PENDING_APPROVAL` draft is first
  rejected back to `DRAFT` by an ordinary checker. A
  cancelled GL account frees its code and releases any control classification; the record is the
  aggregate's `CANCEL` transition-log row (with the reason) and one `HIGH` audit row
  (`gl_account.cancel_stranded` or `journal.cancel_stranded`) without free text. See
  [the ERD](../database/accounting-erd.md#a-stranded-draft-is-cancelled-by-an-administrator-390).

They are named by `AccountingPermissions.BREAK_GLASS`, and
`AccountingSeparationOfDutiesPolicyTests` asserts that **no non-admin default bundle**
(`TENANT_AUDITOR`, `IAM_ADMIN`, `BRANCH_MANAGER`, `BRANCH_OPERATOR`, `ACCOUNTING_OPERATOR`,
`ACCOUNTING_APPROVER`) intersects that set. The invariant used to read "no default bundle", and was
rewritten by the owner's rule that an administrator holds everything in its scope (`V23`):
withholding the codes from an administrator who can grant them to itself through
`role.assign_permission` was posture, not a boundary. They are granted to every other role
deliberately, per tenant, by an administrator making an explicit and audited decision — never
inherited by anyone who happens to hold an accounting role. Use is unchanged where it is enforced:
each is checked through `requireBreakGlassPermission` (no cache, a lock, no system-actor
short-circuit) and has an `AccountingAuditActions` entry, so every use lands in the audit trail, and
since #364 every refusal does too (a `DENIED` row naming the missing code). An administrator who
must not hold them narrows access with a direct `DENY` override or by not assigning the role.

- `opening_balance.reverse` — reversing a posted opening batch before the tenant trades (`V71`,
  #520). It is the only generic path back for an `OPENING` journal, which the generic reversal
  route refuses (`accounting.opening_journal_not_reversible`). Checked by
  `OpeningBatchPostingService.reverse` through `AccountingControls.requireBreakGlass` with a
  reason of 1-500 characters, and the approver of the batch may not reverse it
  (`accounting.opening_batch_self_reversal`).

## Bootstrap And Existing-Tenant Posture

**`PLATFORM_SUPER_ADMIN`** keeps the entire catalogue. V2's superset grant was a set-based
`INSERT … SELECT … FROM permission` that ran once, at V2, so it cannot pick up codes added later;
`V5` repeats the same set-based grant for its own 26 codes, and asserts in a post-condition block
that no catalogue row is left ungranted. `V23` re-asserts every `ACTIVE` code, and
`SeededRolesDriftTests` fails the build if a later migration leaves one ungranted to
`PLATFORM_SUPER_ADMIN` or `local-admin`; a later migration must copy `V23`'s step 1a and step 2 so
every tenant's `TENANT_ADMIN` receives it too (a tenant that misses one fails closed).

**`PLATFORM_SUPPORT` receives no accounting code.** Platform staff must not be able to read
tenant financial data by default. A support-escalation path into a tenant's ledger is a separate,
audited decision, not a side effect of holding the support role. (`V23` gave it the non-financial
platform reads and the permission to enter the PLATFORM organisation; none of them is accounting.)

**The bootstrap `local-admin` role** received exactly ten tenant-configuration codes from `V5`
(`gl_account.*`, `fiscal_period.view`/`open`, `posting_rule.view`, `accounting_report.view`) so a
fresh deployment could set up a chart of accounts and open a fiscal period. **`V23` completes it:**
it now holds every accounting code, break-glass included, like every tenant administrator. This
makes `local.admin` and `local.checker` full administrators of `FINAXIS-LOCAL`; a production
deployment must rotate or deactivate them (see
[production hardening](production-hardening.md)).

`gl_account.approve` is included on purpose.
`V4__grant_local_admin_invite_approve_and_seed_checker.sql` already seeded a second bootstrap
actor, `local.checker`, holding the same `local-admin` role, precisely because `local.admin` cannot
approve its own work. Granting approval here makes the maker-checker chart-of-accounts flow
exercisable out of the box with two distinct actors — which is exactly the gap `V4` existed to
close. Withholding it would have reintroduced that gap for accounting.

### Existing Tenants

Being honest about the limit: `grantPermissions` runs only inside `createDefaultRoles`, which is
called only from `OrganisationProvisioningService.approveProvisioning`, so a tenant approved before
a change does not receive it. **`V23` is the backfill for the administrator roles**: it
grants every existing tenant's seeded `TENANT_ADMIN` (and `local-admin`) every `ACTIVE` tenant-scope
code it lacks, so the accounting maker, checker and break-glass codes reach existing administrators.
The other seeded bundles receive only the additions listed in `V23`'s header. A tenant-customised
role is never touched.

Before `V23` that was not a live problem. The only `ACTIVE` organisations in any deployment were
`PLATFORM` (seeded by `V2`) and `FINAXIS-LOCAL` (seeded by `V3`), and `V5` handled both
explicitly — the platform superset grant for the first, the ten configuration codes on
`local-admin` for the second.

The general mechanism for a genuinely multi-tenant future is an idempotent,
platform-permission-gated `reseedOrganisationDefaults(organisationId)` command that re-invokes the
already-idempotent `createDefaultRoles`. That command is a follow-up, not part of issue #34, and it
is the right shape because `createDefaultRoles` already upserts the role and already grants
`ON CONFLICT DO NOTHING`, so re-running it is safe by construction.

Two alternatives were rejected:

- **A SQL backfill in `V5`.** It would have to create the organisation-local roles in SQL for every
  existing tenant, duplicating `OrganisationBootstrapDefaults` in a second place. That is the exact
  defect [ADR 0010](../adr/0010-greenfield-migration-reset-and-schema-rewrite.md) records: a
  migration granting to a role no migration creates, or naming a permission that was never seeded,
  silently grants nothing and nobody notices until an authorization check fails in production.
- **A Kotlin startup backfill.** Mutating authorization data at boot is invisible (it happens with
  no request, no actor and no audit context), effectively untestable in the form operators would
  actually run, and impossible to gate behind a permission because there is no principal.

## Runtime Enforcement

Accounting extends the vocabulary, and it adopts the central view-coupling check of
[ADR 0030](../adr/0030-mutation-permission-implies-view-permission.md) (decision 4):
`AccountingPermissionGuardAdapter` requires **a mutation code and every view code the catalogue
pairs with it** (`permission_view_requirement`; for accounting, the view of the same resource, so
`gl_account.create` needs `gl_account.view`, `journal.approve` needs `journal.view`, and so on) at
the same scope. A caller names only the mutation code and the adapter adds the views, so the first
accounting route inherits the rule and no service can forget it. A holder of the mutation without
the view is refused with `403 forbidden` and a detail that names the first missing code (`Missing
permission: gl_account.view.`, the mutation code first), before the service reads or writes
anything. The break-glass check applies the same rule: `journal.post_prior_period` needs
`journal.view` and `fiscal_period.reopen` needs `fiscal_period.view`, each decided by the same
locked, uncached read as the code itself, so a background identity is held to it too. The seeded
accounting roles already hold the views (`ACCOUNTING_OPERATOR`, `ACCOUNTING_APPROVER`, the
administrators); a custom role that holds an accounting mutation without its view is refused until
the view is added. See "Mutation-time check" in the [authorization model](authorization-model.md).
Reads follow the same discipline when accounting gains inbound adapters: a web adapter may call a
query service only through a method marked `@GatedRead`, and may depend on a platform type outside
the web layer only if it is a governed `*Service` or a plain value, so a store, a
reader class or any other bean is refused. The ledger and financial-statement reads
(`LedgerReportingService`, `FinancialStatementService`) already carry the marker, and
`PermissionFreeReadRuleTests` checks that each asks a `*PermissionGuard` (here
`AccountingPermissionGuard`) before its first store call. The rule selects query services by
package and name (`application.query`, `application.reporting`, `*QueryService`), so a new
accounting read elsewhere needs that selection extended. Those methods take a query object
carrying `actorId`, not a `FoundationCaller`, so the "takes the caller" clause (lifecycle and IAM
query packages) does not apply to them.

- Controllers use permission authorities for coarse gates
  (`@PreAuthorize("hasAuthority('gl_account.view')")`, `@authz.hasPermission(...)`).
- Application services enforce resource-specific authorization through `AuthorizationService`, and
  every endpoint must carry an explicit application-layer permission check.
- Effective permissions resolve per membership and selected branch exactly as documented in
  [authorization model](authorization-model.md); branch-scoped role grants apply only when that
  branch is selected, except the branch-aware reads below (journals), which follow the grants on
  any `ACTIVE` branch whatever branch the session selected (ADR 0030 point 5).

**Known gap, not fixed by issue #34.** `AuthorizationService.can(principal, code, resourceRef)`
checks only that `principal.organisationId == resourceRef.organisationId`;
`ResourceRef.branchId`, `ResourceRef.warehouseId` and `ResourceRef.ownerId` are carried but never
read. Accounting will need real branch-scoped resource checks — a branch trial balance, a
branch-scoped manual journal — so a principal scoped to one branch cannot act on another branch's
ledger merely by holding the code at tenant scope. #34 changed no enforcement code. Since then
`requirePermissionWithViews` reads real branch visibility and the tenant lookup's
`branchBelongsTo` validates a branch against its organisation, and the journal and report reads
below call `AccountingPermissionGuard.requireBranchPermission`; any other branch-scoped route must
add the check and its test.

**Journal reads are branch-aware** (#52, ADR 0051 decision 9, ADR 0030 point 5).
`GET /api/v1/accounting/journals` (search), `/{id}`, `/by-number/{entry_number}` and
`/{id}/lineage` carry no `@PreAuthorize` view gate and authorise in `JournalAccess` and
`JournalQueryService`, with `journal.view`:

- A holder of `journal.view` tenant-wide sees every journal of the tenant. An unknown id or number
  is a 404 `accounting.journal_not_found`, and an unknown `branch_id` filter a 422
  `accounting.branch_not_in_organisation`.
- A holder at one branch sees that branch's journals only while the branch is `ACTIVE`. The
  decision is made from the grants **before any store read**
  (`AccountingPermissionGuard.branchVisibility`, backed by the same `branchIdsGranting` rule as the
  lifecycle guard): a caller who holds `journal.view` nowhere is refused at once, and otherwise the
  detail, number and lineage lookups are restricted in the query to `branch_id IN (visible
  branches)`, so the store never answers for a row the caller may not see and a branchless journal
  is invisible to a branch-scoped caller. The search then needs `branch_id`, checked
  (`requireBranchPermission`) **before** the branch is validated against the tenant, so a
  branch-scoped caller learns nothing about which branches exist.
- Reads follow the grants, not the selected session branch: a branch-scoped reader whose session is
  selected on another branch (or none) still reads the branch it holds the view on, and still not
  the other (`JournalApiIntegrationTests`).
- For a branch-scoped caller an unknown id, another branch's journal, a branchless journal, a
  suspended branch and the unfiltered search are **one identical 403**
  (`Missing permission: journal.view.`).
- A lineage names, by id only and with no content, the posting request that corrects or was
  corrected by the one read, and the journal that reverses or is reversed by the journal read; such
  an id may belong to another branch. Following it is a read of its own and is checked on its own.
- Effect on `BRANCH_MANAGER`: none from the journal reads. The seeded bundle holds
  `accounting_report.view` and not `journal.view`; the report reads below make its
  `accounting_report.view` effective, and a custom role holding a branch-scoped `journal.view` is
  what these reads serve.
- The reversal stays tenant-wide: `journal.reverse` is checked by the posting engine and the session
  branch must equal the journal's (`accounting.reversal_branch_mismatch`).

**Report reads are branch-aware** (#52, ADR 0051 decision 9, owner decision Q1).
`GET /api/v1/accounting/reports/**` (trial balance, account ledger, roll-up, balance sheet, income
statement) carry no `@PreAuthorize` view gate, and the report services (`LedgerReportingService`,
`FinancialStatementService`) ask `accounting_report.view` through a private
`requireReportView`: with a `branch_id`, `requireBranchPermission` at that branch (a tenant-wide
grant satisfies it for any branch, a branch-scope grant only for its own `ACTIVE` branch); without
one, the tenant-wide check. It runs **before** the branch is validated against the tenant, so:

- a tenant-wide reader sees any branch of the tenant, or the whole tenant, and gets 422
  `accounting.branch_not_in_organisation` for a branch the tenant does not have;
- a branch-scoped reader (the seeded `BRANCH_MANAGER` at its branch included) reads its own branch's
  reports with `branch_id`, and gets one identical 403 (`Missing permission:
  accounting_report.view.`) for an unknown branch, another branch, a suspended branch and the
  unfiltered, tenant-wide report;
- reads follow the grants, not the selected session branch, and the figures of a branch report are
  that branch's alone (`ReportApiIntegrationTests`, with a real seeded `BRANCH_MANAGER` grant).

A ledger page's cursor is sealed and bound to the **actor**, the account, the branch and the window
(`LedgerPageCursors`), and a sub-ledger statement's page token is bound to the actor as well
(ADR 0051 decision 11): a token issued to one actor is refused for another.

**Reconciliation routes are tenant-wide and view-gated** (#52, ADR 0051 decision 9). The run,
the runs listing, the sign-off and the rebuild history keep `@PreAuthorize` on
`reconciliation.run`, `reconciliation.view`, `reconciliation.resolve` and `reconciliation.view`,
and the services check the same code with its paired views (a missing one is the named 403). The
run body has no tolerance and no identity (an unknown field is 400 `invalid_json`): the tolerance
is policy and is reported on the evidence row. The sign-off keeps the separation of duties above
(not the runner, never a system actor, a reason of at most 500 characters), each refusal audited
`DENIED` with its code and no text. The runs listing is `@GatedRead`, asks the guard before any
store call, and answers 404 for an account the tenant does not have.

## Tests

| Test | What it guards |
| --- | --- |
| `AccountingPermissionCatalogueTests` | The 28 codes (26 from `V5`, `fiscal_period.lock` from `V41`, `accounting_draft.cancel` from `V45`) exist, are `ACTIVE`, agree with `AccountingPermissions` in both directions, occupy a contiguous `41000000-…01`–`…28` block, collide with no foundation code, are fully held by `PLATFORM_SUPER_ADMIN`, are entirely absent from `PLATFORM_SUPPORT`, and all appear on `local-admin` (`V23`) |
| `AccountingSeparationOfDutiesPolicyTests` | The dedicated maker and checker roles hold opposite sides of every approval pair, no non-admin default bundle carries a break-glass code, `fiscal_period.lock` included (the administrator holds them), both accounting roles are provisioned at organisation approval, and every code named by a default bundle exists and is `ACTIVE` |
| `StrandedDraftCancelPermissionMigrationTests` | `V45` seeds `accounting_draft.cancel` once with its kind, scope and both views, grants it to every seeded administrator and to nobody else (the seeded accounting maker and checker stay without it), makes `uq_gl_account_organisation_code` a partial index excluding `CANCELLED`, widens `chk_gl_account_status`, and is re-runnable |
| `StrandedDraftCancellationIntegrationTests` | An administrator cancels a stranded GL account or manual-journal draft (log row, `HIGH` audit row, code, control class and parent freed); the checker, the author and the system actor are refused, a missing reason is refused, each `DENIED`; only a `DRAFT`; the author's own rules are unchanged; the cancel commits with its records or not at all |
| `FiscalPeriodLockPermissionMigrationTests` | `V41` seeds `fiscal_period.lock` once with its kind, scope and view, grants it to every seeded administrator and to nobody else (a seeded `ACCOUNTING_APPROVER` holding close stays without it), and is idempotent |
| `ChartOfAccountsSeparationOfDutiesIntegrationTests`, `FiscalPeriodSeparationOfDutiesIntegrationTests` | The #364 controls: author-only drafts, author and submitter refused, fail-closed approval, sentinel refusals, the mandatory close reason, the lock code (and the default checker refused it), the closer refused under the lock against a concurrent re-close, and the `DENIED` rows |
| `AccountingCallerContextRuleTests` | Accounting inbound adapters build commands only from the ambient context (proved to bite on a fixture), and every state-changing accounting service depends on the reconciliation |
| `HighRiskOperationAuditCoverageTests` | Every HIGH/CRITICAL catalogue code maps to an audited action, every mapped action is reachable from production, and the `pendingEnforcement` ratchet is empty (ceiling 0), so every mapped HIGH/CRITICAL action has a call site (`accounting_report.export` is MEDIUM and outside the map) |
| `AccountingPermissionEnforcementCoverageTests` | Every accounting permission constant is passed to a recognised permission guard by production accounting code (the `AccountingPermissionGuard` methods, `AccountingControls.requireBreakGlass` and the two `move` helpers that forward to them; a mention in a comment, a list, a log line, a comparison or an assignment does not count, #405), or is on the allow-list of knowingly unenforced codes with a reason and #52 (today only `accounting_report.export`); an allow-listed code that gains a check fails the test until its entry goes |
| `AccountingMutationViewCouplingIntegrationTests` | An accounting mutation without its view is refused with the view named, the mutation code is named first, nothing is written, a branch-scoped check needs the view at that branch, and a break-glass code is held to the same rule |
| `FoundationSeedDataTests` | The exact 88-code catalogue, no duplicates, `local-admin` holding every `ACTIVE` tenant-scope code, and the exact `PLATFORM_SUPPORT` set |

The migration also enforces its own invariants in `DO $$` blocks — pre-conditions (the two platform
roles are `ACTIVE`, the `V3` bootstrap role is `ACTIVE`, `PLATFORM_SUPER_ADMIN` is not already
missing a permission, no accounting row pre-exists) and post-conditions (26 seeded, nothing
ungranted on `PLATFORM_SUPER_ADMIN`, exactly ten grants on `local-admin`; `V5` is frozen, `V23`
asserts its own, completer, set). A mistake therefore
surfaces on deployment in every environment, not only in CI.

## Related Documents

- [Authorization model](authorization-model.md) — the platform-wide permission and role model.
- [ADR 0021](../adr/0021-accounting-permission-catalogue-and-privileged-operations.md) — the
  decision record behind this catalogue.
- [ADR 0020](../adr/0020-immutable-ledger-and-reversal-only-correction.md) — why an
  approved-but-unposted journal has no place in the model.
- [ADR 0010](../adr/0010-greenfield-migration-reset-and-schema-rewrite.md) — the seed-data defect
  this posture is designed to avoid repeating.
- [Accounting module boundary](../architecture/accounting-module-boundary.md) and
  [accounting foundation](../architecture/accounting-foundation.md) — where the accounting module
  starts and stops.
- [Accounting schema](../database/accounting-erd.md) — the designed, not-yet-created tables these
  codes will gate.
- [Audit logging](audit-logging.md) — how the audit actions in `AccountingAuditActions` will be
  recorded.
