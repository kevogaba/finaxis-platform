# Accounting Schema

This document is the database-design authority for accounting. Issues #36, #40, #44, #46 and #47
implement it: if implementation proves a change is required, change this document first, record
why, then write the forward-only migration.

The five tables issue #36 created, the three tables issue #40 created, the four tables issue #44
created, the evidence table issue #46 created, the three manual-journal tables issue #48 created,
issue #47's projection and the two operator-evidence tables issue #387 created are all specified
below to column, constraint and index level, so each migration is a transcription rather than a
design exercise. An earlier revision of this document promised that an implementing agent *"never
has to invent a table, a column or a constraint"* while carrying no column definitions for any
table, which made the promise false for the first issue that tried to keep it. A later revision kept
issue #47's projection at relationship level only; the Phase E design change brought it to column
level before its migration was written, which is the order this document asks for everywhere else.

Read it with [the accounting foundation](../architecture/accounting-foundation.md), which holds the
invariants and the benchmark reasoning, and with
[the foundation schema](foundation-schema.md), whose conventions every table below inherits.

`V6` is the first accounting migration. The later ones take the next free version **at
implementation time** — never assume the numbers below, and check `db/migration` rather than this
sentence.

| Migration | Contents | Issue |
| --- | --- | --- |
| `V6` | `accounting_fiscal_year`, `accounting_fiscal_period`, `gl_account`, two transition logs | #36 |
| `V7` | `posting_request`, `journal_entry`, `journal_line`, and the `reference_sequence` backfill | #40 |
| `V8` | `posting_rule`, `posting_rule_version`, `posting_rule_leg`, one transition log, and the `posting_request` rule-version foreign key | #44 |
| `V9` | `gl_account.is_control_account` and `control_subledger_kind`, `control_account_reconciliation_run`, `idx_journal_line_subledger` | #46 |
| `V10` | `manual_journal`, `manual_journal_line`, one transition log | #48 |
| `V11` | `uq_gl_account_control_kind` replacing `idx_gl_account_control` | #91 |
| `V12` | `manual_journal.external_reference` | #92 |
| `V13` | `fn_journal_line_append_guard` and `trg_journal_line_append_guard` on `journal_line` — **dropped by `V50`**, see [the line-count key](#the-line-count-key-v50) | #95 |
| `V14` | `gl_account_daily_balance`, `idx_journal_entry_business_date` and `idx_gl_account_daily_balance_watermark` | #47 |
| `V15` | `idx_journal_line_branch_account_date` | #49 |
| `V16` | `COMMENT ON COLUMN posting_request.request_fingerprint`, superseding `V7`'s comment, which listed the resolved legs | #128 |
| `V17` | `chk_posting_rule_version_status` widened for `CANCELLED` | #127 |
| `V40` | `journal_entry.branch_key` and `journal_line.branch_key`, `uq_journal_entry_line_agreement`, `fk_journal_line_entry_agreement` (replacing `fk_journal_line_entry`), `chk_journal_line_same_currency_identity` and the two `*_branch_not_nil` checks — see [header agreement](#header-agreement-and-the-journal-proofs-v40) | #360 |
| `V43` | `gl_account_daily_balance_rebuild` and `manual_journal_revision`, both append-only to the application role — see [the issue #387 tables](#column-definitions-for-the-issue-387-tables) | #387 |
| `V45` | `chk_gl_account_status` widened for `CANCELLED`; `uq_gl_account_organisation_code` rebuilt as a partial unique index excluding `CANCELLED`; the `accounting_draft.cancel` permission — see [stranded drafts](#a-stranded-draft-is-cancelled-by-an-administrator-390) | #390 |
| `V46` | `fn_journal_entry_balanced` and the deferred constraint trigger `trg_journal_entry_balanced` on `journal_entry` — see [commit-time balance](#commit-time-balance-v46) | #361 |
| `V47` | `fiscal_period_close_request`, its partial unique index and the application role's grants — see [the issue #379 table](#column-definitions-for-the-issue-379-table) | #379 |
| `V48` | `gl_account.currency_code` and `designation` with their constraints, `manual_journal_line`'s conversion pair, the account-currency foreign key replacing `fk_journal_line_account`, and the agreement key rebuilt without the line's currency — see [per-account currency](#per-account-currency-and-declared-rates-v48-122) | #122 |
| `V49` | `idx_manual_journal_organisation_posting_date`, a partial index backing the manual-journal list's `posting_date` filter | #438 |
| `V50` | `journal_line.entry_line_count`, `chk_journal_line_number_within_count`, the agreement key rebuilt with the declared line count, and **the drop of `trg_journal_line_append_guard` and `fn_journal_line_append_guard`** — see [the line-count key](#the-line-count-key-v50) | #419 |
| `V51` | `gl_account_daily_balance`'s own-currency columns, their CHECKs and the account-currency foreign key replacing `fk_gl_account_daily_balance_account` — see [own-currency balances](#issue-443-own-currency-balances-v51) | #443 |
| `V52` | `uq_gl_account_control_kind` rebuilt over class **and currency**, so a control account may be foreign (ADR 0056) | #446 |
| `V53` | `exchange_rate`, `exchange_rate_tolerance` and the five `exchange_rate*` permissions | #444 |
| `V54` | `gl_account.is_monetary`, the `FX_REVALUATION` designation, the zero foreign line, the `REVALUATION` type, `fx_revaluation_run`, `fx_revaluation_line` and two permissions | #445 |
| `V55` | `posting_rule_leg.is_rounding`, its shape CHECK and unique index | #447 |
| `V56` | `gl_account.balance_watch`, `balance_watch_threshold` and two permissions | #449 |
| `V57` | the `FX_REALISED` designation, `journal_line.market_functional_amount` and the two `settles_at_carrying` flags | #489 |
| `V58` | the `RETAINED_EARNINGS` designation and the `CLOSING` entry type | #370 |
| `V69` | `gl_account_mapping_set`, `gl_account_mapping`, their transition log, `posting_rule_leg.account_role`, `posting_request.gl_account_mapping_set_id` and three permissions | #518 |
| `V70` | the `INTER_BRANCH` designation, the per-branch journal key replacing `uq_journal_entry_posting_request` and `journal.post_inter_branch` | #519 |
| `V71` | `opening_balance_batch`, `opening_balance_line`, the batch's transition log, the `OPENING` entry type and four permissions | #520 |
| `V72` | `reporting_line` and `gl_account_classification` | #521 |
| `V73` | `chart_template`, `chart_template_account`, `chart_template_adoption` and its transition log, and two permissions | #523 |
| `V74` | the `STATUTORY_RESERVE` designation, the `APPROPRIATION` entry type, `surplus_appropriation`, its lines and transition log, and three permissions | #524 |
| `V75` | data only: the reporting lines and the provisional chart templates of the four packs | #525 |
| `V130` | the `ACCRUAL` entry type (its tables are the `deposits` module's) | #592 |
| `V131` | the appropriation line `DEPOSIT_INTEREST` (its tables are the `deposits` module's) | #593 |
| `V113` | the designations `RECEIPTS_CLEARING`, `PAYOUTS_CLEARING` and `CASH_OVER_SHORT` (its tables are the `payments` module's) | #568 |
| `V125` | `exchange_rate`: the status `REVOKED`, its columns and `superseded_by_rate_id`; `exchange_rate_tolerance.retirement_reason` | ADR 0054 |

`V18`–`V39` are not accounting schema (branch, permission, audit and membership changes), and
`V59` and `V64`–`V68` are the regulatory module's. `V60` (change log) and `V61` (data keys) belong to
`common`, `V62` (business calendar) to `lifecycle` and `V63` (authority limits) to `iam`;
accounting writes `V60`'s log and checks `V63`'s limits. `V41` (the `fiscal_period.lock`
permission), `V42` (the application role's grants) and `V44` (schema ownership) add no accounting
table. All are described in `CLAUDE.md`.

Issue #34's permission migration carries no accounting tables — only reference data.

## Entity relationships

```mermaid
erDiagram
    ORGANISATION ||--o{ BRANCH : owns
    ORGANISATION ||--|| BUSINESS_DATE : has
    ORGANISATION ||--o{ REFERENCE_SEQUENCE : counts
    ORGANISATION ||--o{ ACCOUNTING_FISCAL_YEAR : owns
    ACCOUNTING_FISCAL_YEAR ||--o{ ACCOUNTING_FISCAL_PERIOD : divides
    ORGANISATION ||--o{ GL_ACCOUNT : owns
    GL_ACCOUNT ||--o{ GL_ACCOUNT : parents
    ORGANISATION ||--o{ POSTING_RULE : owns
    POSTING_RULE ||--o{ POSTING_RULE_VERSION : versions
    POSTING_RULE_VERSION ||--o{ POSTING_RULE_LEG : declares
    GL_ACCOUNT ||--o{ POSTING_RULE_LEG : targets
    ORGANISATION ||--o{ POSTING_REQUEST : scopes
    BRANCH ||--o{ POSTING_REQUEST : originates
    POSTING_RULE_VERSION ||--o{ POSTING_REQUEST : resolves
    POSTING_REQUEST ||--o| POSTING_REQUEST : corrects
    POSTING_REQUEST ||--o| JOURNAL_ENTRY : produces
    ACCOUNTING_FISCAL_PERIOD ||--o{ JOURNAL_ENTRY : contains
    BRANCH ||--o{ JOURNAL_ENTRY : books
    JOURNAL_ENTRY ||--o| JOURNAL_ENTRY : reverses
    JOURNAL_ENTRY ||--|{ JOURNAL_LINE : balances
    GL_ACCOUNT ||--o{ JOURNAL_LINE : accumulates
    BRANCH ||--o{ JOURNAL_LINE : books
    ACCOUNTING_FISCAL_PERIOD ||--o{ JOURNAL_LINE : contains
    GL_ACCOUNT ||--o{ GL_ACCOUNT_TRANSITION_LOG : changes
    ACCOUNTING_FISCAL_PERIOD ||--o{ FISCAL_PERIOD_TRANSITION_LOG : changes
    POSTING_RULE_VERSION ||--o{ POSTING_RULE_VERSION_TRANSITION_LOG : changes
    GL_ACCOUNT ||--o{ GL_ACCOUNT_DAILY_BALANCE : projects
    BRANCH ||--o{ GL_ACCOUNT_DAILY_BALANCE : partitions
    GL_ACCOUNT ||--o{ CONTROL_ACCOUNT_RECONCILIATION_RUN : proves
    ORGANISATION ||--o{ MANUAL_JOURNAL : owns
    MANUAL_JOURNAL ||--|{ MANUAL_JOURNAL_LINE : proposes
    GL_ACCOUNT ||--o{ MANUAL_JOURNAL_LINE : targets
    MANUAL_JOURNAL ||--o| JOURNAL_ENTRY : posts_as
    MANUAL_JOURNAL ||--o{ MANUAL_JOURNAL_TRANSITION_LOG : changes
    MANUAL_JOURNAL ||--o{ MANUAL_JOURNAL_REVISION : supersedes
    GL_ACCOUNT ||--o{ GL_ACCOUNT_DAILY_BALANCE_REBUILD : repairs
```

## Table classification

Two axes matter. **Authoritative** tables are the system of record; a **projection** is derived and
must be rebuildable from authoritative rows by a documented query. **Accounting-owned** tables are
created by accounting migrations; **product-owned-future** tables belong to modules that do not
exist yet, and accounting holds no foreign key into them.

| Table | Class | Ownership | Issue |
| --- | --- | --- | --- |
| `accounting_fiscal_year` | Authoritative | Accounting | #36 |
| `accounting_fiscal_period` | Authoritative | Accounting | #36 |
| `gl_account` | Authoritative | Accounting | #36 |
| `gl_account_transition_log` | Authoritative, append-only | Accounting | #36 |
| `fiscal_period_transition_log` | Authoritative, append-only | Accounting | #36 |
| `fiscal_period_close_request` | Authoritative, decision columns only updatable | Accounting | #379 |
| `posting_request` | Authoritative | Accounting | #40 |
| `journal_entry` | Authoritative, **no update, no delete** | Accounting | #40 |
| `journal_line` | Authoritative, **no update, no delete, no late append** | Accounting | #40 |
| `posting_rule` | Authoritative | Accounting | #44 |
| `posting_rule_version` | Authoritative | Accounting | #44 |
| `posting_rule_leg` | Authoritative | Accounting | #44 |
| `posting_rule_version_transition_log` | Authoritative, append-only | Accounting | #44 |
| `control_account_reconciliation_run` | Authoritative evidence | Accounting | #46 |
| `manual_journal` | Authoritative | Accounting | #48 |
| `manual_journal_line` | Authoritative | Accounting | #48 |
| `manual_journal_transition_log` | Authoritative, append-only | Accounting | #48 |
| `gl_account_daily_balance` | **Projection**, rebuildable | Accounting | #47 |
| `gl_account_daily_balance_rebuild` | Authoritative evidence, append-only | Accounting | #387 |
| `manual_journal_revision` | Authoritative, append-only | Accounting | #387 |
| savings, loan, share and teller positions | Authoritative | **Product-owned-future** | Out of Phase B |

*"No update, no delete"* is the accurate claim about the journal tables, not *"immutable"*. A
**new** `journal_entry` can always be inserted — a reversal is exactly that — and until `V13`
nothing stopped a **line** being added to a journal that had already committed. `V13`'s trigger
closed the second case and `V50`'s [line-count key](#the-line-count-key-v50) replaced it; the first
is the ledger working as designed. See
[audit columns and immutability](#audit-columns-and-immutability).

## Identifier conventions

Accounting inherits [the foundation conventions](foundation-schema.md) unchanged: `id UUID PRIMARY
KEY DEFAULT uuidv7()`, a client-suppliable `guid UUID NOT NULL DEFAULT uuidv7()` with a unique
constraint, and application-owned generation. There are no deltas. Every accounting table has both
columns; none of the `id`-less exceptions in the foundation schema apply here.

## Tenant isolation

Accounting follows the foundation's composite-foreign-key mechanism rather than relying on
application filtering alone:

- every accounting table carries `organisation_id UUID NOT NULL`. The entity tables reference
  `organisation (id)` directly; the append-only transition logs inherit the reference through
  their composite parent foreign key instead, exactly as the foundation's transition logs do, so
  the same guarantee is made once rather than twice;
- every reference to another accounting or foundation row is a composite foreign key on
  `(organisation_id, <parent_id>)`;
- every accounting table that is ever a parent declares
  `CONSTRAINT uq_<table>_organisation_id UNIQUE (organisation_id, id)` in the same `CREATE TABLE`,
  purely as that foreign key's target — exactly as `branch`, `role` and
  `user_organisation_membership` do.

A cross-tenant write then fails at the database even with an application bug.

`gl_account` is **tenant-scoped, never branch-scoped**: there is one chart of accounts per tenant,
and branch is a *dimension on the posting*, carried on `journal_entry` and `journal_line`.

## Settled design questions

Issue #36's first acceptance criterion is *"schema matches #30 ERD exactly **or** #30 is
deliberately updated first with the approved design change"*. Everything in this section takes the
second branch. Eight questions were settled here for issue #36, four more for issue #40, four for
issue #44, two for issue #46, and one for issue #48. Most
had no answer anywhere in the design record; two had answers that contradict each other; one had an
answer that was wrong. Each is settled before the migration exists, with the reasoning attached,
rather than decided by accident in SQL.

### Fiscal-period status is `FUTURE`, `OPEN`, `CLOSED`, `LOCKED`

Issue #36's text names three values. `FiscalPeriodStatus`, shipped by #35, declares four, and the
fourth is load-bearing rather than decorative: [the accounting
foundation](../architecture/accounting-foundation.md) states that a closed period may be reopened
and a locked one may not, and rejects Fineract's `acc_gl_closure` model *precisely* because it
cannot express that difference. `FiscalPeriodStateChangeGuard` already refuses every transition out
of `LOCKED`. A `CHECK` written to the three-value list would reject a row the shipped guard can
produce, so all four are adopted.

`FUTURE` is adopted for the same reason it exists in the enum: a period is provisioned before it is
postable, and without the state a calendar can only be materialised on the day it opens.

`SOFT_CLOSED` stays out, but not for the reason an earlier revision of this section gave. That
revision said the distinction was *"already expressed by `CLOSED` plus
`journal.post_prior_period`"*, which is false: `PostingPeriodResolver` rejects a `CLOSED` period
with `accounting.fiscal_period_closed` **regardless of permission**, and
`journal.post_prior_period` gates posting into an *earlier* period that is still `OPEN` — it is
not a key to a closed one. No permission posts into a closed period.

The correct reason is that `SOFT_CLOSED` would create a second, implicit reopening path. The
foundation makes reopening an explicit, audited, maker-checker transition; a state whose meaning
is *"closed unless you hold the right code"* lets a privileged caller post into a period nobody
reopened and no log row records. The capability it appears to add — a cut-off that ordinary users
respect while adjustments continue — is served by keeping the period `OPEN` and gating the
backdated posting, which is the mechanism that already exists and which leaves the period's status
honest.

An earlier revision of `FiscalPeriodPorts` justified excluding `SOFT_CLOSED` on the ground that
this document does not adopt it. That reasoning was sound and applied to only one state: `FUTURE`
appeared in no design record either. Both are now named here, so the enum and the authority agree.

### `accounting_fiscal_year` carries no status and no state machine

A year is a container. Its closure is exactly *"every one of its periods is `CLOSED` or `LOCKED`"*,
which is derivable from rows that already exist, cannot drift from them, and needs no second
source of truth. A stored year status would be a denormalisation of period state with no invariant
holding the two together.

Migration `V5` already reasons this way where it seeds the permission catalogue: the four
`fiscal_period.*` codes are shared by year and period *"because the year is a container and no
realistic role closes periods but not years"*. `fiscal_period.open` is described there as *"open a
fiscal year or period for posting"*. So a year-level operation is a bulk operation over period
transitions, each one logged in `fiscal_period_transition_log`, and no `fiscal_year_transition_log`
is needed.

This is also why the table classification below lists exactly two transition logs for #36.

### `gl_account` has no `REJECTED` state

Issue #36 sketches `DRAFT → PENDING_APPROVAL → ACTIVE → INACTIVE/REJECTED`; issue #38 sketches
rejection *"back to a safe editable state or `REJECTED`"*. The adopted set is
**`DRAFT`, `PENDING_APPROVAL`, `ACTIVE`, `INACTIVE`**, and rejection returns the account to `DRAFT`
with a `status_reason`.

The reason is a constraint interaction, not a preference. `account_code` is unique per
organisation. A terminal `REJECTED` row keeps its code forever, so the second attempt at the same
account cannot reuse it and the chart accumulates tombstones that block the codes an accountant
actually wants. Returning to `DRAFT` keeps the code with the work in progress, which is where it
belongs. The foundation FSMs set the precedent: `branch` and `organisation` both carry `DRAFT` and
`PENDING_APPROVAL` and neither has a rejected state.

Issue #38 implements the transition graph over this set.

### A stranded draft is cancelled by an administrator (#390)

#364 made a `DRAFT` GL account and a `DRAFT` manual journal their author's alone: only the author
amends or submits either. That left a draft whose author can no longer act (gone from the tenant,
suspended, revoked) stranded for good, and for a GL account worse than stranded: it keeps its
`account_code` under the tenant-unique key, and a draft child keeps its `ACTIVE` parent from being
deactivated (`hasLiveChildren`). The owner's decision on #390: **only an administrator may cancel
such a draft**, never another maker and never an ordinary checker.

- **One permission, `accounting_draft.cancel`** (`V45`, id `41000000-…-028`, `MUTATION`, `TENANT`
  scope, `HIGH`, requiring `gl_account.view` **and** `journal.view`), in
  `AccountingPermissions.BREAK_GLASS` and checked through the break-glass path, so no non-admin
  default bundle may hold it and a refusal is audited `DENIED`. `PLATFORM_SUPER_ADMIN`, every
  tenant's seeded `TENANT_ADMIN` and the bootstrap `local-admin` hold it (the `V23` rule); nobody
  else does.
- **A person, with a reason.** The system-actor sentinels are refused by the break-glass check,
  which runs first and has no system-actor exemption: a `MissingPermissionException` (403
  `forbidden`, `permissionCode = accounting_draft.cancel`) with a `DENIED` row.
  `AccountingControls.requireAccountableActor` (`accounting.system_actor_refused`) runs after it as
  defence in depth and is reached only if the break-glass check is ever weakened. A missing reason
  is refused through `AccountingControls.requireReason` (`accounting.draft_cancel_reason_required`),
  and a reason over 500 characters with `accounting.draft_cancel_reason_too_long`, the one bound
  every accounting reason shares (`AccountingControls.MAX_REASON_LENGTH`). Each `DENIED` row
  carries codes only.
- **`DRAFT` only.** A stranded `PENDING_APPROVAL` draft is first rejected back to `DRAFT` by an
  ordinary checker (with its own reason), then cancelled; `CANCELLED` is terminal in both graphs.
- **GL account: a new `CANCEL` transition, `DRAFT` → `CANCELLED`**, the fifth status
  (`chk_gl_account_status`, widened by `V45`). The account's author has no cancel of their own:
  their rules are unchanged. The account code is **freed**: `uq_gl_account_organisation_code` is a
  partial unique index `WHERE status <> 'CANCELLED'`, so the code can be created again, and the
  chart listing (`GlAccountStore.list`) and the code lookup (`findByCode`) skip `CANCELLED` rows,
  which keeps the listing's keyset over `account_code` total. The cancel also **releases a control
  classification** (`is_control_account = FALSE`, `control_subledger_kind = NULL`) in the same
  write, so `uq_gl_account_control_kind` and every reader that resolves "the control account of a
  class" never see a cancelled row; a draft has never posted, so the reason the class is otherwise
  held for the life of the row does not arise. A `CANCELLED` child is not live
  (`hasLiveChildren`), so it no longer blocks its parent's deactivation.
- **Nothing can lose a reference.** The row is never deleted, so every foreign key to it stays
  valid; and nothing that must point at a usable account can point at a draft: a parent must be
  `ACTIVE` (`accounting.gl_account_parent_not_active`), and a journal line, a posting-rule leg and a
  manual-journal line all require an `ACTIVE` account (`GlAccountPostingPolicy.requirePostable`). A
  reconciliation run may name a draft control account; its evidence keeps naming the cancelled row.
- **Manual journal: the existing `CANCEL` transition** (`DRAFT` → `CANCELLED`, already in
  `chk_manual_journal_status` since `V10`), now reachable by an administrator as well as by the
  maker, whose own cancel (`journal.create_manual`, maker only) is unchanged.
- **Records.** One transition-log row on the aggregate's own log (`CANCEL`, the administrator as
  `created_by`, the reason in `reason`), the reason also in `status_reason`, and one `HIGH` audit
  row, `gl_account.cancel_stranded` (`accountCode`, `status`, `reasonLength`) or
  `journal.cancel_stranded` (`reasonLength`), written in the cancel's transaction with no free text.
- **No HTTP route yet**: `GlAccountLifecycleService.cancelStranded` and
  `ManualJournalService.cancelStranded` are service entry points, as the rest of the accounting
  write side is until #52.

### `normal_balance` is stored, and constrained against `account_class`

Deriving it from `account_class` is correct for every ordinary account and wrong for every contra
account — an allowance for loan impairment is an `ASSET` whose balance is a credit, and a
microfinance chart has several. Storing it unconstrained loses a real invariant: nothing would stop
a liability being created with a debit normal balance.

So it is **generated**, not supplied. The side is a total function of two columns already on the
row — `(account_class implies debit) XOR is_contra_account` — so `normal_balance` is a stored
generated column and no caller can state it. A contra `ASSET` is therefore a credit by
construction, and the flag stays explicit, greppable and reportable.

An earlier draft of this section stored the column and policed it with
`chk_gl_account_normal_balance_class`, written as `is_contra_account OR normal_balance = …`. That
is a disjunction, so setting the contra flag did not *invert* the requirement, it **removed** it:
a contra `ASSET` with a `DEBIT` balance satisfied the check, which is precisely the row the rule
exists to reject. The lesson generalises past this column: where a value is fully determined by
others on the same row, storing it independently creates a second source of truth that a `CHECK`
can only police, and policing is the part that failed. Generate it instead. If an API ever accepts
an explicit `normal_balance`, it validates the caller's value against the generated one at the
boundary and never writes it.

A contra account is presented as a deduction from its own class, never as a balance of the
opposite class.

### Header versus postable is adopted, and the parent rule is a foreign key

`account_usage` is `HEADER` or `POSTABLE`. Fineract's `HEADER`/`DETAIL` naming is the benchmark;
`POSTABLE` is preferred because it names the capability the ledger actually tests, and it matches
the `accounting.account_not_postable` error code already published in `PostingErrorCodes`.

The rule *"only a header account may be a parent"* is enforced **by the database**, not by the
domain. `parent_account_usage` is a stored generated column that is `'HEADER'` whenever
`parent_account_id` is set and `NULL` otherwise, and the parent foreign key is composite over
`(organisation_id, parent_account_id, parent_account_usage)`. A row whose parent is postable has no
matching target, and — the part worth having — promoting a parent from `HEADER` to `POSTABLE`
while it still has children is rejected too. Because the column is generated, no application code
can forget to populate it.

Deeper hierarchy rules are not expressible in a constraint. Self-parenting is
(`chk_gl_account_not_own_parent`); longer cycles, depth and parent/child class compatibility belong
to `ChartHierarchyPolicy` in issue #37.

### Period bounds are stored at both ends

`start_date` and `end_date` are both stored. Deriving the end from the next period's start would
make `findCovering` a window function or a `LATERAL` join, and the whole locking protocol depends
on that lookup resolving to one row that can then be locked with a plain `SELECT … FOR SHARE`.
A derived end would also leave a fiscal year's final period unbounded.

Non-overlap is then a database guarantee rather than a consequence of the representation, which is
what issue #36 asks for explicitly.

### Reopening a period is gated by permission and by actor identity, not by a second code

[The accounting foundation](../architecture/accounting-foundation.md) requires maker-checker for
period close and reopen (`INV-10`). The permission catalogue seeded by `V5` gives fiscal periods
four codes — `view`, `open`, `close`, `reopen` — with **no** `submit`/`approve` pair, unlike
`gl_account.submit`/`gl_account.approve`. The catalogue is frozen, so a submit/approve workflow
would need a new code and a second permission migration.

It does not need one, and the reason is worth stating precisely, because "close, lock and reopen are
all privileged" reads as though all three take two actors and they do not.

A transition log records an act **after** it has happened, so it cannot gate the act that creates
it. A different-actor rule between two operations constrains the *second* one; there is no second
actor available for a first close without a `fiscal_period.close_request` code and a
submit-then-approve model, which the frozen catalogue does not allow. What `INV-10` is protecting is
that no single principal can, alone, produce a reporting state nobody else agreed to — and a close
is **reversible**. The steps that are not are `LOCKED`, which nothing transitions out of, and
`REOPEN`, which undoes a period that has already been reported. Both carry the different-actor rule
and the no-exemption break-glass check; a close is single-actor, audited at `CRITICAL` with the
actor's identity. (#379 adds the second actor on close as a per-tenant switch, without a new
code: a close request and its approval are told apart by identity, as reopen and lock are. See
[the issue #379 table](#column-definitions-for-the-issue-379-table) and ADR 0048.)
The foundation's `INV-10` table now says exactly this, and the platform's own
`user.invite`/`user.approve` precedent puts maker-checker on the committing step rather than on
every step leading to it.

So `INV-10` is satisfied by `fiscal_period.close` and `fiscal_period.reopen` being separate
`CRITICAL` codes plus `fiscal_period_transition_log` persisting the actor of every transition. The
control is:

- reopening requires `fiscal_period.reopen`, a mandatory reason, and an audit record;
- the actor reopening a period must not be the actor who closed it, resolved from the most recent
  close row in `fiscal_period_transition_log`.

That is the same shape as `UserProvisioningService.approveUser`, which is the repository's existing
maker-checker precedent. Issue #39 implements it; this document is where the obligation is now
recorded, because until now no design record specified it either way and no code path enforced it.

The same reasoning extends to the `CLOSED` → `LOCKED` transition. Locking is authorised by its own
code, **`fiscal_period.lock`** (`V41`, #364; reference data, no schema), checked through the
no-exemption break-glass path, with a mandatory reason, and subject to the same different-actor rule
against the latest close row, so one principal cannot both close a period and irreversibly finalise
it, and a system actor cannot finalise one at all. Until `V41` the lock reused
`fiscal_period.close`, which the default non-admin `ACCOUNTING_APPROVER` holds; the dedicated code
is what lets a role close periods without being able to finalise them, and it is in no non-admin
default bundle.

### The functional-currency freeze is not enforceable by issue #36

[The accounting foundation](../architecture/accounting-foundation.md) states that a tenant's
functional currency is frozen *"once the tenant has a single posted journal"* and assigns the
enforcement to issue #36. It cannot be: the predicate is a read of `journal_entry`, which issue #40
creates. Issue #36 creates no table the rule can be evaluated against.

The enforcement point is therefore the first issue that can express it — #40, where
`journal_entry` appears. That correction is made in the foundation document as part of this change
rather than left as a promise the schema cannot keep.

Precisely where inside #40's stack it lands is worth one more sentence, because #40 is two pull
requests. The migration creates the table the predicate reads; the *check* is a read of that table
from the two places the functional currency can change — lifecycle's organisation update and the
`base_currency` tenant setting — through an accounting-declared query port, and it ships with the
posting engine (#41), which is the first change that can write a row for the predicate to find.

### `posting_request` has no persistable `REJECTED` state

[The accounting foundation](../architecture/accounting-foundation.md)'s posting walkthrough
described status-aware collision handling with three branches — completed, rejected, in flight —
and warned that treating a rejected request as a duplicate would strand its source. The middle
branch cannot exist, and the reason is the atomicity invariant itself.

A posting is rejected by throwing: an unbalanced set, an account that is not postable, a closed
period, a missing rule. The throw rolls back the transaction that attempted the posting, and with
it the `posting_request` row the engine had claimed. `INV-12` forbids a `REQUIRES_NEW` write in the
posting path, and the one exception it names — an independent audit of a rejection — is an
`audit_event`, not a ledger row. So after a rejection there is nothing in `posting_request` to be
in a `REJECTED` state.

The status domain is therefore **`PENDING`, `POSTED`**. `PENDING` is the state of the row between
the idempotency claim and the journal write, which is to say it is visible only inside the posting
transaction and to a concurrent duplicate blocked on the same key; no committed row is ever
`PENDING`. A retry after a rejection finds no row and posts afresh — exactly the outcome the
walkthrough wanted for the rejected case, reached without a second transaction. The walkthrough is
corrected in the same change as this section.

A consequence for the retry story: `posting_request` **is** the mutable half of the design, as
ADR 0020 says, but its mutability is bounded to one transaction. After commit it is written again
only by a correction's `corrects_posting_request_id` pointing *at* it, never by an update *of* it.

### A request produces at most one journal, and the link is a unique key, not a cycle

`POSTING_REQUEST ||--o| JOURNAL_ENTRY : produces` could be modelled two ways: a nullable
`journal_entry_id` on `posting_request` pointing forward, or the `posting_request_id` that
`journal_entry` must carry anyway, made unique. The forward pointer creates a circular foreign key
between the two tables — insertable only in a fixed order with a trailing `UPDATE`, and an
`UPDATE` is exactly the statement issue #54's privilege model (`V42`) is designed to make rare.

Adopted: **`UNIQUE (organisation_id, posting_request_id)` on `journal_entry`**, and no
`journal_entry_id` column on `posting_request`. "Which journal did this request produce" is one
unique-index lookup; "which request produced this journal" is a column read. The request's status
flips to `POSTED` in the same transaction as the journal insert, so a committed `POSTED` request
with no journal is unrepresentable in practice and detectable in one anti-join if it ever were.

### `entry_type` is `STANDARD`, `MANUAL` or `REVERSAL`, and the reversal link is a `CHECK`

ADR 0020 names `REVERSAL` and forbids `CORRECTION`. It does not name the others. Two more are
adopted: `STANDARD` for a journal produced from a product module's posting intent through a
posting rule, and `MANUAL` for one produced from a manual journal approved under `journal.approve`
(issue #48). `MANUAL` is not decorative: every reporting filter an auditor asks for first —
*"show me the hand-written entries in this period"* — would otherwise be a join to
`posting_request.source_module`, and the two columns cannot drift because both are written once
by the engine in the same statement sequence.

`entry_type = 'REVERSAL'` and `reverses_journal_entry_id IS NOT NULL` are made **equivalent by a
`CHECK`**, so neither a reversal with no link nor a linked non-reversal is representable. The
partial unique index over `(organisation_id, reverses_journal_entry_id)` then gives at most one
reversal per journal, and the reversal of a `REVERSAL` is refused by the engine rather than the
schema (issue #43): correction of a reversal is a fresh posting, which keeps *"has this journal
been reversed"* a one-index question.

### Serialisation never relies on a row lock over the immutable tables

`SELECT … FOR UPDATE` and `SELECT … FOR SHARE` require the `UPDATE` privilege on the table.
`V42` (issue #359, the privilege model #54 asked for) revokes `UPDATE` and `DELETE` on
`journal_entry` and `journal_line` from the application role, so a design that took a row lock on a
journal — to guard against a concurrent second reversal, say — is refused with `42501`
(`LedgerPrivilegeIntegrationTests` proves it).

`V13`'s append guard inherited that constraint: it could not take `SELECT … FOR UPDATE` on the
header it counted against, so its count was evaluated with no lock at all — limit (b) under
[`trg_journal_line_append_guard`](#trg_journal_line_append_guard). `V50` replaced the guard with a
key, which needs no lock, and the limit is gone with it.

Every serialisation the engine needs is therefore taken on a **mutable** row or an advisory lock:
`reference_sequence` for the gapless number, `posting_request` under `FOR UPDATE` for the
idempotency claim, and a two-int transaction advisory lock in
`AdvisoryLockNamespace.ACCOUNTING_JOURNAL_REVERSAL`, keyed on the original journal's id, for
reversal. The partial unique index stays the authoritative backstop for at-most-one reversal; the
advisory lock exists so the race resolves to a named conflict rather than to a unique violation
that aborts the caller's whole transaction.

### A posting rule carries no status; its versions do

`posting_rule` is a container the way `accounting_fiscal_year` is: it names the event and the
selector dimensions, and its versions carry the lifecycle. A stored rule status would be a
denormalisation of *"does this rule have an approved version in force"*, which is derivable and
cannot drift. Retiring a rule is retiring its head version; a rule with no approved version is a
rule that resolves nothing - **and the resolver honours that** (#365): it considers only rules with
an approved version whose window covers the posting date, so a rule created beside a generic one
cannot shadow it until it has a version in force, and retiring a specific rule hands its postings
back to the generic one instead of failing them. That is also the whole of "disabling a rule": there
is no rule-level status to widen a `CHECK` for, and none is added.

The rule's identity and selectors — `event_code`, `product_class`, `currency_code` — are frozen
once any version has been approved, and the application enforces it: a historical posting names
the version it used, and the version's meaning includes which event and dimensions it answered.

### Selectors are unique with `NULLS NOT DISTINCT`, and specificity resolves; ties fail fast

`UNIQUE NULLS NOT DISTINCT (organisation_id, event_code, product_class, currency_code)` admits at
most one rule per selector combination, treating *"any product class"* as a value rather than as
PostgreSQL's default distinct-null. The resolver then chooses the **most specific** rule whose
selectors match the intent — both dimensions over one, one over none — which is deterministic by
construction. Two rules matching at the *same* specificity — one by product class, one by
currency — are a configuration defect, and the resolver fails with
`accounting.posting_rule_ambiguous` rather than picking one. Issue #45 owns the resolver; the
constraint is what makes its determinism a schema property rather than a code property.

The resolver's failure is the backstop, not the control. **Approval refuses the overlap** (#365,
`accounting.posting_rule_selector_overlap`): approving a version that would be in force on a date
where another rule of the same event, at the same specificity and able to match the same intent, is
also in force is a 409 naming that rule, and the version stays `PENDING_APPROVAL`. Only one shape
can be both co-matching and tied - a rule pinned to a product class beside a rule pinned to a
currency - because two product classes (or two currencies) exclude each other and a tie at
specificity 0 or 2 means the same selector, which `uq_posting_rule_selector` already forbids. The
check is structural (it does not ask whether the tenant's functional currency equals the pinned
one), so it still holds once more than one currency posts. Rules of one event are locked in id order
while a version is approved, so two approvals cannot each see the other's rule as not yet in force.
Creating a rule is not refused for the same reason: a version-less rule is inert, and a maker may
stage rules ahead of their versions.

### `account_resolution` admits `FIXED_ACCOUNT` only

An earlier revision of this document named `PRODUCT_PARAMETER` as *"the single indirection
point"*. It is still the intended extension — a leg whose account comes from a product's own
configuration rather than being named in the rule — but no product module exists to bind the
parameter, so a schema that admitted the value would admit a leg that no code path can resolve.
`chk_posting_rule_leg_resolution` therefore names one value, `gl_account_id` is `NOT NULL`, and
adding the strategy is a forward-only widening of the `CHECK` and a relaxing of the column in the
migration that ships the first product binding. YAGNI wins over completeness here because the
alternative is a version that can be approved and never posts.

**Widened by #518 (V69, ADR 0061 D2).** `chk_posting_rule_leg_resolution` now admits `ROLE` beside
`FIXED_ACCOUNT`. A role leg names an `account_role` and no `gl_account_id`; the account comes from
the approved mapping set the posting names. The schema admits exactly those two strategies. The
product-parameter strategy stays deferred, for the reason above.

### A version is immutable once approved, except for the two columns that close it

`posting_rule_version` keeps the standard mutable audit set, and that is deliberate: `status`,
`status_reason` and `effective_to` legitimately change after approval — a successor supersedes it,
or it is retired — and `row_version` is what makes those writes safe. What is immutable is the
version's **content**: its legs and its `effective_from`. The application enforces that by
allowing leg writes only while the version is `DRAFT`, and `ex_posting_rule_version_no_overlap`
enforces that approved versions of one rule never govern the same posting date. Three approved
statuses — `ACTIVE`, `SUPERSEDED`, `RETIRED` — all resolve a posting whose date falls inside their
range; the status says how the version's window came to be closed, not whether it may be used for
the dates it covers. That is what lets a prior-period correction re-post under the version that was
in force on its posting date.

No approval or retirement changes which version answers a date a version already governs. A first
version with no rival may still start in the past, because nothing governed those dates before it
(the last bullet below). The business date stays governed by the version in force on it, and an
approval that would change an earlier date is refused with `POSTING_RULE_WINDOW_INVALID`:

- **Retirement** refuses an `effective_to` earlier than the current business date, because a
  backdated cutoff would leave every date between it and today governed by no version, and a
  prior-period correction onto one of those dates would then fail with `POSTING_RULE_NOT_FOUND`
  instead of re-posting under the rule in force (issue #127). Retiring on the business date itself
  is admitted: that day stays governed by the version it closes.
- **Supersession** refuses a successor that does not take effect **strictly after** the business
  date (#365, RUL-01, decision D4, tightened by the owner's ruling from `<` to `<=`). Until then
  approval closed the head's window the day before the successor's `effective_from` however far
  back that was, so every date already posted under the head became governed by the successor
  while the posting's `posting_rule_version_id` still named the head: the recorded version no
  longer governed the date it posted on, and a re-post or correction for those dates answered with
  the new legs. The boundary is retirement's: a retirement on the business date keeps that day
  governed by the version it closes, and a successor on that day would end the head the day before
  it, so a successor goes live the **next** business day at the earliest. Because
  `chk_posting_request_dates` keeps every posting date on or before the business date, a successor
  strictly after it can strand no posting, and nothing needs to read the postings. The business
  date is read under the same shared lock retirement uses, so a concurrent advance cannot move it
  under the check.
- **A version that closes no head** (a first version, or one after a retired head) changes no
  window, but starting before the business date it can still change which version answers a date
  that has happened: another rule of the same event has been resolving those dates, and a rule now
  governing them as well takes them over. The window proof cannot see that, because the other
  rule's window still covers them. Approval therefore refuses such a version only when an approved
  version of **another rule of the same event** covers some date in `[effective_from, business
  date)`. The test is blunt on purpose: it does not ask whether the two selectors could match one
  intent. A first version with nothing else governing the event may still start in the past (and
  the business date is not even read then); so may one whose rivals start later or have no
  approved version. The rules of the event are locked in id order first, so a rival cannot be
  approved in between.

`docs/operations/sql/posting-rule-version-window.sql` is the detector for the invariant the first
two guards protect: every `posting_request` that cites a version has a `posting_date` inside that
version's window and the version is approved.

A draft can be withdrawn. `CANCEL` moves a `DRAFT` version to `CANCELLED`, which is terminal,
never approved, outside `ex_posting_rule_version_no_overlap` and never selected by the resolver.
It exists because only a version's author may amend or submit it and a rule admits one draft or
pending version at a time, so a draft whose author left the tenant would otherwise freeze its rule.
The author cancels under `posting_rule.update`; anyone else needs `posting_rule.approve`. A reason
is mandatory, and the transition is logged and audited like every other.

The content a checker approves is also the content its author last saw. An amendment carries the
`row_version` its maker read and is refused as `POSTING_RULE_VERSION_STALE` if the version moved
since, so two edits prepared from one view cannot silently overwrite each other's legs.

### A reconciliation compares two signed balances in the ledger's convention

`control_account_reconciliation_run` records `gl_balance` and `subledger_balance` as **signed
functional amounts, debits positive and credits negative** — the same convention as
`journal_line.signed_functional_amount`. The owning module reports its aggregate in that
convention too, so member deposits of 1,000 arrive as `-1000` and equality is the subtraction the
generated `difference` column performs, not a rule that depends on the account's class. The
alternative — comparing magnitudes and letting each control class say which side it lives on — would
put accounting knowledge into every product module and make a sign error look like a match.

### Exact equality is the default, a tolerance is policy and never input, and the run records both

Financial control accounts default to exact monetary equality. A tolerance is a **policy value, not
a request field** (#362, SEC-01): it used to be a field of the run command, validated only as
non-negative, so any `reconciliation.run` holder (a `MEDIUM` permission in the default maker bundle)
could record a `MATCHED` row for any difference by passing a big enough number, and that row became
the account's latest run and cleared the close-of-business warning with no second person involved.
Accepting a break is `reconciliation.resolve`'s job, at `CRITICAL`, by a different actor. The run
command no longer carries a tolerance.

What a run applies is `finaxis.accounting.reconciliation-tolerance`, default `0`, never more than
`AccountingProperties.MAXIMUM_RECONCILIATION_TOLERANCE` (1, in functional-currency units; the
service refuses to start with more). It changes only through reviewed deployment configuration. The
row keeps the tolerance in the `tolerance` column, so a `MATCHED` verdict is never separable from
the bound it was judged against, and names where it came from in `subledger_detail_jsonb`
(`toleranceSource`: `EXACT` when it is zero, `CONFIGURED` otherwise).
`chk_control_account_reconciliation_run_matched` refuses a `MATCHED` row whose difference exceeds
its tolerance, which is the part of the verdict a row can see. The database does not bound the
tolerance itself: the cap is the service's, and `V9` is frozen.

A run that a tolerance, and not equality, made `MATCHED` (a non-zero difference accepted) is audited
as `reconciliation.tolerance_match` (`HIGH`; the run id, the account, the date and the source, no
amount) and counted by close-of-business readiness (`reconciliation_tolerance_matches`).
**Deferred:** a per-tenant, approved and versioned tolerance (a maker-checker tenant setting). The
tenant settings route is a single-step `settings.update` today, so the approval it would need is a
feature of its own; until it lands the one tolerance is the deployment's.

### A manual journal draft is its own aggregate, not a `posting_request`

Issue #48 allows a dedicated persisted draft model *"if #30 defines"* one, and this document did not.
It does now, for a reason that follows from what `posting_request` is. That row is created by the
engine at posting time; its mutability is bounded to the posting transaction; its unique source
reference is an idempotency key; and it never carries legs, because legs live on the immutable
`journal_line`. A manual adjustment is edited over days, submitted, rejected, amended and
resubmitted before anything reaches the ledger, and its legs must exist before any posting does.
Fitting that into `posting_request` would mean a long-lived mutable request with legs in a JSON
column and a status domain the engine does not use - the two lifecycles blurred into one row.

So `manual_journal` and `manual_journal_line` are the draft, with a transition log for the
maker-checker control, and approval posts through the engine exactly as a product module would:
`source_module = 'accounting'`, `source_entity_type = 'MANUAL_JOURNAL'`, `entry_type = 'MANUAL'`,
one `posting_request` and one `journal_entry`, ordinary in every way. The draft keeps the journal's
id in `journal_entry_id`, unique, so one draft posts at most once. Correction of a posted manual
journal is a reversal; the draft is never edited after approval.

## Column definitions for the issue #36 tables

Every column, constraint, index and comment the first accounting migration creates. The audit set
(`created_at`, `created_by`, `updated_at`, `updated_by`, `row_version`) and the identifier pair
(`id`, `guid`) are specified once under the conventions above and are not repeated in each table.

### The overlap mechanism, and why an extension schema

`accounting_fiscal_period` and `accounting_fiscal_year` both need *"no two rows of this tenant
cover the same date"*, which is an `EXCLUDE USING gist` constraint over `organisation_id WITH =`
and `daterange(start_date, end_date, '[]') WITH &&`. PostgreSQL 18 ships btree, hash and BRIN
operator classes for `uuid` but no GiST one, so the `=` half needs `btree_gist`, and this is the
repository's first extension.

It is installed into a dedicated `extensions` schema, not `public` — and the install has to
**relocate an existing installation rather than assume there is none**:

```sql
CREATE SCHEMA IF NOT EXISTS extensions;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'btree_gist') THEN
        CREATE EXTENSION btree_gist WITH SCHEMA extensions;
    ELSIF (SELECT n.nspname FROM pg_extension e
           JOIN pg_namespace n ON n.oid = e.extnamespace
           WHERE e.extname = 'btree_gist') <> 'extensions' THEN
        ALTER EXTENSION btree_gist SET SCHEMA extensions;
    END IF;
END
$$;
```

`CREATE EXTENSION IF NOT EXISTS btree_gist WITH SCHEMA extensions` is **not** sufficient, and the
difference is a failed deploy rather than a preference. When the extension already exists anywhere,
PostgreSQL emits `NOTICE: extension "btree_gist" already exists, skipping` and ignores
`WITH SCHEMA` entirely — so on any database where an operator or a managed-PostgreSQL image
pre-installed it into `public`, the extension stays there and the next statement fails with
`operator class "extensions.gist_uuid_ops" does not exist for access method "gist"`. Verified
against `postgres:18.4` in all three states: pre-installed in `public` (relocated), absent
(created), and already correct (no-op). `btree_gist` is relocatable, so `ALTER EXTENSION … SET
SCHEMA` is available.

**This introduces a deployment prerequisite the repository did not have before.** `CREATE
EXTENSION` and `ALTER EXTENSION … SET SCHEMA` need CREATE on the database, which a role holding
only DDL rights inside `public` does not have. `btree_gist` has been a trusted extension since
PostgreSQL 13, so a database **owner** suffices and superuser is not required — but a deployment
that runs Flyway as a deliberately least-privileged migration role must grant that role database
ownership, or pre-install the extension into `extensions` out of band, before `V6` can apply.
On a managed PostgreSQL service the extension must also appear on the provider's allow-list.
Because the block above is idempotent and relocating, pre-installing it correctly makes `V6` a
no-op for that statement.

The operator class is named schema-qualified at the constraint:

```sql
CONSTRAINT ex_accounting_fiscal_period_no_overlap EXCLUDE USING gist (
    organisation_id extensions.gist_uuid_ops WITH =,
    daterange(start_date, end_date, '[]') WITH &&
)
```

The reason is the build, and it is specific. `build.gradle.kts` runs jOOQ code generation against
`inputSchema = "public"` with no excludes, and `compileKotlin` depends on `jooqCodegen`. Installed
into `public`, the extension's functions are generated into `com.finaxis.platform.jooq` on every
build — **213 routine classes in a new `routines` package**, measured by installing it there and
regenerating rather than estimated — so an extension in `public` would gate compilation. Installed
into `extensions`, code generation never sees it. Nothing needs `extensions` on its `search_path`
at runtime, because an exclusion constraint stores its operator class by OID once created.

Both halves were verified before this document adopted the mechanism, because a build-gating
mistake here is expensive to unwind:

| Harness | Verified |
| --- | --- |
| `postgres:18.4`, the image the integration tests run on | The extension installs into `extensions`; `public` gains zero routines; same-tenant overlap and inclusive-boundary touch are rejected; identical ranges in two tenants are accepted; every `CHECK` and composite foreign key below rejects exactly the row it names |
| Zonky embedded PostgreSQL 18.6, the code-generation harness | Flyway applies the migration and `jooqCodegen` succeeds; the generated tree gains exactly the five new tables and no extension function, index or UDT |

Bounds are **inclusive on both ends** (`'[]'`). Two periods that merely touch — one ending
`2026-01-31`, the next starting `2026-01-31` — overlap and are rejected. Adjacent periods must be
a day apart.

Operationally this means a deploy role needs `CREATE` on the database. `btree_gist` has been a
trusted extension since PostgreSQL 13, so a database owner can install it without superuser.

### `accounting_fiscal_year`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `year_code` | `TEXT` | no | Tenant-unique short code, e.g. `FY2026` |
| `year_name` | `TEXT` | no | Display name |
| `start_date` | `DATE` | no | First day of the year, inclusive |
| `end_date` | `DATE` | no | Last day of the year, inclusive |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_accounting_fiscal_year_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_accounting_fiscal_year_organisation_code` | `UNIQUE (organisation_id, year_code)` | One code per tenant |
| `uq_accounting_fiscal_year_organisation_id` | `UNIQUE (organisation_id, id)` | Composite foreign-key target for periods |
| `chk_accounting_fiscal_year_dates` | `CHECK (end_date >= start_date)` | A year cannot end before it starts |
| `chk_accounting_fiscal_year_version` | `CHECK (row_version >= 0)` | Convention |
| `ex_accounting_fiscal_year_no_overlap` | `EXCLUDE USING gist` | Two years of one tenant cannot cover the same date |

No status column, and no index beyond the constraint-backing ones: a tenant has a handful of years,
and they are read through their periods.

### `accounting_fiscal_period`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `fiscal_year_id` | `UUID` | no | Owning year, referenced tenant-safely |
| `period_number` | `INTEGER` | no | Ordinal within the year, `1`-based |
| `period_name` | `TEXT` | no | Display name, e.g. `January 2026` |
| `start_date` | `DATE` | no | First posting date in the period, inclusive |
| `end_date` | `DATE` | no | Last posting date in the period, inclusive |
| `status` | `TEXT` | no | `FUTURE`, `OPEN`, `CLOSED` or `LOCKED` |
| `status_reason` | `TEXT` | yes | Why the period is in its current state; mandatory on reopen at the application layer |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_accounting_fiscal_period_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_accounting_fiscal_period_organisation_id` | `UNIQUE (organisation_id, id)` | Composite foreign-key target for the transition log, and later for `journal_entry` and `journal_line` |
| `uq_accounting_fiscal_period_year_number` | `UNIQUE (organisation_id, fiscal_year_id, period_number)` | Period numbers do not repeat within a year |
| `fk_accounting_fiscal_period_year` | `FOREIGN KEY (organisation_id, fiscal_year_id)` | A period cannot belong to another tenant's year |
| `chk_accounting_fiscal_period_number` | `CHECK (period_number > 0)` | Ordinals are 1-based |
| `chk_accounting_fiscal_period_dates` | `CHECK (end_date >= start_date)` | A period cannot end before it starts |
| `chk_accounting_fiscal_period_status` | `CHECK (status IN (…))` | The four adopted states |
| `chk_accounting_fiscal_period_version` | `CHECK (row_version >= 0)` | Convention |
| `ex_accounting_fiscal_period_no_overlap` | `EXCLUDE USING gist` | A posting date resolves to at most one period |

The exclusion constraint is scoped to the **tenant**, not to the fiscal year. `INV-9` requires a
posting date to select exactly one period, so two periods in *different* years may not overlap
either. Scoping it to the year would let a badly built calendar make period resolution
ambiguous — precisely the failure the constraint exists to prevent.

`ex_…_no_overlap` bans overlaps; nothing at the database level bans **gaps**, and nothing forces a
period to lie inside its year's bounds. Both are cross-row properties of a whole calendar rather
than of a row, so both are enforced by issue #39's `FiscalCalendarService`, which is the only path
that creates a year or a period: it rejects a period outside its year's bounds, and builds a
year's periods as one contiguous, gapless set. Since #363 that set comes from a layout (calendar
months from any start month, 4-4-5 or 13 x 4-week patterns, or caller-supplied boundaries that are
validated for contiguity), and a year created empty is divided one contiguous period at a time, so
"no gap" holds for a year that is not yet fully divided too. A year's closure is derived from its
periods and never stored. No schema changes: the generator, not the tables, was wrong. A gap that
arises some other way is not a silent corruption — a posting into it is rejected with
`accounting.fiscal_period_not_found` — but a period outside its year would be, because a year's
closure is defined as *"all of its periods are closed"* and a stray period makes that answer
meaningless.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_accounting_fiscal_period_year` | `(organisation_id, fiscal_year_id)` | The foreign key, and *"list the periods of this year"* — the calendar screen and issue #39's bulk year operations |

`findCovering(organisationId, postingDate)` gets **no index of its own**. A tenant holds tens of
period rows — twelve or thirteen a year — so any plan over that table is a few pages, and the
exclusion constraint's GiST index already bounds a scan by tenant. Adding one would be exactly the
speculative index `V1`'s rule forbids.

### `gl_account`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `account_code` | `TEXT` | no | Tenant-unique code an accountant recognises, e.g. `1010` |
| `account_name` | `TEXT` | no | Display name |
| `description` | `TEXT` | yes | Free text |
| `account_class` | `TEXT` | no | `ASSET`, `LIABILITY`, `EQUITY`, `INCOME` or `EXPENSE` |
| `account_usage` | `TEXT` | no | `HEADER` groups; `POSTABLE` can receive journal lines |
| `normal_balance` | `TEXT` | no | **Generated** from `account_class` and `is_contra_account`; `DEBIT` or `CREDIT` — the side that increases the account |
| `is_contra_account` | `BOOLEAN` | no | Deliberate inversion of the class-implied normal balance; defaults false |
| `manual_posting_allowed` | `BOOLEAN` | no | Whether a manual journal may target the account; defaults **false** |
| `parent_account_id` | `UUID` | yes | Parent in the chart hierarchy |
| `parent_account_usage` | `TEXT` | yes | **Generated**; `'HEADER'` when a parent is set, else `NULL` |
| `status` | `TEXT` | no | `DRAFT`, `PENDING_APPROVAL`, `ACTIVE`, `INACTIVE` or `CANCELLED` (`V45`, #390) |
| `status_reason` | `TEXT` | yes | Why the account is in its current state, including a rejection reason |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_gl_account_guid` | `UNIQUE (guid)` | Alternate key |
| `chk_gl_account_code` | `CHECK (account_code ~ '^[A-Za-z0-9._-]{1,32}$')` | The same bound `AccountCode` enforces, so a row the database accepted can always be read back into the value object |
| `uq_gl_account_organisation_code` | `UNIQUE INDEX (organisation_id, account_code) WHERE status <> 'CANCELLED'` | Account codes are unique per tenant among accounts that are not `CANCELLED`; a cancelled draft frees its code (`V45`; a table constraint until then) |
| `uq_gl_account_organisation_id` | `UNIQUE (organisation_id, id)` | Composite foreign-key target for the transition log, and later for `journal_line` and `posting_rule_leg` |
| `uq_gl_account_parent_target` | `UNIQUE (organisation_id, id, account_usage)` | Target of the parent foreign key below; its only purpose |
| `fk_gl_account_parent_same_organisation` | `FOREIGN KEY (organisation_id, parent_account_id, parent_account_usage)` | A parent is in the same tenant **and** is a `HEADER` account |
| `chk_gl_account_not_own_parent` | `CHECK (parent_account_id IS NULL OR parent_account_id <> id)` | Row-local half of cycle prevention |
| `chk_gl_account_class` | `CHECK (account_class IN (…))` | The five classes |
| `chk_gl_account_usage` | `CHECK (account_usage IN ('HEADER','POSTABLE'))` | Header and posting accounts are distinguishable |
| `chk_gl_account_manual_posting` | `CHECK (account_usage = 'POSTABLE' OR NOT manual_posting_allowed)` | A header account can never take a manual entry |
| `chk_gl_account_status` | `CHECK (status IN (…))` | The five adopted states; `V45` widened it for `CANCELLED` |
| `chk_gl_account_version` | `CHECK (row_version >= 0)` | Convention |

`row_version` on `gl_account` is **load-bearing rather than decorative**: every update matches on
it and fails when it has moved. A chart-of-accounts edit and an approval touch the same row, and
without the predicate the edit's stale snapshot would write the pre-approval status back — leaving
the row and `gl_account_transition_log` disagreeing about whether the account was ever approved.
The two paths are also separated by what they may write: the edit path never writes `status`, and
the lifecycle path (issue #38) writes `status` and `status_reason` and nothing else, under
`SELECT … FOR UPDATE`.

`status_reason` is written on every status change, not left null. It is what a rejection reason and
a deactivation reason are recorded in on the row itself; the transition log holds the same reason
alongside the actor.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_gl_account_organisation_status` | `(organisation_id, status)` | *"List this tenant's active accounts"* — the chart screen and every posting-eligibility read |
| `idx_gl_account_parent` | `(organisation_id, parent_account_id)` | The parent foreign key, the recursive descent below, and *"does this header still have a live child"* before deactivation (#368) |

The chart is **listed by keyset over `account_code`**, bounded by
`finaxis.pagination.max-page-size` — the platform-wide ceiling every other listing endpoint
honours, rather than a second constant accounting would drift from. An over-large request is
refused in the application layer with a named error, never by an `IllegalArgumentException`
escaping a persistence adapter. There is deliberately no unpaginated variant: an "all accounts"
method is how `INV-15` gets quietly broken.

**Hierarchy retrieval is a recursive CTE, and there is no materialised path.** A tenant holds 500
to 2,000 accounts, so a `WITH RECURSIVE` descent from a root is a few index lookups over a table
that fits in cache, in one statement with no N+1. A materialised path or closure table would add a
write-amplification and a rebuild obligation to buy nothing at this volume. `ChartHierarchyPolicy`
(#37) bounds depth at **six** levels — class, group, sub-group, control, account, sub-account is
the deepest structure a chart of this size needs — which also bounds the recursion.

The bound is measured over **both** sides of a move: the proposed parent's own height above it, and
the height of the subtree being moved below it. Measuring only the parent's side lets a move push
descendants past the bound, and because the recursive descent is itself capped at six, the result
is not an error but a **silently truncated ancestry** — a rollup that never reaches the root and
quietly reports the wrong total.

`account_code` carries `chk_gl_account_code`, matching `AccountCode`'s bound exactly. Without it a
row written outside the application — a data migration, a bulk import, an operator fix — could
hold a code the value object refuses, and every subsequent read of that tenant's chart would throw
while constructing it. A constraint the application also enforces is not redundant here: the value
object protects the write path the application owns, and the `CHECK` protects the read path from
every write path it does not.

**An account holds one currency** (`V48`, #122, ADR 0050): `currency_code`, backfilled from the
organisation's base currency, filled with the functional currency when a create names none, and
frozen under the first line that references it by `fk_journal_line_account_currency`. A line is
in its account's currency, so a foreign-currency balance is a foreign-currency account's, and the
functional-amount invariant still holds over every account. See "Per-account currency and
declared rates (V48, #122)".

There is **no delete path and no soft-delete flag.** `INACTIVE` is deactivation, and `V42`'s
`REVOKE DELETE ON gl_account` from the application role covers the physical guarantee (`UPDATE`
stays: the lifecycle writes it and the engine row-locks it).

**Identity is frozen with use; position is frozen with approval (#368).** Once an account has
structure beneath it, or a journal line posted to it, its `account_code`, `account_class` and
`account_usage` cannot change: every posted line was recorded against that code, under that class,
on an account that was postable. Its **parent** is part of what the checker approves, and it stops
moving when the account leaves `DRAFT`: a `DRAFT` may be moved under any `ACTIVE` header, and
nothing submitted, approved or withdrawn may be moved at all
(`accounting.gl_account_position_frozen`, a 409).

An earlier revision of this section said the opposite, and so did the code's comments: that a
posted line references its account and not the account's place in the chart, so a move reinterprets
no history, and that freezing the parent would leave the cycle rule unable to fire. The first half
is true of the *line* and false of every *report*. A roll-up, a trial balance and a statement nest
by the live `parent_account_id` chain (the hierarchy read walks the chart as it is now; there is no
effective-dated parent, and statements are derived live), so moving an approved account silently
re-nests the report of every period already closed and delivered. Class compatibility keeps a
section's total constant, but the subtotal under each header is what a trial balance is read for. A
safe move needs a checker (a transition and a permission, so a migration) and either an
effective-dated hierarchy or an accepted restatement; none exists, and a change of structure is done
as the rest of this section already says a change of identity is: deactivate the account and create
its replacement beneath the new parent. That recourse for a mis-parented `ACTIVE` account is not
free: the replacement needs a **new** code (an `INACTIVE` account keeps its own), any balance must
first be cleared by a manual-journal transfer or by reversals (deactivation refuses a balance in
any series), and approved posting-rule legs naming the account must be re-versioned (it refuses
those too). An approved account's name and description still change (`requireAmendable`).

The second half is accepted rather than argued away. A child needs an `ACTIVE` parent (below) and a
`DRAFT` has no children, so no service path can build the cycle `ChartHierarchyPolicy` guards
against; the check stays as defence in depth for a chart written outside the service (an import, an
operator fix), and is exercised directly by `ChartHierarchyPolicyTests` and by nothing that goes
through the service.

Identity is frozen by `ChartHierarchyPolicy` (#37) against the accounts an account already has
beneath it and, since `journal_line` exists, against a journal line that names it. Position is
frozen by `ChartOfAccountsService.requireAmendable`, by the account's state.

**A parent must be `ACTIVE` (#368).** A child is created, and a draft is moved, only beneath an
`ACTIVE` header: a draft or pending header has not been reviewed and a withdrawn one is out of
service, so neither may shape the nesting of what sits under it
(`accounting.gl_account_parent_not_active`, judged after "only a header can be a parent"). The
invariant that follows, *an account that is not `INACTIVE` has an `ACTIVE` parent*, needs no check
when the child is approved, because the only three writers of a parent or of a parent's status
refuse to break it and are serialised by the tenant's hierarchy lock: creating beneath a parent,
moving a draft, and deactivating a header, which refuses while it has a live child. An update that
does not move the account does not re-judge its parent, or a withdrawn control account could not
release its class beneath a withdrawn header.

**And a structure change is serialised per tenant, because the placement rules are not row
constraints.** Validating a placement means reading the chart and then writing it, and at the
repository's READ COMMITTED isolation those are two snapshots. Two moves can each validate against
a chart that predates the other's write — reparent A under B while reparenting B under A — and
both commit, because `chk_gl_account_not_own_parent` sees only the one-hop case; and a child can
read its parent as `ACTIVE` while that parent's deactivation is committing. Issue #37 therefore
takes a tenant-scoped advisory lock (`AdvisoryLockNamespace.ACCOUNTING_CHART_HIERARCHY`) before the
read that validation depends on, and holds it for the transaction; since #368 deactivation takes it
too, **before** the account's row lock, which is the order every writer of the chart uses (hierarchy
lock, then account lock). It is keyed on the organisation rather than on an account, because a cycle
is a property of a *pair* of moves and locking the two accounts a caller names would not exclude the
move that closes the cycle from the other end. Chart edits are rare administrative operations, not
the posting path, so serialising them per tenant costs nothing measurable — this is the one place in
accounting where a coarse lock is right.

### Deactivation has preconditions, and they are read under the account's lock (#368)

`INACTIVE` is terminal and nothing posts to an inactive account except a reversal (#357), so
deactivating an account that still has something attached strands it. `GlAccountLifecycleService`
therefore refuses, with a named 409 each and in this order (`GlAccountDeactivationPolicy`):

| Refusal | Code | What it asks | Served by |
| --- | --- | --- | --- |
| Named by a leg of an approved rule version (`ACTIVE`, `SUPERSEDED`, `RETIRED`) | `accounting.gl_account_referenced_by_active_rule` | `GlAccountStore.hasActivePostingRuleLegs` | `idx_posting_rule_leg_account` |
| A child that is neither `INACTIVE` nor `CANCELLED`: a `DRAFT`, `PENDING_APPROVAL` or `ACTIVE` one | `accounting.gl_account_has_children` | `hasLiveChildren` | `idx_gl_account_parent` |
| A manual-journal draft in `DRAFT` or `PENDING_APPROVAL` with a line on it | `accounting.gl_account_has_open_drafts` | `hasOpenManualJournalLines` | `idx_manual_journal_line_account` |
| A balance in any `(branch, currency)` series: an open position | `accounting.gl_account_has_open_position` | `LedgerPositionQuery.openSeriesAsOf`, asked last | the checkpoint and bounded delta of `gl_account_daily_balance` |

**An open position is any `(branch, currency)` series of the account having a closing signed
functional balance other than zero, over every posting date: per series, never the account's net.**
Deactivation is irreversible, and an account withdrawn with `+x` at one branch and `-x` at another
totals zero while every branch-scoped trial balance (`idx_journal_line_branch_account_date`) still
shows a balance on it, which only a journal that moves the balance out can clear: a reversal of
the journals that left it, or a manual-journal transfer. A debit and a credit balance both count,
and the refusal names how many series are open and never an amount.

A series is what `gl_account_daily_balance` is keyed by: the account, a branch (null is head office)
and the **functional** currency, which `V14` says is never the transaction currency. A tenant has
one functional currency, frozen once it posts, and the engine stamps it on every line it writes,
whatever the line's transaction currency (#122), so an account has one series per branch. A second
functional currency in the same
branch would be its own series only in the unprojected delta, which groups by the line's functional
currency code (`journal_line.functional_currency_code`); the projection stamps the tenant's single
functional currency on every row it writes, so it never holds one. What no bounded read can see is
an offset *within* one functional series between lines of different transaction currencies: the
projection does not carry that dimension. Since #122 an account holds one transaction currency, so
the only such offset is on an account outside the functional currency, between its functional and
its own-currency balance; deactivation reads the latter from `journal_line` for such an account
(`TransactionCurrencyPositionQuery`, ADR 0050 decision 10) and refuses while it is non-zero in any
branch.

It is read like a reconciliation's balance, bounded and tenant-scoped, but per series: the projected
series are enumerated (`seriesOf`), each takes its latest trusted checkpoint, and the journal lines
recorded after the checkpoint are grouped by the same `(branch, functional currency)` key
(`signedMovementBySeries`), so a series projected at `+x` and moved by `-x` since is zero and not
two. It costs the days a posting can be backdated by and not the account's whole history. An account
whose journals were reversed, or that nets to zero within every series, keeps its lines and is
withdrawable.

**The locks.** Deactivation takes the tenant's hierarchy lock, then the account's `FOR UPDATE`, and
reads every precondition after it is granted. The posting engine takes the same account `FOR SHARE`
before it writes a line, so no posting can land between the balance being read and the deactivation
committing; one already in flight is waited for, and its lines are seen. A manual journal draft
takes each account it names `FOR SHARE`, in ascending id order as the engine does, when it is
created or amended, so a draft either lands before the deactivation looks, and is refused for, or
waits for the deactivation and is refused as naming an inactive account. The balance read itself
takes no lock: a second lock on the posting chain would add nothing the account's own lock does not
already give. Draft posting-rule versions are not a precondition: approving one re-reads its
accounts under the same shared lock and refuses an inactive one, and a draft version can be
cancelled.

**It does not contradict #357.** A reversal may still name an account deactivated since, so an
account withdrawn with unreversed journals whose series each net to zero can have one of them
reversed onto it afterwards: the position that reopens is the correction's, and the account stays
inactive.

### Chart create and update are audited (#368)

`gl_account.create` and `gl_account.update` each write one `audit_event` row in the transaction of
the write, so a refused or rolled-back change leaves none. Creation records the account's code, its
status (`DRAFT`), the length of its name and, when it has one, its parent. An update records the
code after the change, the status, the row version it started from and `changedFields`, a list from
a closed vocabulary (`CODE`, `NAME`, `DESCRIPTION`, `USAGE`, `PARENT`, `MANUAL_POSTING`,
`CONTROL_CLASSIFICATION`, and from `V48` `CURRENCY` and `DESIGNATION`); a name change adds the new name's length, a move its new parent. An
update of an account that has left `DRAFT` is `HIGH` (an approved account's name is on every report
and a rename has no checker), of a `DRAFT` `MEDIUM`. **No row carries a name or a description**:
both are typed text, and `audit_event` keeps its rows for at least seven years and shows them to
every `audit.view` holder (#366, [audit logging](../architecture/audit-logging.md)). The consequence
is stated rather than hidden: an audit row proves who renamed which account, when and how long the
new name is, and not what it was called before; the previous text is not retained anywhere.

### The GL-account lifecycle is two-actor at both ends, and an amendment is not a third way

`gl_account` has `submit`/`approve` codes where the fiscal period has none, so the maker-checker
control here is the conventional pair: approval requires `gl_account.approve` and an actor who is
neither the account's **author** (`gl_account.created_by`) nor its **most recent** submitter,
resolved from `gl_account_transition_log`, and a recorded submission. Both, since #364: a `DRAFT` is
amended and submitted by its author alone, so the content a checker reviews was written by one
person, and only someone who wrote none of it may approve.

Two consequences of that shape are recorded here because neither is obvious and both were wrong in
an earlier revision.

**Deactivation is two-actor as well, against the approver.** `INV-10` names GL-account deactivation
as privileged, and it is the transition most easily left single-actor: there is no
`gl_account.deactivate_request` code to build a submit/approve pair from, and the catalogue is
frozen. It does not need one. Deactivation's maker is the actor who **approved** the account — that
is the act that put it into service — so a deactivation is refused when the approver performs it.
Withdrawing an account changes the shape of every future report, which is exactly the class of
change `INV-10` exists to require two people for.

**An amendment cannot become a third path around approval.** Preserving the stored status during an
update is not sufficient, and reading it as sufficient is the mistake: an actor holding only
`gl_account.update` could rewrite the code, placement, usage or manual-posting flag of an already
approved account, the status would stay `ACTIVE`, nothing would be re-approved, and what the checker
approved would no longer be what the ledger has. A maker could do the same to their own submission
while it sat in `PENDING_APPROVAL`, so the checker would approve a record that had changed
underneath them. So amendment is bounded by state: everything in `DRAFT`, nothing in
`PENDING_APPROVAL` or `INACTIVE`, and in `ACTIVE` only the name and description — neither of which
changes what posts to the account or where it rolls up. A structural change to a live account, its
position in the chart included (#368), is `DEACTIVATE` plus a replacement, which is also what keeps
history readable.

**Both actor-identity lookups run under the account's row lock.** They read the transition log, not
the account row, so they look independent of any lock — the trap. Resolved before the lock, an
approval whose lookup runs while the submission is still uncommitted resolves *no* submitter at
all; the submission then commits, the transition reads `PENDING_APPROVAL`, and the same actor
approves their own work. Every transition writes the log while holding `FOR UPDATE` on the account,
so holding that lock is what makes "the most recent submitter" a stable answer for the rest of the
transaction. The fiscal-period service has the identical obligation for the same reason.

Two columns are specified here and **created by issue #46's `V9`**, following this document's
convention for later-issue additions: `is_control_account BOOLEAN NOT NULL DEFAULT FALSE` and
`control_subledger_kind TEXT`, the classification `INV-14`'s reconciliation proofs are keyed on.
Their constraints are under [the #46 column definitions](#column-definitions-for-the-issue-46-tables).

### `gl_account_transition_log` and `fiscal_period_transition_log`

Both are append-only and both copy `user_organisation_membership_transition_log` exactly:
`organisation_id`, `entity_id`, `transition_name`, `status_from`, `status_to`, `metadata_jsonb`,
`reason`, the audit set and the identifier pair. Neither carries a duplicate entity column; the
composite foreign key is `(organisation_id, entity_id)` against the parent table directly.

| Table | Foreign key | Index |
| --- | --- | --- |
| `gl_account_transition_log` | `(organisation_id, entity_id) → gl_account` | `(organisation_id, entity_id, created_at DESC)` |
| `fiscal_period_transition_log` | `(organisation_id, entity_id) → accounting_fiscal_period` | `(organisation_id, entity_id, created_at DESC)` |

`created_by` is the actor of the transition, which is what makes the reopen actor-identity check
above answerable from data. Since #390 `gl_account_transition_log` also records `CANCEL`
(`DRAFT` → `CANCELLED`), written only by an administrator's cancellation of a stranded draft.

### A prerequisite issue #36 does not close, and #40 does

`reference_sequence` is seeded with `MEMBER`, `TRANSACTION` and `JOURNAL` when an organisation is
provisioned through `OrganisationProvisioningService`. The bootstrap tenant created by `V3` in SQL
has **no** `reference_sequence` rows at all, so the gapless journal number issue #40 depends on has
no counter for it. `V7` closes it: it inserts the three rows for every organisation that lacks them,
with `ON CONFLICT DO NOTHING` on `uq_reference_sequence_organisation_code` so a tenant provisioned
through the application is untouched. The engine still fails loudly, with
`accounting.journal_sequence_missing`, if a tenant somehow has no `JOURNAL` row — a silent
fallback to a different numbering path is exactly the failure the backfill exists to prevent.

## Column definitions for the issue #379 table

[ADR 0048](../adr/0048-period-close-request-and-approval.md) decides the shape. A period close
becomes a request and an approval while the tenant stores `require_maker_checker_for_period_close
= true`. The request is its own aggregate, not a period state: the period keeps `FUTURE`, `OPEN`,
`CLOSED` and `LOCKED`, and posting into a period whose close is pending stays legal. `V47` creates
the table. Nothing else changes: there is no new permission (every act needs `fiscal_period.close`)
and no change to `accounting_fiscal_period`.

### `fiscal_period_close_request`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | The identifier conventions |
| `organisation_id` | `UUID` | no | Owning tenant |
| `fiscal_period_id` | `UUID` | no | The period to close, referenced tenant-safely |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED` or `WITHDRAWN`; only `PENDING` is not terminal |
| `close_before_period_end` | `BOOLEAN` | no | The early-close override (#363), asked for by the requester and applied by the approval |
| `request_reason` | `TEXT` | no | Why the period should close, 1-500 characters and not blank; becomes the close's `status_reason` on approval |
| `requested_by` | `UUID` | no | The requester; never a system sentinel. No foreign key, like every accounting actor column (`created_by`, `resolved_by`, ...) |
| `requested_at` | `TIMESTAMPTZ` | no | When the request was made |
| `decided_by` | `UUID` | yes | Who approved, rejected or withdrew it; `NULL` while `PENDING` |
| `decided_at` | `TIMESTAMPTZ` | yes | When; `NULL` while `PENDING` |
| `decision_reason` | `TEXT` | yes | A rejection's reason (required), otherwise `NULL`; 1-500 characters when present |
| `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version` | | `created_by` and `updated_by` yes, the rest no | The convention columns |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_fiscal_period_close_request_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_fiscal_period_close_request_organisation_id` | `UNIQUE (organisation_id, id)` | Composite key, for tenant-safe reads by id |
| `fk_fiscal_period_close_request_period` | `FOREIGN KEY (organisation_id, fiscal_period_id)` → `accounting_fiscal_period (organisation_id, id)` | A request cannot name another tenant's period |
| `chk_fiscal_period_close_request_status` | `CHECK (status IN (...))` | The four states |
| `chk_fiscal_period_close_request_decision` | `CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL) OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL))` | A decision is recorded exactly when there is one, never half of one |
| `chk_fiscal_period_close_request_second_actor` | `CHECK (status NOT IN ('APPROVED', 'REJECTED') OR decided_by <> requested_by)` | The database's copy of the self-approval rule; the service refuses first, with a `DENIED` audit row |
| `chk_fiscal_period_close_request_withdrawn_by_requester` | `CHECK (status <> 'WITHDRAWN' OR decided_by = requested_by)` | Only the requester withdraws |
| `chk_fiscal_period_close_request_reason` | `CHECK (char_length(request_reason) BETWEEN 1 AND 500 AND request_reason ~ '[^[:space:]]')` | Bounded free text with at least one non-whitespace character (`btrim` would let a tab or a newline through) |
| `chk_fiscal_period_close_request_decision_reason` | `CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL) AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500 AND decision_reason ~ '[^[:space:]]')))` | A rejection says why; nothing else carries a decision reason |
| `chk_fiscal_period_close_request_version` | `CHECK (row_version >= 0)` | Convention |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_fiscal_period_close_request_pending` | `UNIQUE (organisation_id, fiscal_period_id) WHERE status = 'PENDING'` | At most one pending request per period. It is also the lookup the direct close and a new request make, both under the period lock |
| `idx_fiscal_period_close_request_period` | `(organisation_id, fiscal_period_id, requested_at DESC)` | The foreign key, and the period's request history, newest first |

**What the application role may do** (`V42`'s rule for a new table): `SELECT, INSERT`, and `UPDATE`
on `status`, `decided_by`, `decided_at`, `decision_reason`, `updated_at`, `updated_by` and
`row_version` only. That column-level grant is also what a `FOR UPDATE` read needs. There is no
`DELETE`, and no `UPDATE` of the requester, the period, the request reason or the override. So a
decided request cannot be re-attributed, and a pending one cannot be retargeted. The table joins
`ApplicationRolePrivilegesTests`' map and `NarrowedTablePrivileges`, as `posting_request` did.

**Locks** ([ADR 0048](../adr/0048-period-close-request-and-approval.md), decision 7). Every request
act takes the period's lock first, as a close does. It then takes the request row `FOR UPDATE`, and
reads the switch last, under `organisation FOR SHARE`. The approver-versus-requester comparison is
made under the request lock, so a concurrent withdraw-and-re-request cannot change the requester
between the check and the close.

**What `V47` proves before it merges.** Its pre-conditions are that the table does not exist and
that `accounting_fiscal_period` has its composite key. Its post-conditions are the table, the
partial unique index and the grants, asserted in-file.
`FiscalPeriodCloseRequestSchemaIntegrationTests` violates each `CHECK`, the partial unique index and
the period foreign key by name, through the application role (which may insert every column, so each
refusal is the constraint's), and proves the application role refused an `UPDATE` of `requested_by`,
`organisation_id`, `fiscal_period_id` or `request_reason` and any `DELETE`.
`ApplicationRolePrivilegesTests` pins the column grant against `NarrowedTablePrivileges`, which
`DatabaseApplicationRoleCheck` also reads, and `JooqFiscalPeriodCloseRequestStoreIntegrationTests`
proves the store: the round trip, the decision a stale read cannot win, the newest-first page and
the tenant predicate on every read.

## Column definitions for the issue #40 tables

Every column, constraint, index and comment the second accounting migration creates. As above, the
identifier pair (`id`, `guid`) is specified once under the conventions and not repeated. The audit
columns differ per table and are stated per table, because that difference is the immutability
design: `posting_request` carries the mutable set, the two journal tables carry `created_at` and
`created_by` only.

Every money column follows [the money and currency section](#money-and-currency-columns), every
date column follows [the period selector](#the-period-selector), and every parent reference is a
composite foreign key on `(organisation_id, <parent_id>)` with the `uq_<table>_organisation_id`
target declared in the same `CREATE TABLE`.

One later migration belongs to this section rather than to one of its own: `V13`'s
[`trg_journal_line_append_guard`](#trg_journal_line_append_guard) was issue #95's, and `V50`'s
[line-count key](#the-line-count-key-v50) replaced it. Both guard `journal_line` and are specified
here, after what `V7` proves, so that everything constraining a journal reads in one place.

### `posting_request`

The durable identity of one business transaction's accounting effect: what asked for the posting,
which rule version answered, and the idempotency key that makes a retry a no-op. One row per
source reference, ever.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `branch_id` | `UUID` | yes | Originating branch; null for a head-office or tenant-level posting |
| `source_module` | `TEXT` | no | Module that owns the business transaction, e.g. `savings`; `accounting` for reversals and manual journals |
| `source_entity_type` | `TEXT` | no | Kind of business entity, for drill-down, e.g. `SAVINGS_DEPOSIT`, `JOURNAL_REVERSAL`, `MANUAL_JOURNAL`. Bounded like `source_module`, because it is a key column of an index and an unbounded value can exceed the B-tree tuple limit |
| `source_entity_id` | `UUID` | no | Identity of that entity, for drill-down. Descriptive: **not** a foreign key (`INV-16`) |
| `source_reference` | `TEXT` | no | The durable idempotency identity, unique per tenant and module (`INV-7`) |
| `event_code` | `TEXT` | no | Semantic posting event the legs were resolved from, e.g. `SAVINGS_DEPOSIT` |
| `request_fingerprint` | `TEXT` | no | SHA-256, hex, of the canonical request — source triple, event, entry type, branch, correction/reversal lineage, dates and currency. Never the raw payload, never the resolved legs |
| `posting_rule_version_id` | `UUID` | yes | The exact rule version that resolved the legs; null for a reversal or a manual journal. Column created here, foreign key added by #44's migration |
| `corrects_posting_request_id` | `UUID` | yes | The request this replacement posting corrects, after its journal was reversed |
| `business_date` | `DATE` | no | The tenant business date when the posting was made |
| `transaction_date` | `DATE` | no | When the source event occurred |
| `value_date` | `DATE` | no | From when it affects interest or float |
| `posting_date` | `DATE` | no | The day whose books it lands in; selects the period |
| `currency_code` | `CHAR(3)` | no | The transaction currency of the request |
| `narrative` | `TEXT` | yes | Free text, at most 500 characters |
| `status` | `TEXT` | no | `PENDING` inside the posting transaction, `POSTED` once committed |
| `posted_at` | `TIMESTAMPTZ` | yes | The instant the journal became immutable; set exactly when `status` is `POSTED` |
| `correlation_id` | `TEXT` | yes | The request correlation the posting was made under |
| `request_id` | `TEXT` | yes | The `X-Request-Id` of the originating request |

Plus the mutable audit set: `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version`.

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_posting_request_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_posting_request_organisation_id` | `UNIQUE (organisation_id, id)` | Composite foreign-key target for `journal_entry` and for the correction link |
| `uq_posting_request_source` | `UNIQUE (organisation_id, source_module, source_reference)` | **The idempotency mechanism.** One financial effect per durable source identity, per tenant |
| `fk_posting_request_branch` | `FOREIGN KEY (organisation_id, branch_id)` | A request cannot name another tenant's branch |
| `fk_posting_request_corrects` | `FOREIGN KEY (organisation_id, corrects_posting_request_id)` | Correction lineage stays inside the tenant |
| `chk_posting_request_not_self_correction` | `CHECK (corrects_posting_request_id IS NULL OR corrects_posting_request_id <> id)` | A request cannot correct itself |
| `chk_posting_request_status` | `CHECK (status IN ('PENDING', 'POSTED'))` | The two adopted states |
| `chk_posting_request_posted_at` | `CHECK ((status = 'POSTED') = (posted_at IS NOT NULL))` | `posted_at` is set exactly when posted |
| `chk_posting_request_dates` | `CHECK (posting_date <= business_date AND transaction_date <= business_date)` | Neither date may follow the business date, mirroring `PostingDatePolicy` |
| `chk_posting_request_currency` | `CHECK (currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |
| `chk_posting_request_source_module` | `CHECK (source_module ~ '^[a-z][a-z0-9_]{0,63}$')` | A module name, lower-case, bounded |
| `chk_posting_request_source_entity_type` | `CHECK (source_entity_type ~ '^[A-Z][A-Z0-9_]{0,63}$')` | An entity kind, upper-case, bounded: it is a key column of `idx_posting_request_source_entity` |
| `chk_posting_request_source_reference` | `CHECK (char_length(source_reference) BETWEEN 1 AND 200 AND btrim(source_reference) <> '')` | Bounded, and genuinely non-blank: `'   '` passes a length check and would make every later operation of that module a retry of the first |
| `chk_posting_request_event_code` | `CHECK (event_code ~ '^[A-Z][A-Z0-9_]{0,63}$')` | An event code, upper-case, bounded |
| `chk_posting_request_fingerprint` | `CHECK (request_fingerprint ~ '^[0-9a-f]{64}$')` | A SHA-256 digest, lower-case hex |
| `chk_posting_request_narrative` | `CHECK (narrative IS NULL OR char_length(narrative) <= 500)` | Bounded free text |
| `chk_posting_request_version` | `CHECK (row_version >= 0)` | Convention |

`request_fingerprint` is what lets issue #42 tell a safe retry from a conflicting reuse of the
same key without storing the request. Issue #89 (ADR 0023) settled its final composition: it is
computed by the engine over the caller's own inputs — the source triple, the event code, the entry
type, the branch, the correction and reversal lineage, the transaction/value/posting dates as the
caller asserted them (each absent when omitted; #357 replaced the resolved dates, which the row's
own date columns still record), the functional currency, the product class selector, and the
caller's asserted financial facts (`PostingIntent.Facts`, sorted, each amount settled to
`MoneyPolicy.STORAGE_SCALE` before hashing so a caller-supplied `500.0` and `500.00` hash
identically, each with its `positionReference`, which identifies the subsidiary position the amount
moved and so makes a re-presented reference against a different position a conflict rather than a
replay) — encoded field-by-field as a null/present marker byte plus, when present, a fixed 4-byte
length and the value's UTF-8 bytes, never a delimiter-joined string a value could itself contain. It
is deliberately **not** computed over the resolved legs: the claim happens before a rule-resolved
posting's legs are asked for, so nothing the digest covers may depend on resolving them. The product
class and financial facts are what still give a rule-resolved posting selector- and amount-level
discrimination without that resolution — they are the caller's own asserted inputs, known before any
rule ever runs (see ADR 0023 for why, and for the idempotency-contract consequence of the
branch/lineage widening).

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_posting_request_source_entity` | `(organisation_id, source_module, source_entity_type, source_entity_id, id DESC)` | Q5 drill-down from a business entity to its postings — *"every posting this deposit produced"*. Ends in the keyset column so one index serves both the drill-down and the paging order; without it a later page of a busy entity costs more than an earlier one |
| `uq_posting_request_corrects` | `UNIQUE (organisation_id, corrects_posting_request_id) WHERE corrects_posting_request_id IS NOT NULL` | The correction foreign key, and *"what replaced this request"*. Partial, because almost no request corrects another. **Unique**, because a request is replaced at most once: two attempts with different source references would otherwise each produce a journal and duplicate the replacement effect |

`uq_posting_request_source` is the third index and serves the idempotency claim directly.

**Two foreign keys deliberately get no index, and the reason is stated rather than left as an
oversight of `V1`'s rule.** `branch_id` is never a lookup key here — branch reporting reads
`journal_line`, whose branch index is issue #49's — and `branch` rows are never deleted, so the
index would only ever be maintained, never read. `posting_rule_version_id` receives its foreign key
and its index together in #44's migration, where the reporting question *"which postings used this
rule version"* first has an answer. This table receives one row per financial transaction, roughly
200,000 a day at the design envelope, and every index on it is paid on every one of them.

### `journal_entry`

The balanced header. Never updated and never deleted once committed: no `updated_at`, no
`updated_by`, no `row_version`, and `REVOKE UPDATE, DELETE` from the application role by `V42`.
`line_count` is still a plain column, but since `V50` it is part of the agreement key's target, so
it cannot be raised under lines that carry the old count, by the owner either — see [the line-count
key](#the-line-count-key-v50).

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `branch_id` | `UUID` | yes | The branch the journal is booked to |
| `branch_key` | `UUID` | no | **Generated** (`V40`): `branch_id`, or the all-zero UUID when the journal has no branch. The NULL-safe form of the branch, which is what lets `fk_journal_line_entry_agreement` compare it |
| `posting_request_id` | `UUID` | no | The request that produced this journal; unique, so a request produces at most one |
| `fiscal_period_id` | `UUID` | no | The period `posting_date` resolved to, bound at posting time (`INV-9`) |
| `entry_number` | `BIGINT` | no | Gapless, tenant-scoped, from `reference_sequence` code `JOURNAL` |
| `entry_type` | `TEXT` | no | `STANDARD`, `MANUAL` or `REVERSAL` |
| `reverses_journal_entry_id` | `UUID` | yes | The journal this one reverses; set exactly when `entry_type` is `REVERSAL` |
| `business_date` | `DATE` | no | Copied from the request |
| `transaction_date` | `DATE` | no | Copied from the request |
| `value_date` | `DATE` | no | Copied from the request |
| `posting_date` | `DATE` | no | Copied from the request; the period selector |
| `currency_code` | `CHAR(3)` | no | The transaction currency every line shares, or the functional currency when the lines are mixed (restated by `V48`); no key compares it with the lines' |
| `functional_currency_code` | `CHAR(3)` | no | The tenant's functional currency at posting time |
| `total_debit_functional` | `NUMERIC(23, 6)` | no | Sum of the debit lines' `functional_amount` |
| `total_credit_functional` | `NUMERIC(23, 6)` | no | Sum of the credit lines' `functional_amount`; equal to the debit total |
| `line_count` | `INTEGER` | no | How many lines the journal has; at least two |
| `narrative` | `TEXT` | yes | Free text, at most 500 characters |
| `posted_at` | `TIMESTAMPTZ` | no | The instant the journal became immutable |
| `created_at` | `TIMESTAMPTZ` | no | When the row was written |
| `created_by` | `UUID` | yes | The actor of the posting |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_journal_entry_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_journal_entry_organisation_id` | `UNIQUE (organisation_id, id)` | Composite foreign-key target for the reversal link and #48's manual journal. It stopped being `journal_line`'s target in `V40` |
| `uq_journal_entry_line_agreement` | `UNIQUE (organisation_id, id, fiscal_period_id, posting_date, functional_currency_code, branch_key)` | `V40`, rebuilt by `V48` without `currency_code`: the foreign-key target that makes a line agree with its header on period, posting date, functional currency and branch. Unique only because `(organisation_id, id)` already is; it exists to be referenced |
| `uq_journal_entry_number` | `UNIQUE (organisation_id, entry_number)` | Gapless numbering is also unique numbering; Q5 drill-down by entry number |
| `uq_journal_entry_posting_request_branch` | `UNIQUE (organisation_id, posting_request_id, branch_key)` | V70 (#519): a request produces at most one journal per branch. It replaces V7's `uq_journal_entry_posting_request`, which V70 drops |
| `fk_journal_entry_posting_request` | `FOREIGN KEY (organisation_id, posting_request_id)` | Lineage stays inside the tenant |
| `fk_journal_entry_fiscal_period` | `FOREIGN KEY (organisation_id, fiscal_period_id)` | A journal cannot bind to another tenant's period |
| `fk_journal_entry_branch` | `FOREIGN KEY (organisation_id, branch_id)` | A journal cannot be booked to another tenant's branch |
| `fk_journal_entry_reverses` | `FOREIGN KEY (organisation_id, reverses_journal_entry_id)` | A reversal cannot point across tenants |
| `chk_journal_entry_number` | `CHECK (entry_number > 0)` | Numbering starts at one |
| `chk_journal_entry_type` | `CHECK (entry_type IN ('STANDARD', 'MANUAL', 'REVERSAL'))` | The three adopted types |
| `chk_journal_entry_reversal_link` | `CHECK ((entry_type = 'REVERSAL') = (reverses_journal_entry_id IS NOT NULL))` | A reversal always names its original, and nothing else does |
| `chk_journal_entry_not_self_reversal` | `CHECK (reverses_journal_entry_id IS NULL OR reverses_journal_entry_id <> id)` | A journal cannot reverse itself |
| `chk_journal_entry_balanced` | `CHECK (total_debit_functional = total_credit_functional)` | The header half of `INV-4` |
| `chk_journal_entry_total_positive` | `CHECK (total_debit_functional > 0)` | An empty journal is unrepresentable |
| `chk_journal_entry_line_count` | `CHECK (line_count >= 2)` | Double entry needs two sides |
| `chk_journal_entry_dates` | `CHECK (posting_date <= business_date AND transaction_date <= business_date)` | Mirrors the request |
| `chk_journal_entry_currency` | `CHECK (currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |
| `chk_journal_entry_functional_currency` | `CHECK (functional_currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |
| `chk_journal_entry_narrative` | `CHECK (narrative IS NULL OR char_length(narrative) <= 500)` | Bounded free text |
| `chk_journal_entry_branch_not_nil` | `CHECK (branch_id IS DISTINCT FROM '00000000-0000-0000-0000-000000000000')` | `V40`: keeps the all-zero UUID, which `branch_key` uses for "no branch", from also being a real branch |

The header constraints cover only what one row can see. `INV-4` is *enforced* by the posting
engine's verification read inside the posting transaction — see
[enforcing the balance invariant](../architecture/accounting-foundation.md#enforcing-the-balance-invariant)
— *refused at commit* by `V46`'s deferred constraint trigger `trg_journal_entry_balanced` (#361,
[ADR 0047](../adr/0047-commit-time-journal-balance-trigger.md)), and *detected* after the fact by
the [header-versus-lines proof](#journal-integrity-proofs) for what the owner can still plant past
it. See [commit-time balance](#commit-time-balance-v46).

What the database does refuse, from `V40`, is a line that disagrees with its header about *where* it
is booked. The verification read also proves each line's denormalised `branch_id`,
`fiscal_period_id`, `posting_date`, `currency_code` and `functional_currency_code` match the
header's, and the reporting reads depend on that, because they read those columns off the line
rather than joining the header. Before `V40` the foreign keys tied a line to a *valid* branch and
period but never to *its header's*, so a balanced journal whose lines were filed against another
period was a legal row. `fk_journal_line_entry_agreement` now closes that — see
[header agreement](#header-agreement-and-the-journal-proofs-v40) — and the verification read stays
as the second line of defence. Since `V48` the key no longer compares the transaction currency,
so that one journal may hold lines in several (#122); a line's currency is held to its
**account's** instead, by `fk_journal_line_account_currency`.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_journal_entry_reversal_once` | `UNIQUE (organisation_id, reverses_journal_entry_id) WHERE reverses_journal_entry_id IS NOT NULL` | At most one reversal per journal (`INV-6`), and *"has this journal been reversed"* in one lookup |
| `idx_journal_entry_posting_date` | `(organisation_id, posting_date, id)` | The header-versus-lines proof query, which is bounded by tenant and date range; and *"the journals of this period"* in posting order |

`fiscal_period_id` and `branch_id` get no index here. A period *is* a `posting_date` range, so every
query that would filter by period filters by the indexed date instead; and branch reporting is a
`journal_line` question, whose index is #49's. Both parents are never deleted.

### `journal_line`

One debit or credit against one GL account. The largest table in the schema — roughly 800,000 rows a
day at the design envelope — and the one every aggregate reads, so it deliberately denormalises
`branch_id`, `fiscal_period_id`, `posting_date` and the currency codes from its header. From `V40`
the copies are held equal to the header's by a composite foreign key ([header
agreement](#header-agreement-and-the-journal-proofs-v40)), so they cannot disagree at insert and —
because that key also stops the header's copy changing under its lines — cannot drift by an `UPDATE`
of those columns either. Since `V50` the key also carries the header's declared line count
(`entry_line_count`), which, with the line number's `CHECK`, stops a line being **added** to a
journal that has already committed with the lines it declared ([the line-count
key](#the-line-count-key-v50); `V13`'s trigger did this until then). A late append would otherwise
change a journal's balance and its line count without any protected row being touched.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `journal_entry_id` | `UUID` | no | The header |
| `line_number` | `INTEGER` | no | Stable ordinal within the journal, `1`-based |
| `gl_account_id` | `UUID` | no | The account debited or credited; `ACTIVE` and `POSTABLE` at posting time, enforced by the engine |
| `branch_id` | `UUID` | yes | Copied from the header, and held equal to it by `fk_journal_line_entry_agreement` (`V40`) |
| `branch_key` | `UUID` | no | **Generated** (`V40`): `branch_id`, or the all-zero UUID when the line has no branch. The NULL-safe form of the branch the agreement key compares; never written |
| `fiscal_period_id` | `UUID` | no | Copied from the header, and held equal to it by `fk_journal_line_entry_agreement` |
| `posting_date` | `DATE` | no | Copied from the header, and held equal to it by `fk_journal_line_entry_agreement`; the read-path key |
| `direction` | `TEXT` | no | `DEBIT` or `CREDIT`; carries the sign |
| `currency_code` | `CHAR(3)` | no | The transaction currency; held equal to its **account's** by `fk_journal_line_account_currency` (`V48`). `V40`'s agreement key held it to the header's until `V48` rebuilt the key without it |
| `amount` | `NUMERIC(23, 6)` | no | In the transaction currency, always positive |
| `functional_currency_code` | `CHAR(3)` | no | The tenant's functional currency; held equal to the header's by `fk_journal_line_entry_agreement` |
| `functional_amount` | `NUMERIC(23, 6)` | no | In the functional currency, always positive; the balance invariant is over this column |
| `exchange_rate` | `NUMERIC(20, 10)` | no | Transaction to functional, positive; exactly `1` whenever the two currency codes are equal (`chk_journal_line_same_currency_identity`) |
| `signed_functional_amount` | `NUMERIC(23, 6)` | no | **Generated**: `functional_amount` for a debit, its negation for a credit. For ad-hoc and reconciliation SQL |
| `source_module` | `TEXT` | no | The module that owns the subsidiary position this line moved, for Q6 without a join; the requesting module when the line moves no position. **Not** simply copied from the request — see below |
| `subledger_reference` | `TEXT` | yes | The product-owned position this line moved, for Q5 and Q6 drill-down. Descriptive, no foreign key (`INV-16`), at most 200 characters |
| `narrative` | `TEXT` | yes | Free text, at most 500 characters |
| `created_at` | `TIMESTAMPTZ` | no | When the row was written |
| `created_by` | `UUID` | yes | The actor of the posting |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_journal_line_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_journal_line_entry_number` | `UNIQUE (organisation_id, journal_entry_id, line_number)` | Deterministic line numbering within a journal, and the journal-drill-down path |
| `fk_journal_line_entry_agreement` | `FOREIGN KEY (organisation_id, journal_entry_id, fiscal_period_id, posting_date, functional_currency_code, branch_key) REFERENCES journal_entry (organisation_id, id, fiscal_period_id, posting_date, functional_currency_code, branch_key)` | `V40`, replacing `V7`'s `fk_journal_line_entry`, rebuilt by `V48` without `currency_code`: a line cannot belong to another tenant's journal, **and** cannot be filed against a period, posting date, functional currency or branch other than its header's |
| `fk_journal_line_account_currency` | `FOREIGN KEY (organisation_id, gl_account_id, currency_code) REFERENCES gl_account (organisation_id, id, currency_code)` | `V48`, replacing `V7`'s `fk_journal_line_account`: a line cannot post to another tenant's account, is in its account's currency, and freezes that currency (`23503` on an update of a referenced account's) |
| `fk_journal_line_branch` | `FOREIGN KEY (organisation_id, branch_id)` | A line cannot be booked to another tenant's branch |
| `fk_journal_line_fiscal_period` | `FOREIGN KEY (organisation_id, fiscal_period_id)` | A line cannot bind to another tenant's period |
| `chk_journal_line_number` | `CHECK (line_number > 0)` | Ordinals are 1-based |
| `chk_journal_line_direction` | `CHECK (direction IN ('DEBIT', 'CREDIT'))` | Direction carries the sign (`INV-3`) |
| `chk_journal_line_amount` | `CHECK (amount > 0)` | No zero or negative line (`INV-3`) |
| `chk_journal_line_functional_amount` | `CHECK (functional_amount > 0)` | The invariant column cannot be zeroed by a conversion defect |
| `chk_journal_line_exchange_rate` | `CHECK (exchange_rate > 0)` | A rate is a positive ratio (`INV-1`) |
| `chk_journal_line_same_currency_identity` | `CHECK (currency_code <> functional_currency_code OR (amount = functional_amount AND exchange_rate = 1))` | `V40`: a line in the functional currency converts to itself at par. Without it a same-currency line could carry a rate of 7 and a functional amount of 777 for an amount of 100, and the balance, which is over `functional_amount`, would be right in the wrong amounts. **Relaxed deliberately by #122** for the lines that are not in the functional currency; it says nothing about them, and the engine checks their conversion instead (ADR 0050 decision 4) |
| `chk_journal_line_currency` | `CHECK (currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |
| `chk_journal_line_functional_currency` | `CHECK (functional_currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |
| `chk_journal_line_source_module` | `CHECK (source_module ~ '^[a-z][a-z0-9_]{0,63}$')` | Mirrors the request |
| `chk_journal_line_subledger_reference` | `CHECK (subledger_reference IS NULL OR char_length(subledger_reference) BETWEEN 1 AND 200)` | Bounded, non-blank when present |
| `chk_journal_line_narrative` | `CHECK (narrative IS NULL OR char_length(narrative) <= 500)` | Bounded free text |
| `chk_journal_line_branch_not_nil` | `CHECK (branch_id IS DISTINCT FROM '00000000-0000-0000-0000-000000000000')` | `V40`: keeps the all-zero UUID, which `branch_key` uses for "no branch", from also being a real branch |

Nothing at the database level requires `gl_account_id` to be `ACTIVE` and `POSTABLE`. Status is a
property of the account *at posting time*, and an account legitimately becomes `INACTIVE` after it
has received lines, so a foreign key over `(organisation_id, id, status)` would either reject the
deactivation or invalidate history. The engine enforces eligibility through
`GlAccountPostingPolicy`; the schema enforces tenant scope.

**`source_module` names the module that owns the position, and a reversal is where that matters.**
The column exists so that Q6 — *"every line that moved this subsidiary position"* — is one range
scan over `idx_journal_line_subledger`, whose key is
`(organisation_id, source_module, subledger_reference, posting_date, id)`. A query using that index
names the owning module, because that is the only module whose positions the caller is asking
about.

A reversal is posted by accounting: its `posting_request.source_module` is the constant
`accounting`, which is right — the *request* really is accounting's. But `JournalReversalService`
mirrors each original line including its `subledger_reference`, so if the line simply copied its
request's module, a reversed savings deposit would leave the original under `('savings', 'SAV-1')`
and the reversal under `('accounting', 'SAV-1')`. The Q6 query would return the debit and not the
credit that cancels it, and the position would read as still holding an amount the general ledger
has given back. Control-account totals would still agree, because they aggregate by account alone
— which is the worse failure, not the milder one: the aggregate matches while the drill-down meant
to explain a break contradicts it. Issue #43 requires that read models see a reversal as an
ordinary immutable entry, and that is only true if both halves answer the same query.

So a line's `source_module` is taken from **the leg** when the leg carries a `subledgerReference`,
and from the request otherwise. `PostingLeg` carries `subledgerModule` alongside
`subledgerReference` for exactly this, and the reversal's mirror copies both. The request's own
`source_module` is unchanged and still says `accounting`; the two columns answer different
questions and are allowed to differ.

The alternative was to leave the column copying the request and make a sub-ledger query walk
`journal_entry.reverses_journal_entry_id`. That costs the join the partial index exists to avoid
and loses the range scan Q6's block budget depends on.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_journal_line_account_date` | `(organisation_id, gl_account_id, posting_date, id) INCLUDE (direction, functional_amount, branch_id, journal_entry_id)` | Q1, Q3 movements, Q7 keyset pages, and the header-versus-lines proof's inner aggregate. The one index that carries the ledger's read load |

`uq_journal_line_entry_number` is the second index and serves Q5 — *"the lines of this journal"*
— as well as the entry foreign key. `gl_account_id` is served by the read-path index. `branch_id`
and `fiscal_period_id` get no index here, for the reasons given under `journal_entry`; the branch
trial-balance index `idx_journal_line_branch_account_date` is #49's and the sub-ledger index
`idx_journal_line_subledger` is #46's, each created with its `EXPLAIN` plan.

### What `V7` proves before it merges

Every constraint above is exercised against PostgreSQL 18 through Testcontainers by
`JournalSchemaIntegrationTests`, asserting the *named* constraint rather than merely the exception
type: a zero and a negative amount; an unbalanced header; a one-line header; a `REVERSAL` with no
link and a `STANDARD` with one; a self-reversal; a second reversal of one journal; a line, a
journal and a reversal that cross tenants; a duplicate source reference; a `POSTED` request with
no `posted_at`; and the generated `signed_functional_amount` for both directions. The `V7`
backfill is proved by asserting every organisation has all three `reference_sequence` rows
afterwards, including the `V3` bootstrap tenant that had none.

`AccountingQueryPlanTests` seeds the fixture the foundation specifies and asserts the Q1 and Q5
plans against their shared-block budgets, which is what makes the index choices above a test
rather than a paragraph.

### `trg_journal_line_append_guard`

> **Dropped by `V50` (#419, [ADR 0052](../adr/0052-journal-line-count-constraint-replaces-append-guard.md)).**
> This section records what `V13` shipped and why; [the line-count key](#the-line-count-key-v50)
> is what holds the rule now. The trigger's join to `journal_entry` took a relation-level `SIREAD`
> lock over every tenant's headers, so postings in different tenants aborted each other with
> `40001`. Nothing below this note describes live schema, and the limits it lists are superseded
> there.

`V42`'s `REVOKE UPDATE, DELETE` (issue #359, closing #54) stops a committed journal being altered or
removed by the application role. It does not
stop one being **appended to**. A transaction holding only `INSERT` on `journal_line` can add a
third line to a journal that committed yesterday with two: the header is never written, so no
protected row is touched, and the journal's balance and its line count change anyway.
`PostingEngine.verifyHeaderAgainstLines` cannot catch it, because that read runs inside the
transaction that creates the journal and is never run again; the header-versus-lines proof query
would only *detect* it, after the fact.

`V13` closed it with the repository's first trigger (`V46` added the second, on
`journal_entry`; `V50` has since dropped this one). It was statement-level, reads the
inserted rows from a transition table, and holds exactly one predicate. This is the whole of it, and
`V13` transcribes it verbatim:

```sql
CREATE FUNCTION fn_journal_line_append_guard() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY INVOKER
    SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
    offending_entry UUID;
    declared_count INTEGER;
    present_count BIGINT;
BEGIN
    -- One set-based pass over the statement's own rows: count what each journal it touched now
    -- holds, and stop at the first journal holding more than its header declares. LIMIT 1 because
    -- the statement is refused whole - naming one offender is enough to diagnose it, and finding
    -- the rest costs a full aggregate over every journal the statement touched.
    SELECT counted.journal_entry_id, entry.line_count, counted.present
      INTO offending_entry, declared_count, present_count
    FROM (
        SELECT line.organisation_id, line.journal_entry_id, count(*) AS present
        FROM journal_line line
        WHERE (line.organisation_id, line.journal_entry_id) IN (
            SELECT touched.organisation_id, touched.journal_entry_id FROM inserted touched
        )
        GROUP BY line.organisation_id, line.journal_entry_id
    ) counted
    JOIN journal_entry entry
      ON entry.organisation_id = counted.organisation_id
     AND entry.id = counted.journal_entry_id
    WHERE counted.present > entry.line_count
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION
            'journal_entry % declares line_count % but now holds % journal_line rows; a '
            'committed journal cannot grow a line'
            , offending_entry, declared_count, present_count
        USING ERRCODE = 'check_violation',
              HINT = 'Correction is a new REVERSAL entry, never an append to an existing journal.';
    END IF;

    -- AFTER STATEMENT: the return value is ignored, and NULL is the convention for saying so.
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_journal_line_append_guard
    AFTER INSERT ON journal_line
    REFERENCING NEW TABLE AS inserted
    FOR EACH STATEMENT
    EXECUTE FUNCTION fn_journal_line_append_guard();

COMMENT ON FUNCTION fn_journal_line_append_guard() IS
    'Refuses an INSERT that would leave any journal holding more journal_line rows than its '
    'header''s line_count declares. Statement-level and set-based: it reads the statement''s NEW '
    'TABLE once, never once per row. Raises check_violation (23514) so the failure lands in the '
    'same class as the CHECK constraints beside it; Spring renders that as '
    'DataIntegrityViolationException. SECURITY INVOKER, and search_path pinned so a temporary '
    'table cannot shadow journal_line and be counted in its place.';
COMMENT ON TRIGGER trg_journal_line_append_guard ON journal_line IS
    'The only trigger in this schema, and the prevention half of journal immutability that issue '
    '#54''s REVOKE UPDATE, DELETE cannot cover: a revoke stops a committed journal being changed '
    'or removed, not a later transaction appending a line to it. Bounded deliberately - it does '
    'not stop a NEW journal_entry being written, because a reversal is exactly that, and it is '
    'airtight against an actor who can also UPDATE line_count only once #54 has landed.';
```

**`V13` proves the ledger clean before it installs the guard over it.** `CREATE TRIGGER` does not
evaluate the rows already in the table — measured on `postgres:18.4`, a journal declaring
`line_count` 2 while holding three lines accepts the trigger without complaint — so a violation
that predates the migration would sit underneath a guard asserting it cannot happen. That is this
migration's own failure arriving one day early, and exactly the "claims more than it closes"
problem the limits below are written to avoid. So `V13` opens with a `DO` block counting journals
whose lines exceed their header's `line_count`, using **the guard's own predicate** so the two
cannot disagree about what a violation is, and raises if it finds any. An *under*-count journal is
not a violation and does not block the deploy, consistent with `<=`.

It fails the deployment rather than warning, deliberately: the alternative is to install the guard,
report nothing, and let `INV-5` assert about a ledger nobody verified. The repair is not automated,
also deliberately — reconciling a journal whose lines disagree with its header is an accounting
decision about which row is wrong and what a correcting reversal should say, not something a
migration may guess at. The message names the total and the first offender so an investigation has
somewhere to start. Production cannot have produced such a journal, because `writeJournal` writes
exactly `line_count` lines, re-reads them through `verifyHeaderAgainstLines` and only then marks
the request `POSTED`, all in one transaction; the check is expected to pass everywhere, and on a
fresh database it reads an empty table.

**The failure is `check_violation`, SQLSTATE 23514.** Not the plpgsql default `raise_exception`
(`P0001`). This is a check a row-level `CHECK` cannot express and it belongs in the same class as
the `CHECK` constraints it sits beside, so Spring renders it as `DataIntegrityViolationException`
like every other constraint failure in this schema rather than as an `UncategorizedSQLException`.
Nothing translates it into an API error, on purpose: no endpoint inserts a journal line, so
tripping this guard is an engine or store defect rather than a caller mistake — the same category
as `verifyHeaderAgainstLines`' own check, which is an `IllegalStateException` and a 500.

**`SECURITY INVOKER` and a pinned `search_path`, both written out rather than left to a default.**
The function only reads two tables the caller has just written to, so `DEFINER` would confer
nothing the caller does not already hold — and would be inert today anyway, because the application
connects as the initdb bootstrap superuser, which owns every table. `SET search_path = pg_catalog,
public, pg_temp` is not decoration: PostgreSQL searches the temporary schema before everything else
for relations unless `pg_temp` is named explicitly, so without the pin a caller could
`CREATE TEMP TABLE journal_line` and have the guard count an empty decoy while the real append
proceeded. Naming `pg_temp` last moves it out of that implicit first position, and `pg_catalog`
first fixes `count()` and `format()` as well. The transition table is resolved by the executor
rather than through `search_path`, so the pin does not affect it.

**It lives in `public`, beside the tables it guards.** `V6` installed `btree_gist` into a dedicated
`extensions` schema because jOOQ codegen reads `inputSchema = "public"` with no excludes and would
generate the extension's routines into `com.finaxis.platform.jooq` on every build. A trigger
function does not have that problem: jOOQ's `includeTriggerRoutines` defaults to `false` and
`PostgresDatabase` applies it by excluding `pg_proc` rows whose `prorettype` is `trigger`, so a
function that `RETURNS trigger` is invisible to codegen wherever it lives. That is also why the
guard is a trigger function rather than the `SECURITY DEFINER` helper the issue first proposed: a
helper returning `void` would generate.

**Statement-level, not row-level.** The engine writes all of a journal's lines in one statement, so
the guard runs once per posting rather than once per line, and the transition table hands it the set
of journals the statement touched with no per-row accumulation. `RETURN NULL` is correct: an
`AFTER … FOR EACH STATEMENT` trigger's return value is ignored, and `NULL` is the convention for
saying so.

**The cost, bounded honestly.** For an ordinary two-line posting the recount is one index range scan
against `uq_journal_line_entry_number (organisation_id, journal_entry_id, line_number)`, which
covers the count's whole predicate and which the schema already carries for Q5. A bulk statement
does not pay that per journal: it pays one grouped pass plus the transition table the executor
materialises, measured at roughly 5% on the 200,000-line query-plan seed (14.4s to 15.2s on
`postgres:18.4`). Neither shape scans the largest table in the schema.

**`<=`, not `=`, and the choice is load-bearing.** The trigger refuses only `present > line_count`.
Under an equality predicate a statement inserting the first line of a two-line journal fails at
once, because 1 ≠ 2 — and every fixture that builds a journal row by row does exactly that:
`JournalSchemaFixture.insertBalancedJournal` writes the header and then each line as its own
auto-commit statement, and `JournalSchemaIntegrationTests`, `JooqJournalStoreIntegrationTests`,
`ManualJournalSchemaIntegrationTests` and `ControlAccountReplacementIntegrationTests` all go
through it. An under-count is the normal intermediate state of a journal being built.
(`AccountingQueryPlanTests`' 200,000-line seed is the opposite shape — one set-based statement
carrying all four lines of each journal against a header declaring four — so it passes either
predicate and is not evidence either way.) Nothing is lost by the weaker form: for every journal the
engine commits, `<=` and `=` coincide, because `writeJournal` inserts the header, inserts the lines,
re-reads them through `verifyHeaderAgainstLines` and only then calls `markPosted`, all inside one
transaction, so a committed journal holding **fewer** lines than it declares is unreachable. `<=` is
the weakest predicate that still refuses the append, which is the one to choose: a stronger one buys
nothing the verification read does not already prove, and costs the fixtures. The extra line still
trips the guard when it arrives.

**Why no `CHECK`, unique index or foreign key can express this.** The predicate compares an
aggregate over one table with a column on another table's row. A `CHECK` sees exactly one row, and
PostgreSQL rejects a `CHECK` containing a subquery outright. `uq_journal_line_entry_number` already
prevents a duplicate ordinal, but the appended line simply takes `line_number = 3` and violates
nothing; no index can express a bound whose value lives on another table's row. A foreign key
relates a row to a row and carries no cardinality bound in either direction, and `EXCLUDE` compares
*pairs* of rows, not counts. `line_count` cannot be made a generated column computed from the
lines, because a generated column may reference only the row being written. So it is a trigger or
nothing, which is why [ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md)
exists and states what a trigger has to meet to be admitted here.

**Four limits, stated because a guard described as closing more than it closes is worse than no
guard.**

**(a) `line_count` is mutable to the owner only, so `V13` is complete against the application
role from `V42`.** `journal_entry.line_count` is a plain column, and deliberately has no
`updated_at` to betray a write. A role that can `INSERT` a `journal_line` **and**
`UPDATE journal_entry` can set `line_count = 3` first and then append, and the guard sees 3 ≤ 3
and permits it. What `V13` closes is the append an actor holding only **`INSERT`** can perform;
`V42`'s `REVOKE UPDATE, DELETE ON journal_entry` (issue #359, which delivers #54's privilege model)
closes the rest for the application role. The two are complementary and neither is sufficient
alone. `V13`'s own header says the guard is complete only once #54 lands; `V42`'s header supersedes
it, as `V16` superseded a `V7` comment.

The `REVOKE` binds only because the application no longer connects as the owner. PostgreSQL does
not consult privileges for a table's owner, and a superuser bypasses them outright, so the owner
(Flyway's role) can still raise `line_count`, `ALTER TABLE journal_line DISABLE TRIGGER`, or
rewrite any row. That residual is operational: the owner's credentials are Flyway's, never the
application's (`docs/operations/coolify-deployment.md`, "Database roles").

**(d) The guard fires on `INSERT` only.** `UPDATE journal_line SET journal_entry_id = …` moves a
line from one journal to another and trips nothing; `DELETE` removes one silently. Neither is an
append and both are what `V42`'s `REVOKE UPDATE, DELETE` refuses the application role, but a reader
taking "a committed journal cannot grow a line" as an unqualified claim should know where the
sentence stops.

**(b) No lock is taken on the header, so a residual concurrency window exists in theory.** The count
is evaluated once per statement with no lock on `journal_entry`. Under `READ COMMITTED`, if a
journal were ever committed holding *fewer* lines than it declares, two concurrent transactions
could each append one, each see its own count satisfied, and both commit — leaving the journal over
its declared count. The posting path itself no longer runs there: per
[ADR 0025](../adr/0025-serializable-posting-and-the-covering-period-lock.md) it runs at
`SERIALIZABLE`, where two appenders to one journal each read the count the other writes to, which is
a read-write dependency SSI detects, so one of them aborts with `40001` instead of committing. That
narrows the window rather than closing it, and it is worth being precise about how: any writer
reaching `journal_line` from outside the posting path — a migration, a repair script, an
`INSERT` issued at the default isolation level — is still at `READ COMMITTED` and the theoretical
window is unchanged for it. Production cannot reach it either way, for the reason given above:
`writeJournal`'s
verification read and `markPosted` share a transaction, so no under-count journal is ever committed.
Closing it properly would need `SELECT … FOR UPDATE` on the header, which serialises every posting
in a tenant behind its own header row for no invariant production can violate — and which the same
revoke that makes this guard matter would take away, per [serialisation never relies on a row lock
over the immutable tables](#serialisation-never-relies-on-a-row-lock-over-the-immutable-tables). The
residual is recorded, not fixed.

**(c) A new `journal_entry` is not blocked, deliberately.** Nothing here prevents a later
transaction inserting a *new* journal, with or without lines. That is the ledger working as
designed: a reversal is exactly that. It also means `V13` does not make the ledger physically
immutable. It closes one hole — lines appended to a journal that already exists — and the claim
this document makes is bounded to that.

### What `V13` proves before it merges

`JournalLineAppendGuardIntegrationTests` is a sibling of `JournalSchemaIntegrationTests` rather than
more cases inside it, because the production shapes need the posting engine and the two classes
together would cross Detekt's `LargeClass` ceiling. It proves the defect itself — a later
transaction appending a line to a journal that already holds the lines its header declares is
refused — and then every legitimate write shape the guard must leave alone: a journal built a line
at a time up to its declared count, the engine's own one-statement write, a set-based statement
feeding several journals at once (refused **whole** when one of them overshoots, with none of its
rows surviving), and a reversal writing an entirely new journal in a later transaction.

A trigger has no `pg_constraint` row, so `JournalSchemaFixture.assertViolates` — which matches a
constraint name in the failure's cause chain — has no name to match and is deliberately not used
there. Each refusal is asserted on both halves of what this specification promises instead: SQLSTATE
`23514`, which is what makes Spring render it as a `DataIntegrityViolationException` rather than an
uncategorised failure, and the raised message naming the journal that overshot. That is why the
message has to stay stable enough to assert, and why it names the journal, its declared `line_count`
and the count actually present.

Three properties behaviour alone cannot see are asserted against the catalogue directly: that the
guard is the only trigger on `journal_line`, statement-level and declared with a transition table;
that its function is `SECURITY INVOKER`, pins its `search_path` and returns `trigger`; and, as a
behavioural companion to the pin, that a temporary table named `journal_line` cannot shadow the
table the guard counts. Two of the three limits above ship as passing tests that record them:
raising `line_count` first lets the append through — limit (a), the residual #54 closes — and a
reversal is permitted — limit (c). Limit (b) is a concurrency residual production cannot reach and
is recorded rather than tested.

Two properties the guard leans on are load-bearing and easy to lose silently. **The guard does not
displace a foreign-key rejection**: the cross-tenant cases in `JournalSchemaIntegrationTests` each
add a third line to a two-line journal and keep asserting `fk_journal_line_account`,
`fk_journal_line_entry_agreement` and `fk_journal_line_fiscal_period`, because PostgreSQL queues an
immediate referential-integrity check as each row is inserted and queues the statement-level event
only when the statement finishes, so the key always fires first. Declaring any of those keys
`DEFERRABLE INITIALLY DEFERRED` would move its check past the guard and those three assertions would
start reporting the guard's message instead. **A header written by the same statement is visible to
the guard**: `AccountingQueryPlanTests`' seed writes headers and lines in one set-based statement
and is accepted, which is only possible because an `AFTER … FOR EACH STATEMENT` trigger reads a
snapshot that already includes the statement's own header rows. Without that the
`JOIN journal_entry` would match nothing and the guard would silently permit everything.

One existing test changed rather than gained coverage. `JooqJournalStoreIntegrationTests`' batched
line read built its journals at the fixture's default `line_count` of 2 and then wrote three lines
into each; the guard refuses that, and the headers now declare the lines they really hold. That is
the guard working on a fixture that was describing itself wrongly, not a concession to it.

`FinancialTransactionAtomicityFixture` needs no new probe: the trigger's only effects are raising or
not raising, so there is no durable write for a probe to observe.

### The line-count key (`V50`)

Issue #419, [ADR 0052](../adr/0052-journal-line-count-constraint-replaces-append-guard.md). It
replaces `V13`'s trigger, which is **dropped**, with declarative constraints that read nothing but
the row being written and the header it names.

| Object | Definition | Purpose |
| --- | --- | --- |
| `journal_line.entry_line_count` | `INTEGER NOT NULL`, no default, backfilled from the header | The header's declared `line_count`, copied |
| `chk_journal_line_number_within_count` | `CHECK (line_number BETWEEN 1 AND entry_line_count)` | A line is numbered inside the count it carries |
| `uq_journal_entry_line_agreement` | `UNIQUE (organisation_id, id, fiscal_period_id, posting_date, functional_currency_code, branch_key, line_count)` | The foreign-key target; same name, `line_count` added |
| `fk_journal_line_entry_agreement` | The same seven columns, `journal_line.entry_line_count` against `journal_entry.line_count` | A line's count is its header's |

With `V7`'s `uq_journal_line_entry_number` `(organisation_id, journal_entry_id, line_number)`, a
journal can never hold more than `line_count` lines. An actor holding only `INSERT` has three ways
to try, each refused by a different constraint: the next number (`line_count + 1`) fails the
`CHECK` (`23514`); a repeated number fails the unique (`23505`); a line claiming a count of its own
fails the key (`23503`). The header's `line_count` cannot be updated under its lines either
(`23503`), the owner included, which closes `V13`'s limit (a) for every role. `V46`'s deferred
trigger still enforces the exact count and the sums at commit, and the header-versus-lines proof
still detects what the owner plants with every trigger skipped.

**Why not the trigger.** `fn_journal_line_append_guard` joined its transition table to
`journal_entry`; its plan read the header table by sequential scan or by a full primary-key scan,
and under `SERIALIZABLE` that read is a relation-level `SIREAD` lock covering every tenant's
headers. Any other tenant's concurrent header insert then formed a read-write conflict with it. The
key reads one header row through its own tenant's index. Measurements are in the ADR.

**Cost and refusal.** The backfill rewrites `journal_line` and the key is rebuilt under
`ACCESS EXCLUSIVE` with `lock_timeout` 5 s, as `V40` and `V48` do, so it is meant for a ledger that
is small or empty. It refuses, naming the first line, to migrate a ledger holding a line numbered
above its header's count: a repair is an accounting decision. One transaction, not idempotent.
After `V50` the repository has **one** trigger, `V46`'s.

**A test fixture that inserts a `journal_line` sets `entry_line_count`** to its header's
`line_count`, or the insert fails the key. `JournalSchemaFixture.insertJournalLine` reads it from
the header unless a test passes one.

**Tests.** `JournalLineCountConstraintIntegrationTests` (every append shape refused by the
constraint that owns it; the legitimate write shapes; the `CHECK` dropped in a rolled-back owner
transaction to show it is what refuses; no trigger on `journal_line`) and
`JournalLineCountMigrationIntegrationTests` (the backfill and the refusal, on a scratch database
migrated to `V49`).

### Header agreement and the journal proofs (`V40`)

Issue #360. The accounting review's attack scripts, run against `postgres:18.4` and `19`, found
that a `journal_line` could carry a different period, posting date, currency pair or branch than
its header; that a same-currency line could carry an exchange rate of 7 and a functional amount of
777 for an amount of 100; and that the "header-versus-lines proof" was a test asserting an empty
result on a sound ledger, a query nobody had ever shown able to return a row. `V40` closes the
structural half of that and ships the proofs for the rest. It is declarative only — a generated
column, a unique key, a foreign key and three `CHECK`s — so it adds **no trigger** and
[ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md) does not apply.

**What it adds.**

| Object | Definition | Purpose |
| --- | --- | --- |
| `journal_entry.branch_key`, `journal_line.branch_key` | `UUID NOT NULL GENERATED ALWAYS AS (COALESCE(branch_id, '00000000-0000-0000-0000-000000000000')) STORED` | The NULL-safe form of the branch |
| `chk_journal_entry_branch_not_nil`, `chk_journal_line_branch_not_nil` | `CHECK (branch_id IS DISTINCT FROM '00000000-0000-0000-0000-000000000000')` | The all-zero UUID means "no branch" in `branch_key`, so no row may name it as a real one |
| `uq_journal_entry_line_agreement` | `UNIQUE (organisation_id, id, fiscal_period_id, posting_date, currency_code, functional_currency_code, branch_key)` | The foreign-key target. `V48` rebuilt it, same name, without `currency_code` |
| `fk_journal_line_entry_agreement` | `FOREIGN KEY` over the same seven columns on `journal_line` | A line agrees with its header on period, posting date, both currency codes and branch. `V48` rebuilt it, same name, over six: a line's transaction currency is now its account's (`fk_journal_line_account_currency`), so one journal may hold several |
| `chk_journal_line_same_currency_identity` | `CHECK (currency_code <> functional_currency_code OR (amount = functional_amount AND exchange_rate = 1))` | A functional-currency line converts to itself at par |

**A generated key, because `branch_id` is nullable.** A composite foreign key is `MATCH SIMPLE`
by default: if *any* referencing column is `NULL` the row is not checked at all. Putting `branch_id`
in the key would therefore exempt exactly the head-office and tenant-level lines, which carry no
branch, and `MATCH FULL` does not help — it refuses a key with a `NULL` in it, which would forbid
those lines altogether. Two keys, one on the five non-null columns and one on the branch, cannot
say "a branchless line belongs to a branchless header" either. `branch_key` can: both sides compute
the same non-null value from `branch_id`, so `NULL` compares equal to `NULL` and a `NULL` line under
a branched header is refused, in both directions. It is `STORED` because a virtual generated column
cannot be part of a key. The all-zero UUID is the stand-in for "no branch", which is why the two
`*_branch_not_nil` checks exist: without them a branch row that carried that identifier would match
every branchless line of its tenant, and the key's equivalence to `IS NOT DISTINCT FROM` would rest
on "nobody will ever insert it" instead of on a constraint. `branch.id` defaults to `uuidv7()`, so
no such branch exists today.

**`fk_journal_line_entry` is dropped, not kept beside it.** The new key subsumes it: it already
names the same tenant and the same journal. Keeping both would make every inserted line pay two
lookups for one fact, and give `journal_entry` and `journal_line` two foreign keys between them,
which jOOQ's code generator names ambiguously. Constraint violations that the old key reported as
`fk_journal_line_entry` — a line naming another tenant's journal — now report
`fk_journal_line_entry_agreement`.

**What the foreign key refuses, and the error.** An `INSERT` of a line whose period, posting date,
transaction or functional currency, or branch (including `NULL` against a non-`NULL` header, and the
reverse) is not its header's fails with SQLSTATE `23503`, naming `fk_journal_line_entry_agreement`.
`chk_journal_line_same_currency_identity` fails with `23514`. Both surface through Spring as
`DataIntegrityViolationException`. A foreign key checks as each row is inserted, before the
statement-level `trg_journal_line_append_guard` runs, so a disagreeing line that would also be an
over-count reports the key, not the guard.

The key is checked from the parent's side too. `UPDATE journal_entry` of any of those five columns
(or of `branch_id`, which moves `branch_key`) while the journal has lines is refused, because the
old key value would be left referenced, and an `UPDATE journal_line` of its own copies is refused by
the same key. That is a **consequence**, not the immutability claim: totals, `line_count`,
`entry_number` and the rest of both rows are protected from the application role by `V42`'s
`REVOKE UPDATE, DELETE` and role split (#359), not by this key, and stay rewritable by the owner.

**Partition-friendly, precisely.** The key leads with `organisation_id`, includes `posting_date`,
and is what a `journal_line` foreign key to a range-partitioned `journal_entry` would need as a
target, so the child table no longer has to be re-keyed to partition. It does **not** make either
table partitionable today: both primary keys are `(id)` and the alternate keys do not carry
`posting_date`, and PostgreSQL refuses a unique constraint on a partitioned table that omits the
partition column. The remaining redesign is #47's, and the decision about the `guid` convention
exception stays with it.

**Cost, stated rather than asserted.** One more unique index on `journal_entry`, written once per
posting (about 200,000 a day at the design envelope), and one more 16-byte column on each row of
both tables. `journal_line` gains **no** index: the foreign key is on the referencing side, and the
lookup per inserted line replaces the one `fk_journal_line_entry` made, so the number of probes per
line is unchanged. The existing `uq_journal_line_entry_number` serves the parent-side check.
Measured on `postgres:18.4` with a synthetic seed of 100,000 journals and 200,000 lines written by
set-based statements, three runs each of `V39` and `V40` on an otherwise idle machine: the new index
is about 10 MB (twice the size of `uq_journal_entry_organisation_id`, which it does not replace, so
roughly 100 bytes per journal at any scale), `journal_entry`'s heap grows from 19.1 to 20.6 MB and
`journal_line`'s from 36.3 to 39.1 MB, `journal_line`'s indexes are unchanged at 64.9 MB, and the
bulk insert takes about 5% longer for the headers (3.4 s to 3.6 s) and about 8% longer for the lines
(8.2 s to 8.9 s), which is the generated column and the wider key lookup. These are bulk-load
figures, not a throughput benchmark: #119's harness is where the cost of a posting at 2 and 200 legs
is measured, and this record does not substitute for it.

**How the migration runs.** `ADD COLUMN … GENERATED … STORED` rewrites the table under `ACCESS
EXCLUSIVE`, so `V40` sets `lock_timeout = '5s'` (the `V29` precedent) and is meant to run while the
journal tables are small or empty, which they are in the greenfield. It deliberately does **not**
use `NOT VALID` followed by `VALIDATE CONSTRAINT`: that split exists to shorten a validating scan
under a weaker lock, but the rewrite has already taken the stronger lock for the whole transaction,
so it would buy nothing here. Instead it first **proves the ledger it is about to constrain**:
a `DO` block counts lines that disagree with their header, lines that break the same-currency
identity, and branches that carry the all-zero identifier, and raises, naming the count and the
first offending row, if there is any. It refuses rather than repairs, as `V13` does: which side of a
disagreement is wrong, and what the correcting reversal should say, is an accounting decision. It
re-asserts the finished shape afterwards. A migration of this kind against a table that is large
and live would need a different plan (add the column nullable, backfill in batches, `NOT VALID`
then `VALIDATE`), and this record does not pretend `V40` is that.

### What the database does not enforce after `V40`

The list below is the honest boundary. Each row says what is **not** refused by PostgreSQL, whether
anything *detects* it, and who owns closing it. The attack scenarios of
`JournalIntegrityAttackTests` assert both halves of every row: what the database accepts, and what
the proof reports.

| Property | After `V40` | Detected by | Closed by |
| --- | --- | --- | --- |
| Debits equal credits over a journal's lines, and the lines sum to the header's totals (`INV-4`) | **Refused at commit since `V46`** for every new journal (`trg_journal_entry_balanced`, `23514`). Not re-checked when lines are added to a journal committed earlier, and not binding on the owner, who can disable the trigger or write under `session_replication_role = replica` | The header-versus-lines proof, run nightly by `accounting-proof-sweep` over `window-days` (#361), and a period close (`PERIOD_TRIAL_BALANCE_UNBALANCED`) | `V46` (#361, ADR 0047); the owner's credentials are operational |
| A journal holds exactly `line_count` lines | Over-count refused by `V50`'s line-count key (`V13`'s trigger until then). Under-count, a header with no lines included, **refused at commit since `V46`**. A journal the owner planted under-counted can still be completed by a later transaction, because `V46` fires on a new header, not on a line | The header-versus-lines proof (nightly, see above), until the journal is completed | `V50` and `V46` |
| Posted rows are never updated or deleted | **Enforced for the application role** by `V42` (`42501`); the owner, which only Flyway uses, can still rewrite, move or delete them | Both proofs | `V42` (#359, #54); the owner's credentials are operational |
| Gapless entry numbering | Unique and positive only; any positive number is accepted and a number can be rewritten | The numbering proofs | Nothing prevents it; the proofs detect it |
| `posting_date` lies inside the period's dates, and the period was open | **Not enforced.** A journal can be bound to a locked period, or to one that excludes its date | Nothing | An engine rule (`PostingPeriodResolver`); not planned as a constraint |
| A posting's date lies inside the window of the rule version it cites, and that version is approved | Not enforced (a window is closed by an `UPDATE` of the version, not of the posting). `PostingRuleService` refuses the approvals that would break it (#365) | The posting-rule window proof | The approval guards (a successor strictly after the business date); nothing at the database level |
| A journal agrees with its `posting_request` (status, dates, functional currency) | Not enforced; a journal can sit on a request that is still `PENDING` | Nothing | An engine rule |
| The account is `ACTIVE`, `POSTABLE` and not a control account | Not enforced (status is a property of the account *at posting time*) | Nothing | `GlAccountPostingPolicy` |
| A line in another currency converts at `amount × rate` | Not enforced; `V40`'s check covers only lines in the functional currency. Closed by the engine (#122, ADR 0050 decision 4): a caller's declaration is recomputed, rounded `HALF_EVEN` at the functional minor unit, and a rule's allocation converts each share and gives the residual leg the remainder | Nothing in the database | The posting engine (#122); a rate table and a tolerance are deferred |
| A line's transaction currency is its header's | **No longer a rule since `V48`**, deliberately: one journal may hold several currencies (#122). A line is held to its account's currency instead (`fk_journal_line_account_currency`). The header's `currency_code` is the currency every line shares, or the functional currency when they are mixed (ADR 0050 decision 7) | The engine's verification read and the header-versus-lines proof: under a header in a foreign currency, a line in any other currency is reported (`divergent_lines`); a functional-currency header admits any mix | The posting engine (#122) |
| Amounts are at the currency's minor unit | Not enforced; `NUMERIC(23, 6)` accepts `0.004` KES | Nothing | `MoneyPolicy` |

### Journal integrity proofs

Four read-only queries under [`docs/operations/sql/`](../operations/sql/), documented for operators
in [the journal integrity proofs runbook](../operations/journal-integrity-proofs.md). Each returns
**zero rows for a sound ledger** and one row per violation, so an empty answer is the goal and a row
is a finding to investigate. They are the detectors for the rows above that the database does not
refuse; none of them writes. A fifth file there, `projection-freshness.sql` (#451), names the
tenants whose daily-balance projection is behind; it is an operations aid, not a ledger proof, and
is in the sweep runbook rather than this table.

| File | Parameters | Reports |
| --- | --- | --- |
| `journal-header-vs-lines.sql` | `organisation_id`, `from_date`, `to_date` (posting date) | A journal whose lines do not sum to its totals, whose debit and credit lines do not balance, whose line count differs from `line_count` (a header with no lines included), or one of whose lines disagrees with its header on a copied column. The last is redundant while `fk_journal_line_entry_agreement` holds, and is kept so a dropped, `NOT VALID` or bypassed key is still caught |
| `journal-numbering-counter.sql` | `organisation_id` | A tenant for which `count(*)`, `max(entry_number)` and `reference_sequence.next_value - 1` for the `JOURNAL` counter are not all equal, or which has no counter |
| `journal-numbering-gaps.sql` | `organisation_id`, `from_entry_number`, `to_entry_number` | Each place where the entry numbers in the window stop being consecutive: the first number after the gap and how many are missing. `row_number() - entry_number` is the offset, and a row is reported where it changes |
| `posting-rule-version-window.sql` | `organisation_id`, `from_date`, `to_date` (posting date) | A posted `posting_request` whose `posting_date` lies outside the effective window of the rule version it cites, or whose version is not approved (#365). Closing a window past a date already posted would produce it, and so would an `UPDATE` bypassing the service |

Two things make these evidence rather than decoration. First, the tests run **the text of the
files**, with the named parameters bound, so what is documented is what is tested. Second, each one
is tested against a tenant with a **deliberately injected violation** — a journal whose lines do not
balance, an under-count and an empty journal, a disagreeing line planted with the key bypassed, a
skipped entry number, a counter that has run ahead of its journals and a tenant with no counter —
and must return exactly that row, after a sound control tenant has returned none. A proof that has
only ever been run against a clean ledger cannot fail, and so is not evidence.

The header-versus-lines proof replaces the query `accounting-foundation.md` quoted and the test
constant that copied it; it adds the debit-versus-credit comparison per journal and the
disagreeing-line count to what that query compared.

### What `V40` proves before it merges

`JournalIntegrityAttackTests` promotes the review's attack script to a permanent suite. Every
scenario is either **refused**, asserting the named constraint (`fk_journal_line_entry_agreement`,
`chk_journal_line_same_currency_identity`, the two `*_branch_not_nil` checks, and since `V50` the
line-count `CHECK` in the append's place), or
**accepted and reported**, asserting both the acceptance and the proof's row: a line filed against
another period, posting date, currency or functional currency than its header; a `NULL` branch under
a branched header, a branch under a branchless one and a different branch; a same-currency line at
rate 7 or at 777 for 100; two debit lines, lines summing to 5 and credits of 60 under a header of
100; a header with no lines and one with too few; a line appended beyond the declared count, behind
a raised `line_count`, and to complete an under-count journal; an `UPDATE` of the agreement columns
on either side; a rewritten total and entry number; and a line moved to another journal, a flipped
direction and a deleted line, each refused to the application role by privilege (`V42`) and, when
the owner does it, reported by the header-versus-lines proof. The scenarios that record an
**acceptance** were the ones #361 and #359 had to turn into refusals: `V42` (#359) refuses the
rewrites to the application role and `V46` (#361) refuses the unbalanced, empty and under-count
journals at commit, so each of those scenarios now asserts the refusal first and then shows that
what the owner can still plant, with every trigger skipped, is reported.

### Commit-time balance (`V46`)

`V46` adds `fn_journal_entry_balanced` and `trg_journal_entry_balanced`, a
`CONSTRAINT TRIGGER ... AFTER INSERT ON journal_entry DEFERRABLE INITIALLY DEFERRED FOR EACH ROW`.
At commit, for each journal header inserted in the transaction, it counts and sums that journal's
lines (one aggregate over `uq_journal_line_entry_number`) and raises `check_violation` (`23514`),
naming the journal and no amount, unless the lines number `line_count` and their debit and credit
functional totals equal `total_debit_functional` and `total_credit_functional`. The engine's
verification read refuses the same journal earlier and with a better message, so through the posting
path the trigger never fires; it is what holds a write that does not go through the engine.

- **Why deferred.** A journal is whole only at the end of its transaction: the header is inserted
  before its lines (the lines' foreign key needs it), so a statement-level check would refuse every
  journal. [ADR 0047](../adr/0047-commit-time-journal-balance-trigger.md) amends ADR 0024's
  condition four for exactly this case. `SET CONSTRAINTS ... IMMEDIATE` only moves the check to the
  end of the statement, where it refuses sooner; it cannot skip it.
- **Cost.** Measured by the #119 harness and recorded in ADR 0047: below the harness's resolution
  at 2, 10 and 200 legs, and no added serialization conflicts.
- **Limits.** It fires on a new header, never on a line, so a line added to a journal committed
  earlier is `V50`'s key to refuse (over-count, `V13`'s trigger until then) and the proof's to
  report; it binds the application role (`V42` gives it no `TRIGGER` privilege and no ownership),
  not the owner or a superuser; and it judges no row that existed before `V46`, which is why `V46`
  first proves the existing ledger with the same predicate and refuses to install over a journal
  that already breaks it.
- **Tests.** A fixture writes a header and its lines in one transaction
  (`JournalSchemaFixture.inTransaction`, or `insertBalancedJournal`); a deliberately incomplete
  journal is asserted inside a rolled-back transaction (`inRolledBackTransaction`), and a defect the
  proofs must report is committed as the owner with every trigger skipped
  (`JournalSchemaFixture.plantBypassingTriggers`). `JournalBalancedAtCommitIntegrationTests` pins
  the trigger's catalogue shape and the pre-install predicate.

`JournalProofQueriesIntegrationTests` runs the three proofs from their files against a sound tenant
and against injected violations, including a disagreeing line planted under
`session_replication_role = replica`, and checks the date and entry-number windows and the tenant
scope. `JournalSchemaIntegrationTests` asserts from the catalogue what behaviour cannot see: that
`fk_journal_line_entry` is gone and the agreement key is immediate, validated and over exactly the
seven columns, and that `branch_key` is `STORED` on both tables. `PostingEngineIntegrationTests`
proves both lines of defence: the database refuses a disagreeing line first, and the engine's
verification read still refuses one written with the key bypassed.

## Column definitions for the issue #44 tables

Every column, constraint, index and comment the third accounting migration creates. All four tables
carry the identifier pair and the standard mutable audit set; the reasoning for the mutable set on a
"versioned, immutable" table is under the settled questions above.

### `posting_rule`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `rule_code` | `TEXT` | no | Tenant-unique code an accountant recognises, e.g. `SAVINGS-DEPOSIT` |
| `rule_name` | `TEXT` | no | Display name |
| `description` | `TEXT` | yes | Free text |
| `event_code` | `TEXT` | no | The financial event the rule answers, e.g. `SAVINGS_DEPOSIT`; matches `posting_request.event_code` |
| `product_class` | `TEXT` | yes | Optional selector, e.g. `SAVINGS:REGULAR`; `NULL` means every product class |
| `currency_code` | `CHAR(3)` | yes | Optional selector; `NULL` means every currency |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_posting_rule_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_posting_rule_organisation_id` | `UNIQUE (organisation_id, id)` | Composite foreign-key target for versions |
| `uq_posting_rule_organisation_code` | `UNIQUE (organisation_id, rule_code)` | One code per tenant |
| `uq_posting_rule_selector` | `UNIQUE NULLS NOT DISTINCT (organisation_id, event_code, product_class, currency_code)` | One rule per selector combination |
| `chk_posting_rule_code` | `CHECK (rule_code ~ '^[A-Za-z0-9._-]{1,64}$')` | Bounded, typeable |
| `chk_posting_rule_event_code` | `CHECK (event_code ~ '^[A-Z][A-Z0-9_]{0,63}$')` | The same shape `posting_request.event_code` enforces |
| `chk_posting_rule_product_class` | `CHECK (product_class IS NULL OR product_class ~ '^[A-Z][A-Z0-9_:.-]{0,63}$')` | Bounded selector |
| `chk_posting_rule_currency` | `CHECK (currency_code IS NULL OR currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |
| `chk_posting_rule_version` | `CHECK (row_version >= 0)` | Convention |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_posting_rule_event` | `(organisation_id, event_code)` | The resolver's candidate lookup: every rule for this event in this tenant, a handful of rows |

### `posting_rule_version`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `posting_rule_id` | `UUID` | no | Owning rule |
| `version_number` | `INTEGER` | no | Ordinal within the rule, `1`-based |
| `status` | `TEXT` | no | `DRAFT`, `PENDING_APPROVAL`, `ACTIVE`, `SUPERSEDED`, `RETIRED` or `CANCELLED` (`V17`) |
| `status_reason` | `TEXT` | yes | Why the version is in its current state, including a rejection reason |
| `effective_from` | `DATE` | no | First posting date the version governs, inclusive |
| `effective_to` | `DATE` | yes | Last posting date, inclusive; `NULL` while open-ended |
| `description` | `TEXT` | yes | What changed in this version |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_posting_rule_version_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_posting_rule_version_organisation_id` | `UNIQUE (organisation_id, id)` | Composite foreign-key target for legs, the transition log and `posting_request` |
| `uq_posting_rule_version_number` | `UNIQUE (organisation_id, posting_rule_id, version_number)` | Version numbers do not repeat within a rule |
| `fk_posting_rule_version_rule` | `FOREIGN KEY (organisation_id, posting_rule_id)` | A version cannot belong to another tenant's rule |
| `chk_posting_rule_version_number` | `CHECK (version_number > 0)` | Ordinals are 1-based |
| `chk_posting_rule_version_status` | `CHECK (status IN (…))` | The six adopted states; `V17` widened it for `CANCELLED` |
| `chk_posting_rule_version_effective` | `CHECK (effective_to IS NULL OR effective_to >= effective_from)` | A window cannot end before it starts |
| `chk_posting_rule_version_closed_when_ended` | `CHECK (status NOT IN ('SUPERSEDED', 'RETIRED') OR effective_to IS NOT NULL)` | A closed version has a closing date |
| `chk_posting_rule_version_version` | `CHECK (row_version >= 0)` | Convention |
| `ex_posting_rule_version_no_overlap` | `EXCLUDE USING gist (…) WHERE (status IN ('ACTIVE', 'SUPERSEDED', 'RETIRED'))` | Approved versions of one rule never govern the same date |

The exclusion constraint reuses the `btree_gist` mechanism `V6` installed and is scoped to the
**rule**, not the tenant: two different rules may of course be in force on the same day. Drafts and
proposals are outside the constraint, so an administrator can prepare a successor while the current
version still runs.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_posting_rule_version_rule_status` | `(organisation_id, posting_rule_id, status)` | The rule foreign key, the resolver's *"approved versions of this rule"* read, and the lifecycle's *"is there a pending version"* check |

### `posting_rule_leg`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `posting_rule_version_id` | `UUID` | no | Owning version |
| `leg_number` | `INTEGER` | no | Stable ordinal within the version, `1`-based; becomes the journal line order |
| `direction` | `TEXT` | yes | `DEBIT` or `CREDIT`; null exactly on a rounding leg (`V55`) |
| `account_resolution` | `TEXT` | no | `FIXED_ACCOUNT` or `ROLE` (`V69`, ADR 0061 D2) |
| `gl_account_id` | `UUID` | yes | The account the leg lands in; `ACTIVE` and `POSTABLE` at activation and at posting, enforced by the application. Null on a `ROLE` leg (`V69`) |
| `account_role` | `TEXT` | yes | `V69`, ADR 0061 D2: the role a `ROLE` leg names; the approved mapping set of the posting resolves it. Null on a `FIXED_ACCOUNT` leg |
| `amount_source` | `TEXT` | yes | The `FinancialFact` code the leg takes its amount from; null exactly on a rounding leg (`V55`) |
| `amount_percentage` | `NUMERIC(9, 6)` | no | Share of the fact, `(0, 100]`; defaults to `100` |
| `is_residual` | `BOOLEAN` | no | Receives the fact total minus the other legs of the fact (`INV-2`) |
| `is_rounding` | `BOOLEAN` | no | `V55`, ADR 0057: the one leg the engine derives, the functional difference between the two sides after every other leg converted, on the side that restores balance and omitted when zero; names the tenant's `FX_ROUNDING` account (checked at submission and approval) and is held to ADR 0050's FX-rounding bound at every posting |
| `narrative` | `TEXT` | yes | Line description, at most 200 characters |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_posting_rule_leg_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_posting_rule_leg_number` | `UNIQUE (organisation_id, posting_rule_version_id, leg_number)` | Deterministic leg order, and the version foreign key's index |
| `fk_posting_rule_leg_version` | `FOREIGN KEY (organisation_id, posting_rule_version_id)` | A leg cannot belong to another tenant's version |
| `fk_posting_rule_leg_account` | `FOREIGN KEY (organisation_id, gl_account_id)` | A leg cannot target another tenant's account |
| `chk_posting_rule_leg_number` | `CHECK (leg_number > 0)` | Ordinals are 1-based |
| `chk_posting_rule_leg_direction` | `CHECK (direction IN ('DEBIT', 'CREDIT'))` | Direction carries the sign |
| `chk_posting_rule_leg_resolution` | `CHECK` (`V69`): a `FIXED_ACCOUNT` leg names an account and no role; a `ROLE` leg names a role and no account and is not rounding | The two admitted strategies |
| `chk_posting_rule_leg_role` | `CHECK (account_role IS NULL OR account_role ~ '^[A-Z][A-Z0-9_]{1,63}$')` | `V69`: the role pattern |
| `chk_posting_rule_leg_amount_source` | `CHECK (amount_source ~ '^[A-Z][A-Z0-9_]{0,63}$')` | A fact code |
| `chk_posting_rule_leg_percentage` | `CHECK (amount_percentage > 0 AND amount_percentage <= 100)` | A share, never zero, never more than the whole |
| `chk_posting_rule_leg_narrative` | `CHECK (narrative IS NULL OR char_length(narrative) <= 200)` | Bounded free text |
| `chk_posting_rule_leg_version` | `CHECK (row_version >= 0)` | Convention |
| `chk_posting_rule_leg_rounding_shape` | `CHECK ((NOT is_rounding AND amount_source IS NOT NULL AND direction IS NOT NULL) OR (is_rounding AND amount_source IS NULL AND direction IS NULL AND NOT is_residual AND amount_percentage = 100))` | A rounding leg has no fact and no side; every other leg is what it always was (`V55`) |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_posting_rule_leg_residual` | `UNIQUE (organisation_id, posting_rule_version_id, amount_source, direction) WHERE is_residual` | At most one residual leg per fact **per side**: each side of a split absorbs its own rounding remainder |
| `uq_posting_rule_leg_rounding` | `UNIQUE (organisation_id, posting_rule_version_id) WHERE is_rounding` | At most one rounding leg per version (`V55`) |
| `idx_posting_rule_leg_account` | `(organisation_id, gl_account_id)` | The account foreign key, and *"which rules target this account"* — the question deactivation asks |

Nothing at the database level requires the legs of a version to balance, because a rule's balance
depends on the facts it is applied to: two legs taking `100%` of `PRINCIPAL` on opposite sides
balance for every input, but a rule that debits `PRINCIPAL` and credits `FEE` balances only when the
two amounts are equal, and only the product module knows that. Balance is proved per posting by the
engine (`INV-4`). What is knowable from the rule alone is refused before a version can be approved:
no debit leg, or no credit leg, and - since #365 - legs that can balance for **no** input at all,
below.

### What submission and approval prove about a version's legs (#365)

`PostingRulePolicy.requireWellFormed` runs at submission, at approval and in `previewVersion`.

- **A version that can never balance is refused**
  (`accounting.posting_rule_legs_never_balance`, RUL-13). For each fact the policy takes the share
  its debit legs take less the share its credit legs take, a side with a residual leg counting as
  the whole fact. When every fact nets the same way, debits exceed credits (or the reverse) for
  every positive amount: a single `PRINCIPAL` debited at 100% and credited at 60%, or `PRINCIPAL`
  evenly on both sides plus a credit of `FEE`. Facts that net in both directions balance for some
  inputs and are admitted, because those inputs are the product module's to supply. The residual
  rule of the previous paragraph is unchanged.
- **The legs of one fact share an account currency** (`accounting.posting_rule_fact_currency_conflict`,
  422, ADR 0057 decision 2), checked at submission and again at approval against the accounts' own
  currencies (`ExchangeRulePolicy.requireExchangeShape`): a leg is in its account's
  currency, so a fact feeding a USD account and a KES account could never post. Facts in different
  currencies, each on accounts of its own, are an exchange and pass.
- **A rounding leg names the `FX_ROUNDING` account** (`accounting.posting_rule_legs_invalid`), also
  at submission and approval. `requireWellFormed` ignores it when counting sides, shares and
  residuals.
- **A preview is part of submission** (RUL-13). `submit` takes the sample facts a maker would post
  and runs the legs through the same allocation and the same `PostingLegsPolicy` pass a posting
  runs, throwing what the posting would throw; a submission with no sample facts is refused
  (`accounting.posting_rule_preview_required`). The service runs the preview itself, in the
  submitting transaction, so it cannot be skipped and cannot be asserted: nothing about it is
  stored, and amending or rejecting a version returns it to a state that must be previewed again.
  `previewVersion` remains the checker's read-only view of the same question.
- **Amounts too small to split are not handled, only reported.** Each non-residual share is rounded
  `HALF_EVEN` at the currency's minor unit and the residual takes the remainder, so a fact of 0.01
  KES split 50/50 allocates a 0.00 leg, and three 33.33% shares of 0.02 leave a zero residual;
  `MoneyPolicy` refuses a zero leg, so the posting fails with its own code. It is not a defect of
  the rule and cannot be refused for every amount, so the sample a maker previews should include the
  smallest amount the product will ever post.
- **A control account's line must carry a sub-ledger reference**
  (`accounting.control_account_reference_required`, RUL-14, `INV-14`). The reference travels on the
  fact the leg draws its amount from, and a fact's reference is optional, so a rule cannot promise
  it and approval cannot see it. The check therefore lives where the reference becomes known:
  `PostingLegsPolicy`, the one validator the engine, `dryRun` and the preview share. A posting
  that moves a control account without one is refused, a sample at submission that omits it is
  refused, and the drill-down index can no longer miss a control-account line. A reversal is
  exempt: it takes back the lines the original wrote.

### `posting_rule_version_transition_log`

Copies `gl_account_transition_log` exactly, with the composite foreign key
`(organisation_id, entity_id) → posting_rule_version` and the index
`(organisation_id, entity_id, created_at DESC)`. `created_by` is what makes *"the approver is not
the most recent submitter"* answerable from data, as it is for GL accounts.

### The `posting_request` foreign key

`V7` created `posting_request.posting_rule_version_id` without its foreign key, because the table it
references did not exist. `V8` adds `fk_posting_request_rule_version` over
`(organisation_id, posting_rule_version_id)` and the partial index
`idx_posting_request_rule_version` that serves it and *"which postings used this version"*.

### What `V8` proves before it merges

`PostingRuleSchemaIntegrationTests` exercises every constraint above against PostgreSQL by name:
the selector uniqueness with nulls treated as values; a second approved version overlapping the
first, including an open-ended one; a draft overlapping an approved version being accepted; a
closed version with no closing date; a leg targeting another tenant's account or version; a zero
or over-100 percentage; a second residual leg for one fact; an unknown resolution strategy; and a
`posting_request` naming a version from another tenant.

## Column definitions for the issue #46 tables

### `gl_account` additions

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `is_control_account` | `BOOLEAN` | no | Whether the account represents the aggregate position of one subsidiary-ledger class; defaults false |
| `control_subledger_kind` | `TEXT` | yes | The class it controls; set exactly when `is_control_account` |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `chk_gl_account_control_kind_present` | `CHECK (is_control_account = (control_subledger_kind IS NOT NULL))` | The flag and the kind travel together |
| `chk_gl_account_control_kind` | `CHECK (control_subledger_kind IS NULL OR control_subledger_kind IN (…))` | `SAVINGS_DEPOSITS`, `MEMBER_DEPOSITS` (`V126`), `SHARE_CAPITAL`, `LOAN_PRINCIPAL`, `ACCRUED_INTEREST_RECEIVABLE`, `ACCRUED_INTEREST_PAYABLE`, `TELLER_CASH`, `SUSPENSE`, `LOAN_LOSS_PROVISION` and `INTEREST_IN_SUSPENSE` (`V149`) — the classes `ControlSubledgerKind` declares |
| `chk_gl_account_control_postable` | `CHECK (NOT is_control_account OR account_usage = 'POSTABLE')` | A header cannot hold a position |
| `chk_gl_account_control_no_manual_posting` | `CHECK (NOT is_control_account OR NOT manual_posting_allowed)` | A hand-written entry would break the reconciliation by definition |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_gl_account_control_kind` | `UNIQUE (organisation_id, control_subledger_kind, currency_code) WHERE is_control_account` (`V52`, #446; `V11` keyed it on the class alone) | *"The control account of this tenant for this class in this currency"* — what a period-close orchestration iterates, and what makes `SubledgerProofQuery` answerable |

`V11` made that index unique and dropped the non-unique `idx_gl_account_control` `V9` created.
`SubledgerProofQuery` names a tenant, a branch, a class, a date and a currency — never an account —
so a provider asked about `SAVINGS_DEPOSITS` answers for the whole class. With two control accounts
of one class in a tenant, the same whole-class total would be compared against each of them and at
least one verdict would be silently wrong. One control account per class per tenant is what makes
the aggregate the question has an answer to. Widening the port with an account or partition key is
the alternative, and is deliberately deferred until a product module needs it: a port is easier to
widen later than to narrow.

The index is partial on `is_control_account` and carries **no status predicate**. A deactivated
control account still holds its class, because a proof of a date on which it was live is legitimate
and would otherwise be compared against whichever account replaced it.

That permanence needs an escape hatch, or it is a trap: an approved account otherwise accepts only a
name or description change, and a withdrawn one accepted none, so a tenant that classified the wrong
account could never configure a replacement for the class. `ChartOfAccountsService.requireAmendable`
therefore admits exactly one amendment to an `INACTIVE` account — releasing its control
classification, with nothing else changed, and **only while no journal line has ever posted to the
account**. The replacement path is deactivate, release, then create and approve the new account.

Both restrictions are load-bearing. Deactivation is a maker-checker transition with its own `HIGH`
audit event, so a live control account cannot be quietly de-classified out from under the proofs
that depend on it. And the class is released only from an account that never carried anything,
because `INV-14` compares the whole sub-ledger aggregate against *the* control account of the class:
releasing a posted-to account would leave its balance outside the class while the positions behind
it stayed inside the aggregate, so every later proof would report a `BREAK` of exactly that balance,
permanently, against a replacement that was never out. A classification that has carried postings
needs the positions moved and the balance transferred — a migration, not an amendment — and
`CONTROL_ACCOUNT_HAS_HISTORY` refuses it here rather than letting it be attempted as one.

### `control_account_reconciliation_run`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `gl_account_id` | `UUID` | no | The control account proved |
| `branch_id` | `UUID` | yes | Scope; null for the whole tenant |
| `control_subledger_kind` | `TEXT` | no | The class, copied from the account at run time |
| `as_of_date` | `DATE` | no | The business date the two sides were taken as of |
| `currency_code` | `CHAR(3)` | no | The functional currency both sides are in |
| `gl_balance` | `NUMERIC(23, 6)` | no | `SUM(signed_functional_amount)` over the account's lines with `posting_date <= as_of_date`, within the scope |
| `subledger_balance` | `NUMERIC(23, 6)` | no | The provider's aggregate, same sign convention |
| `difference` | `NUMERIC(23, 6)` | no | **Generated**: `gl_balance - subledger_balance` |
| `tolerance` | `NUMERIC(23, 6)` | no | The bound the verdict was judged against: the deployment's configured tolerance, `0` by default. Never supplied by a caller (#362) |
| `status` | `TEXT` | no | `MATCHED`, `BREAK` or `RESOLVED` |
| `provider` | `TEXT` | no | The `SubledgerProofProvider.providerName` that answered |
| `subledger_detail_jsonb` | `JSONB` | no | Drill-down references the provider supplied; descriptive only. **References, counts, flags and dates, never personal data or free text**: validated before it is stored (see below) |
| `resolution_reason` | `TEXT` | yes | Why a break was signed off |
| `resolved_by` | `UUID` | yes | The checker; never the runner |
| `resolved_at` | `TIMESTAMPTZ` | yes | When |

Plus the mutable audit set — a run is created once and moved to `RESOLVED` at most once.

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_control_account_reconciliation_run_guid` | `UNIQUE (guid)` | Alternate key |
| `fk_control_account_reconciliation_run_account` | `FOREIGN KEY (organisation_id, gl_account_id)` | A run cannot prove another tenant's account |
| `fk_control_account_reconciliation_run_branch` | `FOREIGN KEY (organisation_id, branch_id)` | A run cannot scope to another tenant's branch |
| `chk_control_account_reconciliation_run_status` | `CHECK (status IN (…))` | The three adopted states |
| `chk_control_account_reconciliation_run_matched` | `CHECK (status <> 'MATCHED' OR abs(gl_balance - subledger_balance) <= tolerance)` | A match is within its tolerance |
| `chk_control_account_reconciliation_run_break` | `CHECK (status = 'MATCHED' OR abs(gl_balance - subledger_balance) > tolerance)` | The converse: a `BREAK`, or the `RESOLVED` break it becomes, is outside its tolerance. The verdict and the numbers must agree in both directions, or the table would accept evidence whose status contradicts the balances it stores |
| `chk_control_account_reconciliation_run_resolved` | `CHECK (…)` | `RESOLVED` carries who, when and why, and nothing else does |
| `chk_control_account_reconciliation_run_tolerance` | `CHECK (tolerance >= 0)` | A bound is non-negative |
| `chk_control_account_reconciliation_run_currency` | `CHECK (currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |
| `chk_control_account_reconciliation_run_provider` | `CHECK (provider ~ '^[A-Za-z0-9._-]{1,128}$')` | A module name |
| `chk_control_account_reconciliation_run_version` | `CHECK (row_version >= 0)` | Convention |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_control_account_reconciliation_run_account` | `(organisation_id, gl_account_id, id DESC)` | The run listing, whose keyset is `id` alone: with `as_of_date` between the equality prefix and `id`, the index below would force a sort of every matching run before the page limit applied |
| `idx_control_account_reconciliation_run_account_date` | `(organisation_id, gl_account_id, as_of_date DESC, id DESC)` | The account foreign key, and *"the runs of this control account around this date, newest first"* |

### `subledger_detail_jsonb`: what a provider may put in it (#366)

`SubledgerAggregate.detail` is stored as the provider supplied it and returned to every
`reconciliation.view` holder, and no product module exists yet to say what it will want to put
there. The contract is therefore stated now, and `SubledgerDetailPolicy` enforces it before a run is
written, so a provider that breaks it is refused instead of its text being kept in evidence rows
nobody can edit:

- **Drill-down references only: identifiers, counts, flags and dates.** Never a name, an address, a
  document text or any other personal data. `V9` is frozen, so the column comment keeps saying
  "references" and this section carries the rule.
- **At most 16 entries**, each key an identifier (`[A-Za-z][A-Za-z0-9_]{0,63}`). A value is a
  boolean, an integer or decimal number, a UUID, a date, `null`, or a short token of at most 64
  characters from `[A-Za-z0-9_.:/+-]` (so `SAV-000042` and `2026-01-01` pass, a sentence with a
  space does not). Nested objects and lists are refused, and so is a binary floating-point number
  (ADR 0019).
- **Refused, not trimmed.** A run whose provider breaks the contract fails with
  `accounting.subledger_detail_invalid` and writes no row, the way an over-precise balance is
  refused rather than rounded: a provider learns its contract is wrong instead of having its answer
  quietly changed. The refusal never echoes the offending key or value, which is the very text the
  rule keeps out.
- Accounting's own keys are written after the provider's entries and win a key collision; a
  provider's entry under any of them is dropped, so a provider cannot forge the evidence's
  provenance. They are `positionCount`, `snapshotId`, and, since #362, `toleranceSource` (`EXACT`
  or `CONFIGURED`), `glCheckpointDate` (the date the daily-balance projection's closing balances
  were taken at; the ledger side is those plus the journal lines after it) and
  `glProjectionWatermark` (the latest business date the projection had settled when it was read,
  absent when nothing was projected and the whole balance came from the journal), so a reader can
  tell a balance built on a derived structure from one summed from the journal, and which day of it
  (RUL-11). Up to five such keys follow the provider's sixteen.

This is a shape-and-size check, not a personal-data detector: a provider that puts a member's
account number in a token field passes it. The guarantee is the contract plus the bound, and the
provider's own review.

### `idx_journal_line_subledger`

Deferred from #40 to here, where its query first exists:
`(organisation_id, source_module, subledger_reference, posting_date, id) WHERE subledger_reference
IS NOT NULL` — Q6, the GL lines that moved one subsidiary position, for reconciliation drill-down.
Partial, because lines with no position never need it.

### What `V9` proves before it merges

`ControlAccountSchemaIntegrationTests` exercises every constraint above against PostgreSQL by name;
`ControlAccountReconciliationIntegrationTests` proves the service through a test
`SubledgerProofProvider` — a matching proof, a break, repeatability, a recorded tolerance, as-of and
branch scoping, and that no run ever touches a journal — and
`ControlAccountReconciliationResolutionIntegrationTests` resolution by a different actor with a
reason and an audit event.

## Column definitions for the issue #48 tables

### `manual_journal`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `branch_id` | `UUID` | yes | The branch the adjustment is booked to |
| `title` | `TEXT` | no | Short description, 1-200 characters |
| `external_reference` | `TEXT` | yes | The document this adjustment answers to outside the ledger — a memo number, a bank advice, an auditor's schedule reference. 1-100 characters, non-blank when present |
| `narrative` | `TEXT` | no | The reason for the adjustment, 1-500 characters; carried onto the posted journal |
| `status` | `TEXT` | no | `DRAFT`, `PENDING_APPROVAL`, `POSTED` or `CANCELLED` |
| `status_reason` | `TEXT` | yes | Why the draft is in its current state, including a rejection reason |
| `transaction_date` | `DATE` | yes | Defaults to the business date at approval |
| `value_date` | `DATE` | yes | Defaults to the business date at approval |
| `posting_date` | `DATE` | yes | Defaults to the business date at approval; earlier is a backdated posting |
| `journal_entry_id` | `UUID` | yes | The immutable journal approval produced; set exactly when `POSTED` |

Plus the mutable audit set.

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_manual_journal_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_manual_journal_organisation_id` | `UNIQUE (organisation_id, id)` | Composite foreign-key target for lines and the transition log |
| `uq_manual_journal_entry` | `UNIQUE (organisation_id, journal_entry_id)` | One draft posts at most once |
| `fk_manual_journal_branch` | `FOREIGN KEY (organisation_id, branch_id)` | Tenant-safe branch |
| `fk_manual_journal_entry` | `FOREIGN KEY (organisation_id, journal_entry_id)` | Tenant-safe link to the posted journal |
| `chk_manual_journal_status` | `CHECK (status IN (…))` | The four adopted states |
| `chk_manual_journal_posted_has_entry` | `CHECK ((status = 'POSTED') = (journal_entry_id IS NOT NULL))` | Posted means posted |
| `chk_manual_journal_title` | `CHECK (char_length(title) BETWEEN 1 AND 200)` | Bounded |
| `chk_manual_journal_external_reference` | `CHECK (external_reference IS NULL OR (char_length(external_reference) BETWEEN 1 AND 100 AND external_reference ~ '[^[:space:]]'))` | Bounded, and genuinely non-blank: `'   '` passes a length check and is indistinguishable from having supplied nothing, while occupying a column reports are grouped by. A regular expression rather than `btrim(...) <> ''`, because `btrim` strips spaces only — a tab or a newline alone would satisfy that while `ManualJournalPolicy`, which asks `String.isBlank()`, refuses it |
| `chk_manual_journal_narrative` | `CHECK (char_length(narrative) BETWEEN 1 AND 500)` | A reason is mandatory and bounded |
| `chk_manual_journal_version` | `CHECK (row_version >= 0)` | Convention |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_manual_journal_organisation_status` | `(organisation_id, status)` | *"The drafts awaiting my approval"* |
| `idx_manual_journal_organisation_posting_date` | `(organisation_id, posting_date) WHERE posting_date IS NOT NULL` | The manual-journal list's `from`/`to` filter on `posting_date` (#438, `V49`); a draft with no posting date is outside any range. Chosen for a selective range (`AccountingQueryPlanTests`); a wide one is served by the id index |

`external_reference` gets **no index**, deliberately: every index in this document earns its place
by a query, and nothing reads a draft by document number yet. Issue #52's REST adapter is where a
lookup or filter would arrive, and it is the change that should add the index with the query that
justifies it.

A single bounded column rather than a metadata map. A map becomes the place anything goes, and once
it holds five different keys across three tenants nothing can be reported on: a regulator asking
*"which adjustments cite bank advice 4471"* needs a column, not a JSON path that may or may not have
been populated the same way twice. When a second structured field is genuinely needed it is a second
column and a second decision, made in this document first.

The reference is **not** copied onto `journal_entry`. That table carries no such column and `V7` is
frozen, and inventing one would put the same fact in two places with no rule about which wins. The
posted journal already names the draft it came from through `posting_request`'s source triple, so
the reference stays answerable by a join. The audit events do **not** copy it (#366): `audit_event`
is append-only, kept for at least seven years and read by every `audit.view` holder, accounting
permission or not, so a `journal.create_manual`, `journal.amend_manual` or `journal.approve` row
carries `externalReferenceLength` and nothing of the reference itself. An investigator starting from
the audit trail reaches it through the row's `entity_id`, the draft, which `journal.view` reads.

### `manual_journal_line`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `manual_journal_id` | `UUID` | no | The draft |
| `line_number` | `INTEGER` | no | Stable ordinal, `1`-based; becomes the journal line order |
| `gl_account_id` | `UUID` | no | The account; must have opted into manual posting and must not be a control account (application-enforced) |
| `direction` | `TEXT` | no | `DEBIT` or `CREDIT` |
| `amount` | `NUMERIC(23, 6)` | no | Positive, in `currency_code` |
| `currency_code` | `CHAR(3)` | no | The line's account's currency (#122: refused by name otherwise); `V48` adds the conversion pair, see "Per-account currency and declared rates" |
| `narrative` | `TEXT` | yes | Line description, at most 500 characters |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_manual_journal_line_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_manual_journal_line_number` | `UNIQUE (organisation_id, manual_journal_id, line_number)` | Deterministic order, and the draft foreign key's index |
| `fk_manual_journal_line_journal` | `FOREIGN KEY (organisation_id, manual_journal_id)` | Tenant-safe draft |
| `fk_manual_journal_line_account` | `FOREIGN KEY (organisation_id, gl_account_id)` | Tenant-safe account |
| `chk_manual_journal_line_number` | `CHECK (line_number > 0)` | Ordinals are 1-based |
| `chk_manual_journal_line_direction` | `CHECK (direction IN ('DEBIT', 'CREDIT'))` | Direction carries the sign |
| `chk_manual_journal_line_amount` | `CHECK (amount > 0)` | No zero or negative line |
| `chk_manual_journal_line_currency` | `CHECK (currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |
| `chk_manual_journal_line_narrative` | `CHECK (narrative IS NULL OR char_length(narrative) <= 500)` | Bounded |
| `chk_manual_journal_line_version` | `CHECK (row_version >= 0)` | Convention |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_manual_journal_line_account` | `(organisation_id, gl_account_id)` | The account foreign key, and *"which drafts touch this account"* before deactivation |

### `manual_journal_transition_log`

Copies `gl_account_transition_log` exactly, with the composite foreign key
`(organisation_id, entity_id) → manual_journal` and the index
`(organisation_id, entity_id, created_at DESC)`. `created_by` is what makes *"the approver is not
the submitter"* answerable from data.

### What `V10` proves before it merges

`ManualJournalSchemaIntegrationTests` exercises every constraint above by name.
`ManualJournalIntegrationTests` proves the lifecycle through the service: a draft is created and
amended without touching the journal tables; self-approval is refused; an unbalanced draft, an
account without manual posting, a control account and a closed period cannot post; approval posts
through the engine and produces ordinary immutable `MANUAL` journal rows with the draft's id as
lineage; rejection returns to `DRAFT` with a reason; and every creation and approval is audited.

## Column definitions for the issue #47 table

Every column, constraint, index and comment the projection migration creates. The identifier pair
(`id`, `guid`) follows the conventions above; the audit columns do **not**, and the exception is
explained below rather than left to be noticed.

### Why this table exists at all, in two numbers

[The accounting foundation](../architecture/accounting-foundation.md) approves exactly one
projection, and the justification is arithmetic rather than taste. A monthly trial balance scans
roughly 16 million journal lines, which is survivable for a report. An as-of balance computed by
summing an account's lines from inception scans a table heading for 1.4 billion rows, which is not
survivable at any latency a user will wait for. `gl_account_daily_balance` closes that second gap
and only that one: it answers *"what was this account worth at the close of day D"* from **one row
read per key** — one descent of `uq_gl_account_daily_balance_key` plus one heap fetch for
`closing_signed_functional`, which that index does not carry. Constant in the tenant's history
rather than growing with it, which is the property the design needs; it is not an index-only scan,
and an earlier revision of this section wrongly claimed it was.

Nothing else is approved. A second projection needs its own arithmetic showing the query it serves
is infeasible without it — not that it would be faster (`INV-13` and the foundation's
*"Rollups And Projections"*).

### `gl_account_daily_balance`

One row per account, branch, currency and business day **that had movement**. A dense projection
over 40 branches and 2,000 accounts would be 29 million rows a year of mostly zeros; a sparse one
is small enough to stay in cache, and the gaps are exactly what the as-of read walks past.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `gl_account_id` | `UUID` | no | The account the day's lines landed on |
| `branch_id` | `UUID` | yes | The branch, null exactly where `journal_line.branch_id` is null — a head-office or tenant-level posting |
| `currency_code` | `CHAR(3)` | no | The **functional** currency. Every amount here is a functional amount; see below |
| `posting_date` | `DATE` | no | The day whose books these amounts belong to. `INV-9`'s selector, never the business date |
| `opening_signed_functional` | `NUMERIC(23, 6)` | no | This key's closing balance on its previous row, carried forward; `0` when the key has no earlier row |
| `debit_functional` | `NUMERIC(23, 6)` | no | Sum of `functional_amount` over the day's `DEBIT` lines |
| `credit_functional` | `NUMERIC(23, 6)` | no | Sum of `functional_amount` over the day's `CREDIT` lines |
| `movement_signed_functional` | `NUMERIC(23, 6)` | no | **Generated**, `debit_functional - credit_functional` |
| `closing_signed_functional` | `NUMERIC(23, 6)` | no | **Generated**, `opening_signed_functional + debit_functional - credit_functional` |
| `line_count` | `INTEGER` | no | How many `journal_line` rows the row aggregates. Part of the proof, not decoration |
| `built_at` | `TIMESTAMPTZ` | no | When the build last recomputed this row |
| `built_for_business_date` | `DATE` | no | The tenant business date whose build wrote it. What makes a stale row identifiable without a join |

**Implemented by `V51` (#443):** six own-currency columns beside the functional amounts above,
`account_currency_code` and the `_account_currency` mirrors of the opening, debit, credit, movement
and closing columns. See [own-currency balances](#issue-443-own-currency-balances-v51). The
columns above stay functional; `currency_code` is still the functional currency.

**No `created_by`, no `updated_by`, no `row_version`, and the omission is the design.** Every other
table here records *which actor* wrote a row, because every other table is written by an actor. A
projection row is written by a rebuild, from journal lines that already carry their own actor, and
inventing a `created_by` for it would either be null on every row or name a system principal that
does not exist. `built_at` and `built_for_business_date` answer the only questions anyone asks of a
projection row — *when was this computed* and *from which build* — and `row_version` would guard an
optimistic-locking protocol the rebuild does not use, because the rebuild replaces a key's rows
wholesale rather than editing one.

`created_at` is likewise absent: a row that is deleted and reinserted by every rebuild has no
meaningful creation instant distinct from `built_at`.

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_gl_account_daily_balance_guid` | `UNIQUE (guid)` | Alternate key, single-column, as `FoundationSchemaGuidTests` requires of every application table |
| `uq_gl_account_daily_balance_key` | `UNIQUE NULLS NOT DISTINCT (organisation_id, gl_account_id, branch_id, currency_code, posting_date)` | **The grain, and the as-of read path.** `NULLS NOT DISTINCT` because `branch_id` is nullable and two head-office rows for one account on one day must collide rather than coexist — the default `NULLS DISTINCT` would let the projection hold two contradictory balances for the same key and neither would be wrong by the constraint |
| `fk_gl_account_daily_balance_account` | `FOREIGN KEY (organisation_id, gl_account_id)` | The account is in the same tenant (`INV-8`). **Replaced by `V51`** with `fk_gl_account_daily_balance_account_currency`, which also pins the account's currency |
| `fk_gl_account_daily_balance_branch` | `FOREIGN KEY (organisation_id, branch_id)` | The branch is in the same tenant |
| `chk_gl_account_daily_balance_debit` | `CHECK (debit_functional >= 0)` | Direction carries the sign (`INV-3`); a side total is never negative |
| `chk_gl_account_daily_balance_credit` | `CHECK (credit_functional >= 0)` | As above |
| `chk_gl_account_daily_balance_movement` | `CHECK (debit_functional > 0 OR credit_functional > 0)` | **Sparseness, enforced.** A row with no movement is a row the build should not have written, and a zero row breaks the as-of read's "latest row wins" reasoning by answering a day the account did not move |
| `chk_gl_account_daily_balance_line_count` | `CHECK (line_count > 0)` | Same reason, from the other side |
| `chk_gl_account_daily_balance_currency` | `CHECK (currency_code ~ '^[A-Z]{3}$')` | The foundation currency regex |

**There is no foreign key to `accounting_fiscal_period`, and no `fiscal_period_id` column.** The
period is a deterministic function of `posting_date` — periods cannot overlap
(`ex_accounting_fiscal_period_no_overlap`) — so storing it would be a denormalisation with a
maintenance obligation and nothing to buy: a period-scoped read expresses itself as the period's
date range, which is what the unique key is already sorted by.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_gl_account_daily_balance_key` | as above | **Q3 opening balance**: `WHERE organisation_id = ? AND gl_account_id = ? AND branch_id = ? AND currency_code = ? AND posting_date <= ? ORDER BY posting_date DESC LIMIT 1`, with a second `branch_id IS NULL` arm for head office. The key's column order is exactly the predicate's, so each arm is one backward range scan stopping at the first row, then a heap fetch for `closing_signed_functional`. **Two arms rather than one `IS NOT DISTINCT FROM`**: PostgreSQL cannot qualify an index with that operator, so a single parameterised probe would degrade to scanning the account's whole key range — the thing the key exists to avoid |
| `idx_gl_account_daily_balance_watermark` | `(organisation_id, built_for_business_date DESC)` | **The watermark**: `SELECT MAX(built_for_business_date) WHERE organisation_id = ?`, one backward scan stopping at the first row. Read on every as-of balance, because the journals the projection does *not* hold are exactly those recorded after it |

The projection's migration creates **one further index, and it is on `journal_entry`**:

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_journal_entry_business_date` | `(organisation_id, business_date, id) INCLUDE (posting_date)` | The incremental build: *"every journal this tenant recorded on business date B"*, which is the only enumeration that sees a backdated correction. The payload column serves the reader instead: `SELECT MIN(posting_date + 0) WHERE organisation_id = ? AND business_date >= watermark` — index-only, but a range scan over the matching entries rather than a one-row probe, because `posting_date` is a payload and not an ordered key. The `+ 0` is deliberate (#234): a bare `MIN(posting_date)` can be rewritten into an ordered walk of `idx_journal_entry_posting_date` filtered on `business_date`, which reads the tenant's whole posting history when the recent journals sit late in posting order, so the bounded read keeps the aggregate off that rewrite (an unbounded read, with no watermark, keeps the bare form). Its cost grows with the journals recorded since the last build: normally one business day's worth |

It is needed because of which table carries which date. The build has to enumerate the journals
**recorded** on a business date, whatever posting dates they claim, and `business_date` lives on
`journal_entry` only — `journal_line` denormalises `branch_id`, `posting_date`, `fiscal_period_id`
and the currency codes, which are the columns its read-path indexes are keyed on, and not this one.
`V7`'s `idx_journal_entry_posting_date` leads with `posting_date` and cannot answer the question,
so without this index every build would scan the tenant's whole header table once per business day.

**Two indexes, and the second one earns its place.** The unique key doubles as the read path
because the as-of question is always asked about one key; a tenant-wide or branch-wide sweep is
#49's trial balance, which reads this table through a `LATERAL` per account rather than scanning
it, and therefore needs no index of its own. The watermark index is not a speculative read path but
a correctness dependency: without it the as-of read cannot cheaply learn where the projection ends,
and a read that guesses that boundary is wrong in the way described below. An index added here is
paid on every rebuild of every key, so the rule from `V1` still holds: no speculative indexes, and
these two are not speculative.

**The one-row promise holds per key, and a null branch is not a wildcard.** The read above answers
*"this account, in this branch, in this currency"*. `branch_id IS NOT DISTINCT FROM NULL` matches
head-office and tenant-level postings and **nothing else**, which is not what
[`LedgerBalanceQuery`](../architecture/accounting-module-boundary.md) means by a null branch: that
port applies no branch predicate at all when `branchId` is null, so its null is *every* branch. The
two nulls are opposites, and the distinction is load-bearing — a projection-backed implementation
that ignored it would answer a tenant-wide control-account reconciliation with a head-office-only
balance and turn every default run into a `BREAK`.

**And the projection alone cannot answer an as-of balance at all for a date the tenant has not yet
rolled over**, which includes *today* — the date a reconciliation is most often run for. The build
happens when the business date advances, so today has no projected row by construction. A read that
took the latest row and stopped would answer yesterday's balance for today's question, compare it
against a sub-ledger aggregate that is current, and file a `BREAK` that is an artefact of the read
rather than a fact about the ledger. `control_account_reconciliation_run` would then accumulate
evidence rows that are *wrong* rather than absent, and wrong evidence is filed where absent evidence
is noticed.

So an as-of balance is **the latest trusted checkpoint plus a bounded delta**, which is the same
shape #50 fixes for every future sub-ledger statement. Where that checkpoint may be taken is the
subtle part, and the obvious answer is wrong.

**The latest projected posting date is not a safe checkpoint.** The projection holds exactly the
journals recorded on or before its watermark, and a journal recorded after it may be **backdated**
to a posting date earlier than any row the projection offers. Post on business date 18 September
into posting date 16 September and the projection still shows 16 September as it stood before that
line existed. A checkpoint taken there is stale, and a delta bounded by *"posting dates after 16
September"* does not contain the line either — so both halves of the read miss it, the balance
silently omits a line the journal holds, and a control-account reconciliation reports the omission
as a break in the sub-ledger. This is the failure the whole read exists to avoid, arriving through
the other door.

The checkpoint is therefore taken at the latest date **no unprojected line can reach**:

1. `W` — the watermark, `MAX(built_for_business_date)` for the tenant. The projection holds the
   journals recorded on or before it and no others.
2. `P` — `MIN(posting_date)` over the journals recorded on or after the date the build re-scans
   from, `W` less the trailing days (`ProjectionWindow.rescanFrom`, one by default). Every line the
   projection might be missing is dated on or after it. The guard starts where the build's re-scan
   starts so a straggler the build has not yet caught is in the delta rather than omitted (BAL-02);
   `ProjectionCheckpointRule` is the one implementation, used by the per-account reader and by the
   trial balance and financial statements alike (BAL-03).
3. `S = min(as-of, P - 1)`, or the as-of date when nothing has been recorded since `W`. Every line
   dated on or before `S` is projected, by construction rather than by assumption.
4. The closing balance of every series at `S`; one row read each — an index descent and a heap
   fetch — and one in total when the caller named a branch.
5. `SUM(signed_functional_amount)` over `journal_line` in `(S, as-of]`, which contains every line
   the checkpoint does not.

The two sets are disjoint and together they are every line dated on or before the as-of date, so
the answer is **exact** rather than approximately fresh. How far `S` falls behind the as-of date is
bounded by how far back a posting may be dated at all, and that is bounded by the open fiscal
periods: posting into a `CLOSED` period takes break-glass authority, so a backdated correction
reaches days or weeks into the past, never years. It is also a monitoring signal (#53) when the gap
stops being days.

`W` is read tenant-wide rather than per series. A series the build did not touch on a business date
is one that had no journals on it, so the tenant-wide maximum is sound for every series, and one
aggregate is cheaper than one per key — which matters because #49's trial balance asks this
question for the whole chart at once.

With no projected rows at all, `W` is absent, `P` is the tenant's first posting date and step five
degrades to the inception-to-date scan this replaces: correct, and no slower than what it replaces.

### Why the row carries a carried-forward opening and not only the day's movement

A projection of daily *movements* alone would still answer an as-of balance by summing every row up
to date D. At the design envelope that is roughly 250 rows a year per key, so ~1,750 over the
seven-year retention — a thousand times better than 1.4 billion lines, and genuinely tempting,
because a movement-only row is invalidated by nothing that happens after it.

It is rejected because the document this one implements already committed to the stronger promise:
*"`gl_account_daily_balance` answers an as-of balance from **one row read per key**"*
([tables deliberately not created](#tables-deliberately-not-created)), and because #50 builds the
subsidiary-ledger statement contract on *"the closest trusted checkpoint plus bounded deltas"*,
which is a checkpoint carrying a cumulative value or it is nothing.

The cost is stated plainly rather than discovered later: **a carried-forward balance makes every
later row of a key depend on every earlier one**, so a line arriving on an already-built day
invalidates the whole tail. That is the next section, and it is the only genuinely hard part of
this table.

### Late arrivals, and why the build is keyed on the business date rather than the posting date

A backdated posting is not an edge case here. `chk_journal_entry_dates` permits
`posting_date <= business_date`, `journal.post_prior_period` exists precisely to authorise it, and
[accounting dates and periods](../architecture/accounting-dates-and-periods.md) states that a
backdated posting into a still-open prior period is legal **even while close-of-business is
running**, and deliberately takes no lock on `business_date`. So a journal line can land on a day
whose projection row already exists, and the projection has to be right afterwards.

The mechanism is the distinction between the two dates:

- `posting_date` is the day the amounts belong to, and it is the *grain* of this table.
- `journal_entry.business_date` is the day the posting was **recorded**, and it is the *trigger* of
  the build.

A build for business date `B` enumerates the journals with `business_date = B`, whatever their
posting dates, derives the affected keys and the earliest affected `posting_date` per key, and
**recomputes each affected key from that date forward**. A backdated correction recorded on `B`
into `B - 40` is therefore rebuilt along with everything after it, deterministically, by the
ordinary build — not by a repair path that only runs when someone notices.

Three consequences, each of which the implementation must carry:

1. **The build runs when the business date advances, not when close-of-business completes.** Once
   the tenant's business date has moved off `B`, no journal can ever again be recorded with
   `business_date = B`, so the set the build enumerates is closed. A build at `completeCob` would
   run against a set still open to backdated postings, which the date rules explicitly allow while
   the date is `CLOSED`.
2. **The build's window starts at the watermark**, not at a fixed offset from the day it was
   called for. The latest business date the projection has settled is already recorded, so one
   build covers every date from there forward, however many have accumulated. A day whose build
   was never enqueued — a process that died between the advance committing and the callback
   running — is therefore caught up by the next build that runs, rather than stranded the moment
   the watermark moves past it. With no watermark at all the floor is the tenant's earliest
   journal business date, because a cold start over a journal that already holds history has to
   backfill it: the watermark such a build leaves behind claims every journal recorded up to it is
   projected.

   A configurable re-scan *behind* the watermark covers the other race. `advance` takes the
   `business_date` row lock exclusively and a *current-dated* posting holds it shared, so no
   current-dated posting can straddle the advance — but a backdated one takes no lock on that row
   at all, and one that read `business_date = B` before the advance may commit after it. The
   re-scan costs only the keys that actually moved, because the recompute is idempotent by
   construction, and the as-of read's guard starts at the same date as the re-scan
   (`business_date >= W - trailing days`, `ProjectionWindow.rescanFrom`) and keeps such a straggler
   in the delta meanwhile: a business date the next build will re-read is never assumed closed. A
   journal recorded more than the trailing window behind the watermark is invisible to both; that is
   the transaction-duration assumption ADR 0027 states.
3. **The rebuild horizon is bounded by the oldest open fiscal period**, not by a configured number
   of days. A backdated posting requires an open covering period, and a closed period rejects one
   whatever permission the actor holds, so no line can arrive behind a closed period and no
   recompute needs to reach behind one.

The drift proof below is the backstop, not the mechanism. A projection whose correctness depended
on a proof job noticing would be the *"second independent ledger that can diverge silently"* that
issue #47 forbids.

### The rebuild query

`INV-13` requires that the projection ship with the deterministic query that rebuilds it. This is
that query, and it is what both the build and the proof run:

```sql
SELECT jl.organisation_id,
       jl.gl_account_id,
       jl.branch_id,
       jl.posting_date,
       COALESCE(SUM(jl.functional_amount)
                FILTER (WHERE jl.direction = 'DEBIT'), 0)  AS debit_functional,
       COALESCE(SUM(jl.functional_amount)
                FILTER (WHERE jl.direction = 'CREDIT'), 0) AS credit_functional,
       COUNT(*)                                            AS line_count
FROM journal_line jl
WHERE jl.organisation_id = :organisation_id
  AND jl.gl_account_id = :gl_account_id
  AND jl.posting_date >= :from_date
GROUP BY jl.organisation_id,
         jl.gl_account_id,
         jl.branch_id,
         jl.posting_date
ORDER BY jl.branch_id, jl.posting_date;
```

It sums `functional_amount`, never `amount`. `currency_code` on the line is the *transaction*
currency, and summing across transaction currencies would add incompatible units — the whole reason
`functional_amount`, `functional_currency_code` and `signed_functional_amount` exist on the row.

**`functional_currency_code` is deliberately not a grouping key**, and the reason is the index
rather than the semantics. `idx_journal_line_account_date` is
`(organisation_id, gl_account_id, posting_date, id) INCLUDE (direction, functional_amount,
branch_id, journal_entry_id)`: the currency column appears in neither the key nor the `INCLUDE`
list, so grouping by it would force a heap fetch for **every line in the range** and the plan would
be an index scan with full heap access rather than an index-only scan. Over the design envelope
that is the difference between a build that fits the rollover window and one that does not. An
earlier revision of this section grouped by it and claimed the result was index-only, which was
simply false.

The column is populated instead from the tenant's frozen functional currency, read once per
rebuild through `AccountingTenantLookup`. This is exact rather than approximate: the functional
currency is frozen the moment a tenant posts its first journal — `lockFunctionalCurrencyForChange`
serialises any change against that first posting — so every line of that tenant carries the same
`functional_currency_code` by construction. The **drift proof** below does group by it, because a
proof runs per period rather than per rollover and is allowed to be heavier; that is where a future
multi-currency change would surface as a mismatch rather than as a silently wrong sum.

It is bounded by account and by a `from_date` for the same reason the header-versus-lines proof is
bounded by period: it must be runnable on a 1.4-billion-row table without being a full scan. The
`(organisation_id, gl_account_id, posting_date, id)` prefix of `idx_journal_line_account_date`
serves it directly, and `direction`, `functional_amount` and `branch_id` are all in that index's
`INCLUDE` list, so the aggregate is index-only — a claim `AccountingQueryPlanTests` asserts with a
named index and a recorded shared-block budget, not one this paragraph asks to be taken on trust.

The `opening_signed_functional` of the first rebuilt row is read from the key's last row strictly
before `:from_date`, and every later row carries the previous row's closing forward. Reversals need
no special handling anywhere in this: a `REVERSAL` journal writes ordinary lines in the opposite
direction, so the sums net naturally (`INV-6`).

### The projection-versus-journal proof

The second of the three first-class proof contracts in the foundation document. It compares the
stored row against the rebuild above and returns the rows that disagree:

```sql
SELECT b.gl_account_id,
       b.branch_id,
       b.currency_code,
       b.posting_date,
       b.debit_functional,
       b.credit_functional,
       b.line_count,
       agg.debit_total,
       agg.credit_total,
       agg.lines
FROM gl_account_daily_balance b
FULL OUTER JOIN (
    -- the rebuild query above, for the same tenant and date range, plus the same branch key
) AS agg
  ON  agg.branch_key    = COALESCE(b.branch_id, '00000000-0000-0000-0000-000000000000'::uuid)
  AND agg.currency_code = b.currency_code
  AND agg.posting_date  = b.posting_date
WHERE b.id IS NULL
   OR agg.posting_date IS NULL
   OR b.debit_functional  <> agg.debit_total
   OR b.credit_functional <> agg.credit_total
   OR b.line_count        <> agg.lines;
```

**A sound projection returns zero rows.** `FULL OUTER JOIN` rather than an inner one, because the
two failure modes are opposite and both matter: a row the journal has and the projection does not
is a missed build, and a row the projection has and the journal does not is a phantom that would
be added into a balance. An inner join sees neither.

**The join compares a coalesced branch key rather than `IS NOT DISTINCT FROM`, and that is a
PostgreSQL constraint rather than a preference.** `branch_id` is nullable on both sides, so the
obvious way to match head office against head office is `IS NOT DISTINCT FROM` — and PostgreSQL
refuses it here with `FULL JOIN is only supported with merge-joinable or hash-joinable join
conditions`. `IS NOT DISTINCT FROM` is neither, and the restriction applies to **every** condition
of a full join, so one such predicate makes the whole query unexecutable. An earlier revision of
this section specified exactly that query; it was written before anything ran it.

Coalescing the nullable branch to the nil UUID gives a null-free key that hash-joins. The sentinel
cannot collide with a real branch, because every identifier in this schema is a `uuidv7` whose
leading 48 bits are a millisecond timestamp and are therefore never all zero. The tenant and
account predicates move into the two derived tables, where they bound each side before the join
rather than filtering after it.

The opening/closing chain is proven separately and more cheaply, by asserting that each row's
`opening_signed_functional` equals the previous row's `closing_signed_functional` for its key — a
single window function over the key's rows, with no journal access at all. **The earliest row of
each key is asserted to open at zero**, and that clause is load-bearing rather than tidy: a window
function comparing each row against its predecessor has no predecessor for the first, so a constant
offset planted there yields a chain that is consistent at every step. The daily comparison against
the journal would not catch it either — that checks a day's debit, credit and line totals, which
such an offset leaves untouched — so without this anchor both proofs can pass over a projection
whose every balance is wrong by the same amount.

Like every proof contract here it ships twice: as an integration test that fails the build, and as
an operational query that can be run against a live tenant on a named date range. A proof that
exists only in a test suite cannot answer the question an auditor actually asks.

### What the projection migration proves before it merges

`GlAccountDailyBalanceSchemaIntegrationTests` exercises every constraint above by name, including
that a second row for one key with a null `branch_id` is rejected — the case
`NULLS NOT DISTINCT` exists for — and that a zero-movement row is refused.
`DailyBalanceProjectionIntegrationTests` proves the behaviour through the service: a build after an
ordinary posting day writes one row per moved key and none for the unmoved; a backdated posting
recorded on a later business date rebuilds its key from the backdated day forward and leaves every
other key untouched; a reversal nets to zero without special handling; a deliberately corrupted row
is caught by the proof query and repaired by a rebuild; and the rebuild is idempotent, in that
running it twice over the same range yields the same grain keys carrying the same balances. Not
byte-identical rows: the rebuild deletes and reinserts, so `id`, `guid` and `built_at` are fresh by
construction. Identity churns and the derived values do not, and it is the values the assertion is
about.

## Column definitions for the issue #387 tables

Two facts an operator types had nowhere to live once #366 took free text off `audit_event`: why a
daily-balance rebuild was run, and what a manual-journal draft said before an amendment replaced
it. The audit rows keep the length of the one and the row version of the other, which proves that
something was said and not what. Both are free text, so neither may go back to `audit_event`
(append-only, kept at least 2,555 days, read by every `audit.view` holder whatever their
accounting permissions). Each goes to an accounting table of its own instead, read through the
accounting permission that already governs the act, and append-only to the application role
(`V43` grants `SELECT, INSERT` and nothing else).

### `gl_account_daily_balance_rebuild`

One row per accepted `DailyBalanceProjectionService.rebuild`, written in the rebuild's own
transaction after the series are recomputed, so a rebuild that rolls back leaves no evidence and
evidence never describes a rebuild that did not happen. A refused rebuild writes nothing here. A
blank reason's `DENIED` audit row is its record; a reason over 500 characters, an account the
tenant does not have (`accounting.gl_account_not_found`) and a named branch that is not the
tenant's (`accounting.branch_not_in_organisation`) are refused before the tenant's build lock with
no row anywhere, and another tenant's id reads exactly as an unknown one. The two foreign keys
below are therefore the backstop, not the refusal.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `gl_account_id` | `UUID` | no | The account rebuilt |
| `branch_id` | `UUID` | yes | The one branch the rebuild was scoped to; null when it rebuilt every series of the account (the command's meaning, which is not head office) |
| `from_date` | `DATE` | no | The posting date the series were recomputed from |
| `reason` | `TEXT` | no | The operator's reason, 1-500 characters and not blank: the text the audit row carries only the length of |
| `series_rebuilt` | `INTEGER` | no | How many `(branch, currency)` series the rebuild recomputed; `0` when the account had none |
| `built_for_business_date` | `DATE` | no | The `built_for_business_date` the rebuild stamped on the rows it wrote (the preserved watermark) |
| `created_at` | `TIMESTAMPTZ` | no | When the rebuild ran |
| `created_by` | `UUID` | no | The operator who ran it. Not null: a rebuild always has an actor |

Plus `id` and `guid`. **No `updated_at`, `updated_by` or `row_version`**, following `journal_entry`:
nothing updates a row, so the schema carries no column for an update to maintain.

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_gl_account_daily_balance_rebuild_guid` | `UNIQUE (guid)` | Alternate key |
| `fk_gl_account_daily_balance_rebuild_account` | `FOREIGN KEY (organisation_id, gl_account_id)` | Tenant-safe account |
| `fk_gl_account_daily_balance_rebuild_branch` | `FOREIGN KEY (organisation_id, branch_id)` | Tenant-safe branch |
| `chk_gl_account_daily_balance_rebuild_reason` | `CHECK (char_length(reason) BETWEEN 1 AND 500 AND reason ~ '[^[:space:]]')` | Mandatory, bounded and genuinely non-blank, the `manual_journal.external_reference` regular expression. The service refuses a blank reason (`DENIED`, #389) and an over-long one (`accounting.daily_balance_rebuild_reason_too_long`) first, so the check is the backstop |
| `chk_gl_account_daily_balance_rebuild_series` | `CHECK (series_rebuilt >= 0)` | A count |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_gl_account_daily_balance_rebuild_account` | `(organisation_id, gl_account_id, created_at DESC, id DESC)` | *"Why was this account's projection rebuilt"*: `DailyBalanceRebuildHistoryService.list`, one bounded page newest first; also the account foreign key's index |

Read by `DailyBalanceRebuildHistoryService.list` under `reconciliation.view`, the view the
rebuild's own `reconciliation.run` is paired with and the authority `proveAccount` already reads
the projection under. Tenant-wide, as the rebuild is.

### `manual_journal_revision`

One row per accepted `ManualJournalService.amend`, holding the version the amendment **replaced**:
every field an amendment can change, as it stood under the header's row lock. Written in the
amendment's transaction, before the draft and its lines are overwritten, so the two commit or roll
back together. The current version stays on `manual_journal` and `manual_journal_line`; this table
holds only what came before it, so a draft amended twice has two rows.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `manual_journal_id` | `UUID` | no | The draft |
| `revision_number` | `INTEGER` | no | `1` for the version the first amendment replaced, then `2`, ...; taken under the header's row lock as one more than the draft's highest |
| `replaced_row_version` | `BIGINT` | no | The draft's `row_version` when it was replaced: the value the audit row's `amendedFromRowVersion` names, which is how an investigator joins the two |
| `title` | `TEXT` | no | The replaced title, 1-200 characters |
| `external_reference` | `TEXT` | yes | The replaced document reference, as `manual_journal` bounds it |
| `narrative` | `TEXT` | no | The replaced narrative, 1-500 characters |
| `branch_id` | `UUID` | yes | The replaced branch |
| `transaction_date`, `value_date`, `posting_date` | `DATE` | yes | The replaced dates |
| `line_count` | `INTEGER` | no | How many lines the replaced version had |
| `lines_jsonb` | `JSONB` | no | The replaced lines, an array in line order, each `{"lineNumber", "glAccountId", "direction", "amount", "currencyCode", "narrative"}`; `amount` is the `NUMERIC(23, 6)` value as a decimal string, never a JSON number, so no reader parses it into binary floating point |
| `created_at` | `TIMESTAMPTZ` | no | When the amendment replaced it |
| `created_by` | `UUID` | no | Who amended it (the maker: only the author amends a draft) |

Plus `id` and `guid`; no update set, as above.

**The lines are a JSON array, not a child table.** A replaced line set is read only whole, in order,
beside its header, and never queried by account or amount; a child table would add a second
append-only table, a second composite key and a second privilege decision for no query that needs
them. The shape is constrained to an array whose length is `line_count`; what each element holds
is written by one adapter (`JooqManualJournalStore.recordRevision`) from the typed lines, and is
not otherwise constrained, which is the accepted cost.

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_manual_journal_revision_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_manual_journal_revision_number` | `UNIQUE (organisation_id, manual_journal_id, revision_number)` | One row per replaced version, and the listing's index |
| `fk_manual_journal_revision_journal` | `FOREIGN KEY (organisation_id, manual_journal_id)` | Tenant-safe draft |
| `fk_manual_journal_revision_branch` | `FOREIGN KEY (organisation_id, branch_id)` | Tenant-safe branch |
| `chk_manual_journal_revision_number` | `CHECK (revision_number > 0)` | 1-based |
| `chk_manual_journal_revision_replaced_version` | `CHECK (replaced_row_version >= 0)` | A row version |
| `chk_manual_journal_revision_title` | `CHECK (char_length(title) BETWEEN 1 AND 200)` | As `manual_journal` |
| `chk_manual_journal_revision_narrative` | `CHECK (char_length(narrative) BETWEEN 1 AND 500)` | As `manual_journal` |
| `chk_manual_journal_revision_external_reference` | as `chk_manual_journal_external_reference` | As `manual_journal` |
| `chk_manual_journal_revision_lines` | `CHECK (jsonb_typeof(lines_jsonb) = 'array' AND jsonb_array_length(lines_jsonb) = line_count)` | The lines are an array, and the count agrees with it |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_manual_journal_revision_number` | as above | *"What did this draft say before"*: `ManualJournalService.revisions`, one bounded page in revision order; also the draft foreign key's index and the `MAX(revision_number)` the amendment takes |

Read by `ManualJournalService.revisions` under `journal.view`, the permission and scope
`ManualJournalService.get` reads the current version under (tenant-wide; that read is not
target-aware), in the same `REPEATABLE READ` snapshot discipline.

### What `V43` proves before it merges

`OperatorEvidenceSchemaIntegrationTests` exercises every constraint above by name.
`ApplicationRolePrivilegesTests` holds both tables at `SELECT, INSERT`, and `V43` asserts the same
in-file. `DailyBalanceOperatorIntegrationTests` reads a rebuild's reason back under
`reconciliation.view` and scans `audit_event` for it; `ManualJournalRevisionIntegrationTests`
amends a draft twice and reads both earlier versions back. Both prove, with
`FinancialTransactionAtomicityFixture`, that the new row commits and rolls back with its act.

## The period selector

`journal_entry` and `journal_line` both carry `posting_date DATE NOT NULL`. **It is the only column
that selects a fiscal period** (`INV-9`), it is what `journal_line`'s read-path indexes are keyed
on, and it is what `PostingPeriodResolver` passes to `findCovering`.

It is deliberately *not* named `business_date`. The tenant's current business date lives in the
`business_date` table and is a different value: an ordinary posting has
`posting_date = business_date`, but a backdated correction into an earlier open period has
`posting_date < business_date`. An earlier draft of this document used one name for both, which
made backdating inexpressible. The full date model — the classification rules, the permission
gate for a backdated posting and the fiscal-period locking protocol — is settled by issue #35,
which added [ADR 0022](../adr/0022-accounting-date-and-fiscal-period-concurrency.md) and
[accounting dates and periods](../architecture/accounting-dates-and-periods.md). Read them together
with this document: the second holds the *"what issue #36 must not change"* checklist, and the
column definitions below are written to satisfy it.

## Money and currency columns

Every money-bearing row carries five columns, always populated:

| Column | Type | Meaning |
| --- | --- | --- |
| `currency_code` | `CHAR(3)` | The transaction currency |
| `amount` | `NUMERIC(23, 6)` | The amount in the transaction currency, always positive |
| `functional_currency_code` | `CHAR(3)` | The tenant's reporting currency |
| `functional_amount` | `NUMERIC(23, 6)` | The amount in the functional currency, always positive |
| `exchange_rate` | `NUMERIC(20, 10)` | Transaction to functional, `> 0` |

On a line in the functional currency the two currencies are equal, the two amounts are equal and
the rate is `1`; on a line in another currency the rate is functional units per one unit of it, as
its caller declared (#122, ADR 0050). **The double-entry balance invariant is enforced on
`functional_amount` only** — transaction currency amounts never have to balance across currencies.

Direction carries the sign: `direction TEXT NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT'))`
alongside `CHECK (amount > 0)` **and `CHECK (functional_amount > 0)`**. Both are required, and the
second is the one that matters most: the double-entry balance invariant is enforced on
`functional_amount` only, so a conversion defect writing a zero or negative functional amount would
satisfy every other constraint here while silently inverting or cancelling a balance. Binary
floating point is banned in accounting schema and code.

Currency validation stays in `java.util.Currency` where `TenantSettingCatalog` already does it —
there is deliberately **no** `currency` reference table, because a second source of truth for
currency codes is a bug factory. The column check is the same regex the foundation already uses:
`CHECK (currency_code ~ '^[A-Z]{3}$')`.

## Audit columns and immutability

Mutable accounting tables carry the standard foundation set: `created_at`, `created_by`,
`updated_at`, `updated_by`, `row_version BIGINT NOT NULL DEFAULT 0` and
`CONSTRAINT chk_<table>_version CHECK (row_version >= 0)`.

`journal_entry` and `journal_line` deliberately **do not**. They carry `created_at` and `created_by`
only — no `updated_at`, no `updated_by`, no `row_version` — following the `business_date_history`
precedent. The absence is the point: there is no column for an update to maintain, so the schema
itself says the row is append-only.

Application-level no-update and no-delete are backed physically by
`REVOKE UPDATE, DELETE ON journal_entry, journal_line FROM <application role>`, which is
declarative and visible in `\dp`. `V42` (issue #359, delivering #54) creates that least-privilege
role, the application connects as a member of it, and the full privilege set is below under
[Database privileges](#database-privileges).

`REVOKE UPDATE, DELETE` does not close **append**. It constrains what may happen to a row that
exists and says nothing about new rows. A transaction holding only `INSERT` can add a third line
to a journal that committed yesterday declaring two, changing the journal's balance and its line
count without writing a single protected row, and `PostingEngine.verifyHeaderAgainstLines` cannot
see it because that read runs inside the transaction that creates the journal and never runs
again. `V13` closes that case with
[`trg_journal_line_append_guard`](#trg_journal_line_append_guard), specified there with its three
limits and argued in [ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md).

The blanket *"this repository has zero triggers"* rejection an earlier revision of this paragraph
carried is **withdrawn**. It was a count standing in for an argument. The argument it stood in for
— that invisible PL/pgSQL business logic is the opposite of the declarative-`CHECK` culture `V1`
established — is answered by the narrow shape ADR 0024 fixes: a trigger here may only refuse,
never compute or write, and only for a property no `CHECK`, index, `EXCLUDE` or foreign key can
express. A `BEFORE UPDATE OR DELETE` trigger over these tables is still rejected, because `REVOKE`
says the same thing declaratively and reads out of `\dp` without anyone opening a function body.

Neither mechanism makes the ledger physically immutable, and this document does not claim that it
does. A **new** `journal_entry` remains insertable by design — a reversal is exactly that. What is
closed is update, delete and late append to a journal that already exists.

## Database privileges

`V42` (issue #359). Flyway migrates as the schema **owner**; the application's pool connects as a
login member of the NOLOGIN group role named by `spring.flyway.placeholders.app-role` (default
`finaxis_app`). PostgreSQL never applies a `REVOKE` to the owner, so the split is what makes every
row below bind.

| Table | Application role holds | Why |
| --- | --- | --- |
| `journal_entry`, `journal_line` | `SELECT`, `INSERT` | The ledger: written once by the engine, never updated or deleted |
| `posting_request` | `SELECT`, `INSERT`, `UPDATE (status, posted_at, posting_rule_version_id, updated_at, updated_by, row_version)` | `markPosted` writes those six; the identity (`source_reference`, `request_fingerprint`, ...) cannot be rewritten. The column grant also satisfies the idempotency claim's `FOR UPDATE` |
| `control_account_reconciliation_run` | `SELECT`, `INSERT`, `UPDATE (status, resolution_reason, resolved_by, resolved_at, updated_at, updated_by, row_version)` | Resolving a break writes those seven; the evidence (balances, difference, provider detail) cannot change |
| `gl_account_transition_log`, `fiscal_period_transition_log`, `posting_rule_version_transition_log`, `manual_journal_transition_log` | `SELECT`, `INSERT` | Append-only FSM logs |
| `gl_account_daily_balance_rebuild`, `manual_journal_revision` | `SELECT`, `INSERT` | `V43` (#387): operator evidence and replaced draft versions, written once and never changed. Granted explicitly by `V43` rather than left to `V42`'s default privileges, so the grant holds whichever owner role runs it |
| `gl_account` | `SELECT`, `INSERT`, `UPDATE` | No delete path; `UPDATE` stays for the lifecycle and the engine's row locks |
| `audit_event` | `SELECT`, `INSERT`, `DELETE` | No `UPDATE`; `DELETE` is the retention job's (ADR 0042), which runs in the application. Residual: the privilege covers **any** row, not only the `INFO`/`SUCCESS` rows past `max(stored, 2555)` days the job selects; that bound is application code. A separate deletion role is later work |
| `flyway_schema_history` | `SELECT` | Read for the permission cache's namespace; only Flyway writes it |
| every other table in `public` | `SELECT`, `INSERT`, `UPDATE`, `DELETE` | Includes every table the engine row-locks (`fiscal_period`, `organisation`, `business_date`, `reference_sequence`, `branch`, ...) |

No table grants `TRUNCATE`, `REFERENCES` or `TRIGGER`. Two PostgreSQL facts bound the design, and
`LedgerPrivilegeIntegrationTests` re-proves them on each run: a locking read (`FOR UPDATE`,
`FOR NO KEY UPDATE`, `FOR SHARE`, `FOR KEY SHARE`) needs `UPDATE` on at least one column of the
table it locks, so `UPDATE` cannot be revoked from a table the engine row-locks; and a foreign-key
check needs no privilege on the parent.

**Schemas.** The application role holds `USAGE` on `public` and **no `CREATE`** (neither does
`PUBLIC`): anything it could create there would sit on the owner's search path, where a planted
overload such as `public.lower(varchar)` beats `pg_catalog`'s coercible match and runs with the
owner's rights when Flyway calls it, and a table it pre-created under a later migration's
`CREATE TABLE IF NOT EXISTS` would be its own, beyond any `REVOKE`. The starter-managed tables
(JobRunr, the Namastack outbox, Spring Modulith's `event_publication`) live in the owner-owned
schema `platform_runtime` instead, where the application role holds `USAGE, CREATE` and so owns
what its starters create; the pool's search path is `platform_runtime, public`, and no owner
search path names it. `V44` asserts in-file that the migrating role owns `platform_runtime` (#391):
a schema's owner can grant on it and drop what is in it. The hand-written SQL in the GL account
store, the reporting adapters and the daily-balance store qualifies its tables with `public.`, so a
relation planted in `platform_runtime`, which leads the pool's search path, cannot shadow them.
Every function the hand-written SQL of production code calls is schema-qualified, normally with
`pg_catalog.` (#405): `pg_catalog` is searched before the search path, but overload resolution
prefers an exact match wherever it is, so a `platform_runtime.hashtextextended(text, integer)`
would otherwise run in place of the built-in `(text, bigint)` for `hashtextextended(x, 0)`.
`RawSqlSchemaQualificationIntegrationTests` scans for an unqualified call and proves the planted
overload; SQL rendered by jOOQ's DSL is out of its scope.
`DatabaseApplicationRoleCheck` refuses to start a pool connected as a role that can modify the
ledger: the owner of `journal_line`, a member of it, a superuser, or a role holding on any table
above more than this table gives it (`UPDATE`, `DELETE`, `TRUNCATE`, or a column-level `UPDATE`
beyond the two documented column sets; `NarrowedTablePrivileges` is the one list, which
`ApplicationRolePrivilegesTests` reads too); starter tables still in `public` are logged at
`ERROR` and never stop the start (#391).

**A new table** gets full DML by `ALTER DEFAULT PRIVILEGES`, and `ApplicationRolePrivilegesTests`
fails until the migration's author adds it to its expected map, deciding what the application may
do to it. A table that must be narrower revokes in its own migration.

## Indexing

Accounting follows `V1`'s stated rule — index every foreign key, index the tenant-scoped listing
paths, and add **no speculative indexes**. Indexes that serve a query introduced by a later issue
are specified in this document but created by that issue, each with an
`EXPLAIN (ANALYZE, BUFFERS)` plan in its pull request.

The three indexes issue #36 creates, and the one lookup that deliberately gets none, are listed
with their justifying queries under
[the #36 column definitions](#column-definitions-for-the-issue-36-tables); the six issue #40
creates, and the four foreign keys that deliberately get none, under
[the #40 column definitions](#column-definitions-for-the-issue-40-tables). What follows is the
ledger's read path, which issue #40 creates.

The one index that carries the ledger's read load:

```sql
CREATE INDEX idx_journal_line_account_date
    ON journal_line (organisation_id, gl_account_id, posting_date, id)
    INCLUDE (direction, functional_amount, branch_id, journal_entry_id);
```

Deferred from #40, with the issue and migration that created each:

- `idx_journal_line_branch_account_date (organisation_id, branch_id, posting_date, gl_account_id)
  INCLUDE (direction, functional_amount)` — branch trial balance, issue #49, created by `V15`.
- `idx_journal_line_subledger (organisation_id, source_module, subledger_reference, posting_date,
  id) WHERE subledger_reference IS NOT NULL` — control-account reconciliation, created by `V9`.

## Tables deliberately not created

- **`account_mapping`** — Apache Fineract ships both `acc_accounting_rule` and `acc_product_mapping`
  and a reviewer cannot tell which governs a given posting. Finaxis has one resolution path:
  `posting_rule` → effective `posting_rule_version` → `posting_rule_leg` → `gl_account_id`, under
  `account_resolution` `FIXED_ACCOUNT` or `ROLE` (`V69`), the only two strategies the schema
  admits. The deferred
  product-parameter strategy, which would add one indirection at the leg, is recorded in
  [*`account_resolution` admits `FIXED_ACCOUNT` only*](#account_resolution-admits-fixed_account-only).
- **`control_account`** — a control account *is* a GL account with no independent lifecycle.
  Classification lives on `gl_account.is_control_account` and `control_subledger_kind`.
- **`gl_account_balance`** (an authoritative stored current balance) — a per-account write hotspot
  on every posting and a silent divergence risk. `gl_account_daily_balance` answers an as-of
  balance from one row read per key instead, and is rebuildable from `journal_line`. Note that
  OFBiz trunk does not carry a running balance on `GlAccount` either; it keeps a `GlAccountHistory`
  period rollup, which is closer to the projection adopted here. See ADR 0020.
- **Any member or product subsidiary-ledger table** — product-owned-future. Accounting creates none
  and holds no foreign key to them.

## Issue #370: year-end close (V58)

[ADR 0049](../adr/0049-year-end-close-and-retained-earnings.md) and
[ADR 0059](../adr/0059-year-end-close-and-retained-earnings.md), which refreshes it for the
foreign-currency work that landed after it, are **Accepted** with the owner's recommended options
(2026-12-09 and 2026-12-17). `V58__accounting_year_end_close.sql` (non-transactional, after #489's
`V57`) transcribes this section: the `RETAINED_EARNINGS` designation and the `CLOSING` entry type.
Its ADR 0059 `chk_journal_entry_closing_source` is not built, because `journal_entry` has no
`source_module` column: the engine refuses a `CLOSING` request from any other module, and
`YearEndCloseRuleTests` keeps the one caller.

### `gl_account` addition

`V48` (#122) created the column `designation`, with the closed set `('FX_ROUNDING')`, its shape
CHECK and `uq_gl_account_designation` (ADR 0050 decision 6), and `V54` (#445) widened it with
`FX_REVALUATION`. The designations share the column rather than adding one single-value column
each, so `V58` only widens `chk_gl_account_designation` (extending `V57`'s set) and adds its own shape
CHECK; the unique index already
counts every designation.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `designation` | `TEXT` | yes | `RETAINED_EARNINGS` on the one account a year-end close moves earnings into; `NULL` on every account with no designation |

| Constraint | Definition | Why |
| --- | --- | --- |
| `chk_gl_account_designation` (widened) | `CHECK (designation IN ('FX_ROUNDING', 'FX_REVALUATION', 'FX_REALISED', 'RETAINED_EARNINGS'))` | A closed set, widened by a forward migration when a designation is added |
| `chk_gl_account_designation_retained_earnings` | `CHECK (designation IS DISTINCT FROM 'RETAINED_EARNINGS' OR (account_class = 'EQUITY' AND account_usage = 'POSTABLE' AND NOT is_contra_account AND NOT is_control_account))` | Earnings can only be closed into an ordinary, postable equity account: a control account's legs need a sub-ledger position the closing leg does not carry |
| `uq_gl_account_designation` | unchanged from `V48`: partial unique index `(organisation_id, designation) WHERE designation IS NOT NULL AND status <> 'CANCELLED'` | One account per designation per tenant (the `V11` precedent); a cancelled draft frees the designation (the `V45` precedent) |

The designation is set on a `DRAFT`, approved with the account, and fixed once the account is
`ACTIVE`. The designated account cannot be deactivated. It must be in the functional currency (the
chart service's rule, because the functional currency is on the organisation, not the row), since
the closing line is functional. It keeps the `manual_posting_allowed` flag, but since `V74` no
manual journal or posting rule posts to it: a surplus is appropriated by its own journal (#524).

### `journal_entry` changes

| Constraint | Definition | Why |
| --- | --- | --- |
| `chk_journal_entry_type` (widened) | `CHECK (entry_type IN ('STANDARD', 'MANUAL', 'REVERSAL', 'REVALUATION', 'CLOSING'))` | A closing journal is told apart in the schema, not by parsing its source reference |

The type CHECK is added `NOT VALID` and then validated in a later statement of a
**non-transactional** migration (`executeInTransaction=false`). Only with a commit in between does
the scan of a hot table run under `SHARE UPDATE EXCLUSIVE`: in one transaction the
`ACCESS EXCLUSIVE` lock the `ADD CONSTRAINT` took is held through the validation (ADR 0049
decision 9). The ADR's `chk_journal_entry_closing_source` is **not built**: `journal_entry` has no
`source_module` column, so "only the year-end close writes one" is the engine's rule
(`accounting.context_mismatch` for a `CLOSING` request from another module) and an architecture
rule's, not a CHECK's.
`chk_journal_entry_reversal_link` is unchanged: a `CLOSING` journal is never a reversal and is
never reversed.

A closing journal is posted on the fiscal year's `end_date`, in its final period, through the
engine:

- one journal per branch scope (`branch_key`), all lines in the functional currency at par: every
  income and expense account is functional (`V48`), so the per-currency split of ADR 0049 owner
  decision 2 is superseded by ADR 0059 decision 2;
- one line per income or expense account (the `FX_ROUNDING`, `FX_REVALUATION` and, if it exists,
  `FX_REALISED` accounts included) with a non-zero balance at `end_date`, on the opposite side;
- one balancing line to the designated account, only when the scope's net earnings are not zero
  (a zero line is refused by `chk_journal_line_amount`).

Its `posting_request.source_reference` is
`fiscal-year-close:<year id>:<branch key>:<n>`. It enters the engine only through the
final-period close's internal path, with the exemptions `REVALUATION` already has (the backdate
break-glass, the session-branch match and branch postability; ADR 0059 decision 4), and is exempt
from the FX-rounding bound and the declared-rate check.

### What `V58` and its tests prove

- A `RETAINED_EARNINGS` designation on a non-equity, header, contra or control account is
  refused, as is a second retained-earnings account in one tenant. A cancelled draft's
  designation does not block a new one.
- A `CLOSING` journal from any `source_module` but `accounting` is refused by the engine
  (`YearEndCloseIntegrationTests`), not by a CHECK.
- The widened type CHECK admits every existing row: `VALIDATE` succeeds on a ledger of the three
  existing types.
- The validation runs after a commit, under `SHARE UPDATE EXCLUSIVE`: a posting is not blocked
  while it scans.
- The application role's privileges on both tables are unchanged
  (`ApplicationRolePrivilegesTests`).

## Per-account currency and declared rates (V48, #122)

`V48__accounting_account_currency_and_designation.sql` transcribes this section of
[ADR 0050](../adr/0050-per-account-currency-and-declared-exchange-rates.md), whose recommended
options the owner chose on 2026-12-12. It is the schema half. The engine half followed in #122's
third change: the posting engine converts and checks each leg, the manual-journal service fills and
checks the conversion pair below, the request fingerprint carries a fact's rate, a reversal mirrors
the original's conversion, and the verification read and the header-versus-lines proof apply the
header's currency rule (see "Engine refusals" below).

### `gl_account` additions

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `currency_code` | `CHAR(3)` | no | The one ISO 4217 currency the account holds. Backfilled from `organisation.base_currency_code`; no column default (a default cannot read another table), so `ChartOfAccountsService.create` fills an omitted currency with the functional currency. Editable only while `DRAFT`, and refused by `fk_journal_line_account_currency` once a line references the account |
| `designation` | `TEXT` | yes | `FX_ROUNDING` on the one account a caller posts a cross-currency rounding residue to. The column is shared with #370's `RETAINED_EARNINGS` (see "Issue #370: year-end close (V58)"), which widens its closed set. Set on a `DRAFT`, approved with the account, fixed once it is `ACTIVE`; a `CANCELLED` account keeps its value but no longer holds the designation |

| Constraint | Definition | Why |
| --- | --- | --- |
| `chk_gl_account_currency` | `CHECK (currency_code ~ '^[A-Z]{3}$')` | The schema's currency convention; `MoneyPolicy.requireSettlementCurrency` validates the code itself |
| `uq_gl_account_currency_key` | `UNIQUE (organisation_id, id, currency_code)` | The target of `fk_journal_line_account_currency` |
| `chk_gl_account_designation` | `CHECK (designation IN ('FX_ROUNDING'))`, widened by `V54`, `V57` and `V58` | A closed set |
| `chk_gl_account_designation_fx_rounding` | `CHECK (designation IS DISTINCT FROM 'FX_ROUNDING' OR (account_class IN ('INCOME', 'EXPENSE') AND account_usage = 'POSTABLE' AND NOT is_control_account AND manual_posting_allowed))` | A rounding residue is a profit-and-loss amount, posted on a manual journal. That the account is in the functional currency is the application's check: no CHECK can read the organisation |
| `uq_gl_account_designation` | partial unique index `(organisation_id, designation) WHERE designation IS NOT NULL AND status <> 'CANCELLED'` | One account per designation per tenant (`V11`); a cancelled draft frees it (`V45`) |

A control account, an income or expense account, and an `FX_ROUNDING` account must be in the
functional currency. The application refuses each of them, because a CHECK cannot read
`organisation.base_currency_code` (ADR 0050 decisions 6 and 10). `ChartOfAccountsService`
(through `GlAccountCurrencyPolicy`) names each refusal before the schema can:

| Code | Status | When |
| --- | --- | --- |
| `accounting.currency_invalid` | 422 | An explicit currency is not an ISO 4217 settlement currency (`XXX`, the metals, an unknown code); create and amend, before any lock |
| `accounting.gl_account_not_amendable` | 409 | The currency or the designation of an account that has left `DRAFT` changes (the existing rule for every field but the name and description) |
| `accounting.profit_and_loss_account_currency_not_functional` | 422 | An `INCOME` or `EXPENSE` account, created or amended, is not in the functional currency: a year-end close could not represent its foreign balance (decision 10) |
| `accounting.gl_account_designation_invalid` | 422 | An `FX_ROUNDING` account is not a postable, manual-posting, non-control `INCOME` or `EXPENSE` account in the functional currency |
| `accounting.gl_account_designation_taken` | 409 | Another live account of the tenant holds the designation; also the translation of a `uq_gl_account_designation` violation a concurrent write raised |
| `accounting.fx_rounding_account_in_use` | 409 | A deactivation of the `FX_ROUNDING` account, asked first by `GlAccountDeactivationPolicy` |

None of them writes an audit row: like the control-class refusals beside them, they are
validation of the caller's input, refused before any write.

### `journal_line` changes

| Constraint | Definition | Why |
| --- | --- | --- |
| `fk_journal_line_account_currency` | `FOREIGN KEY (organisation_id, gl_account_id, currency_code) REFERENCES gl_account (organisation_id, id, currency_code)`, **replacing** `V7`'s `fk_journal_line_account` | A line's currency is its account's, and a referenced account's currency cannot be updated (`23503`): the freeze, with no trigger |
| `fk_journal_line_entry_agreement` (rebuilt) | over `(organisation_id, journal_entry_id, fiscal_period_id, posting_date, functional_currency_code, branch_key)`, **without `currency_code`** | One journal may hold several transaction currencies. A line still agrees with its header on period, date, branch and functional currency |
| `chk_journal_line_same_currency_identity` | unchanged | A functional-currency line still converts at par |

`exchange_rate`'s comment is restated: *functional units per one unit of the line's currency*,
the value the caller declared as `functionalPerUnitRate`, and `1` only on a functional-currency
line.

### `journal_entry` changes

| Constraint | Definition | Why |
| --- | --- | --- |
| `uq_journal_entry_line_agreement` (rebuilt) | `UNIQUE (organisation_id, id, fiscal_period_id, posting_date, functional_currency_code, branch_key)` | The target of the rebuilt agreement key |

`currency_code` keeps `V7`'s type and is restated: the transaction currency every line shares, or
the functional currency when the lines are mixed. `posting_request.currency_code` follows the
same rule over the request's facts (the functional currency when it has none). The engine's
verification read and the header-versus-lines proof check the header's value; the database cannot
compare it across rows.

### `manual_journal_line` additions

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `exchange_rate` | `NUMERIC(20, 10)` | yes | The declared functional-per-unit rate; `1` on a functional-currency line |
| `functional_amount` | `NUMERIC(23, 6)` | yes | The declared functional amount; equals `amount` on a functional-currency line |

| Constraint | Definition | Why |
| --- | --- | --- |
| `chk_manual_journal_line_conversion_pair` | `CHECK ((exchange_rate IS NULL) = (functional_amount IS NULL))` | Both declarations or neither |
| `chk_manual_journal_line_exchange_rate` | `CHECK (exchange_rate > 0)` | As `journal_line` |
| `chk_manual_journal_line_functional_amount` | `CHECK (functional_amount > 0)` | As `journal_line` |

The migration backfills both columns on existing lines in their organisation's functional
currency (`1` and `amount`), whatever the journal's status. A line in another currency stays
`NULL` and cannot be submitted until completed (`accounting.exchange_rate_required`). Since #122's
engine change the store writes both columns: a functional-currency line as `1` and its amount, a
foreign line as declared, or neither while a draft leaves both empty (a draft line declaring only
one is refused). `fk_manual_journal_line_account` keeps its two columns: a draft naming an account
must not freeze the account's currency, and `ManualJournalService` refuses a currency mismatch by
name before it is saved.

### Engine refusals (#122's engine change)

No migration: the codes `PostingLegsPolicy` raises for a leg (posting, dry run, preview and manual
journal submission share it), each a 422 with no audit row, like the eligibility refusals beside
them.

| Code | When |
| --- | --- |
| `accounting.leg_currency_not_account_currency` | A leg, or a manual-journal line at create, amend or submit, is in a currency its account does not hold |
| `accounting.exchange_rate_required` | A foreign leg has no rate or no functional amount (a rule's fact without a rate; a manual line not completed, or declaring one of the pair) |
| `accounting.exchange_rate_invalid` | A rate is not positive or does not fit `NUMERIC(20, 10)` after trailing zeros are stripped; a functional-currency leg or fact declares a rate other than `1` |
| `accounting.functional_amount_rounds_to_zero` | `amount × rate` rounds to zero at the functional minor unit, before `CHECK (functional_amount > 0)` can fail it |
| `accounting.functional_amount_mismatch` | A caller's functional amount is not `amount × rate` rounded `HALF_EVEN`, or a functional-currency leg's is not its amount |
| `accounting.fx_rounding_line_invalid` | A second line on the `FX_ROUNDING` account, or one in a journal whose other lines, converted before rounding (`amount × rate`, signed by side), do not balance to within half a functional minor unit; a reversal is exempt, and so is #370's `CLOSING` journal |
| `accounting.posting_request_conflict` | (existing) a retry whose fact declares a different rate |
| `accounting.exchange_rate_outside_tolerance` | A foreign leg of a tenant with an approved default tolerance declares a rate outside the band around the approved `DAILY` reference (#444, ADR 0054); a reversal is exempt |
| `accounting.exchange_rate_reference_missing` | Such a tenant has no approved `DAILY` reference for the leg's currency dated within its `max_rate_age_days` of the posting date (#444) |

`accounting.currency_not_supported` stays for a sub-ledger provider answering in another currency.
`GlAccountDeactivationPolicy` refuses a foreign account that still holds its own currency in any
branch with the existing `accounting.gl_account_has_open_position`.

### What `V48` proves before it merges

`AccountCurrencySchemaIntegrationTests` and `AccountCurrencyMigrationIntegrationTests` prove each
bullet; `GlAccountCurrencyIntegrationTests` proves the application's half.


- Every existing account is backfilled with its organisation's base currency, and the column is
  `NOT NULL` afterwards.
- A line whose currency differs from its account's is refused (`23503`,
  `fk_journal_line_account_currency`), and so is an update of a referenced account's currency.
  An unreferenced `DRAFT` account's currency can still change.
- A journal holding lines in two currencies is accepted by the rebuilt agreement key. A line
  whose period, date, branch or functional currency differs from its header's is still refused.
- An `FX_ROUNDING` designation on a balance-sheet, header or control account, or on one that does
  not allow manual posting, is refused, as is a second one in a tenant. A cancelled draft frees
  it.
- The manual-journal conversion pair is all or nothing, and the backfill fills exactly the
  functional-currency lines.
- The migration refuses, naming the first row, to install over a ledger whose lines already
  disagree with their account's backfilled currency (the `V40` precedent): none can exist today,
  because every line is in the functional currency.
- The application role's privileges are unchanged (`ApplicationRolePrivilegesTests`).

## Issue #443: own-currency balances (`V51`)

**Designed in [ADR 0053](../adr/0053-balances-in-each-accounts-own-currency.md), implemented by
`V51__accounting_daily_balance_account_currency.sql`** (the projection, its build, rebuild, proofs
and the sweep's foreign-account step; the read models that serve these columns are later changes of
the same stack).

`gl_account_daily_balance.currency_code` keeps its meaning, **the functional currency**, and its
place in `uq_gl_account_daily_balance_key`. Since `V48` an account holds one currency, so one
account's rows carry one functional and one own currency, equal exactly when the account is in the
functional currency. The new columns state the second.

### `gl_account_daily_balance` additions

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `account_currency_code` | `CHAR(3)` | no | The account's own currency, `gl_account.currency_code`. Equal to `currency_code` exactly when the account is in the functional currency |
| `opening_signed_account_currency` | `NUMERIC(23, 6)` | no | This key's closing own-currency balance on its previous row, carried forward; `0` when the key has no earlier row |
| `debit_account_currency` | `NUMERIC(23, 6)` | no | Sum of `amount` over the day's `DEBIT` lines |
| `credit_account_currency` | `NUMERIC(23, 6)` | no | Sum of `amount` over the day's `CREDIT` lines |
| `movement_signed_account_currency` | `NUMERIC(23, 6)` | no | **Generated**, `debit_account_currency - credit_account_currency` |
| `closing_signed_account_currency` | `NUMERIC(23, 6)` | no | **Generated**, `opening_signed_account_currency + debit_account_currency - credit_account_currency` |

A functional-currency account stores them too, equal to its functional figures: one reader for
every account, and the equality is a CHECK rather than a convention (ADR 0053 decision 2).

| Constraint | Definition | Why |
| --- | --- | --- |
| `fk_gl_account_daily_balance_account_currency` | `FOREIGN KEY (organisation_id, gl_account_id, account_currency_code) REFERENCES gl_account (organisation_id, id, currency_code)`, **replacing** `fk_gl_account_daily_balance_account` | The account is the tenant's and the row's own currency is the account's, in one key over `V48`'s `uq_gl_account_currency_key` (the `fk_journal_line_account_currency` technique) |
| `chk_gl_account_daily_balance_same_currency_identity` | `CHECK (account_currency_code <> currency_code OR (opening_signed_account_currency = opening_signed_functional AND debit_account_currency = debit_functional AND credit_account_currency = credit_functional))` | A functional-currency account's two sets of figures are one set: the projection's mirror of `chk_journal_line_same_currency_identity` |
| `chk_gl_account_daily_balance_account_currency` | `CHECK (account_currency_code ~ '^[A-Z]{3}$')` | The schema's currency convention |
| `chk_gl_account_daily_balance_account_currency_debit` | `CHECK (debit_account_currency >= 0)` | Direction carries the sign (`INV-3`) |
| `chk_gl_account_daily_balance_account_currency_credit` | `CHECK (credit_account_currency >= 0)` | As above |
| `chk_gl_account_daily_balance_account_currency_movement` | `CHECK (debit_account_currency > 0 OR credit_account_currency > 0)` | Sparseness from the own-currency side: every line has `amount > 0` |

No index is added and the key is unchanged: `account_currency_code` depends on `gl_account_id`, and
every read of the new columns reads a row it already reads for the functional ones.

### The rebuild query, own-currency half

The functional rebuild query above is unchanged, and a functional-currency account's own-currency
figures are its functional ones. For an account outside the functional currency the build adds two
sums, and with them a heap fetch per line, since `amount` is not in
`idx_journal_line_account_date`'s `INCLUDE` list:

```sql
SELECT jl.organisation_id,
       jl.gl_account_id,
       jl.branch_id,
       jl.posting_date,
       COALESCE(SUM(jl.functional_amount)
                FILTER (WHERE jl.direction = 'DEBIT'), 0)  AS debit_functional,
       COALESCE(SUM(jl.functional_amount)
                FILTER (WHERE jl.direction = 'CREDIT'), 0) AS credit_functional,
       COALESCE(SUM(jl.amount)
                FILTER (WHERE jl.direction = 'DEBIT'), 0)  AS debit_account_currency,
       COALESCE(SUM(jl.amount)
                FILTER (WHERE jl.direction = 'CREDIT'), 0) AS credit_account_currency,
       COUNT(*)                                            AS line_count
FROM public.journal_line jl
WHERE jl.organisation_id = :organisation_id
  AND jl.gl_account_id = :gl_account_id
  AND jl.posting_date >= :from_date
GROUP BY jl.organisation_id,
         jl.gl_account_id,
         jl.branch_id,
         jl.posting_date
ORDER BY jl.branch_id, jl.posting_date;
```

Summing `amount` within one account is exact, because every line of an account is in that
account's one currency (`fk_journal_line_account_currency`). No sum passes through a rate and
nothing is rounded: every `amount` was settled at its currency's minor unit when posted.

### The proofs, own-currency half

- The **drift proof** adds the two own-currency sums to its journal side, grouped by the line's
  `currency_code`, and `account_currency_code` and the two own-currency columns to its stored side.
  The join adds `account_currency_code` to the line's `currency_code`, and the disagreement adds
  `debit_account_currency <> debit_total_account_currency` and its credit twin. A sound projection
  still returns zero rows.
- The **opening-chain proof** adds the own-currency chain: each row's
  `opening_signed_account_currency` equals the previous row's `closing_signed_account_currency`,
  and the earliest row of each key opens at zero.
- The scheduled `accounting-proof-sweep` adds a projection-only step for every account outside the
  functional currency, since it proves control accounts only and a control account is functional
  (ADR 0053 decision 6): `ControlAccountScheduledProof.proveProjection` runs the same drift and
  opening-chain proofs for one such account, with its own rotation window
  (`finaxis.accounting.proof-sweep.max-foreign-accounts-per-run`), and `ProofSweepRun` reports
  `foreignAccounts`, `foreignProjectionSound`, `foreignProjectionUnsound`, `foreignNotEligible`,
  `foreignProofsFailed`, `foreignDriftRows`, `foreignOpeningChainBreaks` and
  `foreignProjectionNotBuilt` beside the control-account counts.

### The migration

One transaction, `lock_timeout` 5 s, not idempotent (the `V40` and `V48` precedent). It asserts that
every row's `currency_code` is its organisation's base currency, adds the stored columns nullable,
and backfills: a functional-currency account's rows copy their functional figures, and a foreign
account's rows take theirs from `journal_line.amount` (the day's sums, and the signed sum before the
day for the opening). It **refuses**, naming the account, branch and date, two things. One is a
foreign account's row whose `line_count`, functional debit or credit sum, or functional opening
differs from the journal's for that day. The other is a journal day of a foreign account that
lies behind a later projected row but has no row of its own: the later row's opening would then
carry that day's movement, and the own-currency chain could not be continuous. The message says
the remedy, the operator rebuild of that account. Then the migration sets `NOT NULL`, adds the
generated columns, the CHECKs and the replacing foreign key (which takes `SHARE ROW EXCLUSIVE` on
`gl_account` while it validates, blocking chart edits but not postings), and asserts the result.
Adding a stored generated column rewrites the table under `ACCESS EXCLUSIVE`, which blocks reports
and the build but not postings; the table is a projection and small today, so this should land
before the first production tenant. The application role's grants on the table are unchanged
(`SELECT, INSERT, UPDATE, DELETE`, `V42`).

### What the #443 migration proves

- Every new constraint, by name: a row whose own currency is not its account's (`23503`); a
  functional-currency row whose two sets of figures differ (`23514`); a zero own-currency movement.
- The backfill copies a functional account's figures and derives a foreign account's from the
  journal, so the drift and opening-chain proofs return nothing afterwards.
- The migration refuses a foreign account's drifted row, naming it: a wrong `line_count`, a wrong
  functional debit or credit (only `debit_functional` changed,
  the one column a defect in the functional build moves) and a wrong functional opening, each.
- The application role's privileges are unchanged (`ApplicationRolePrivilegesTests`).

## Issues #444-#447: reference rates, revaluation, foreign control accounts, exchange rules

All four are built: #444 by `V53` (ADR 0054, Accepted), #445 by `V54` (ADR 0055, Accepted in part;
its decision 9 followed as #489, `V57`), #446 by `V52` (ADR 0056, whose status line still reads
Proposed) and #447 by `V55` (ADR 0057, Accepted). The sections below were written as the design and
keep that wording where they give the reasons.

### #444: reference exchange rates and a tolerance ([ADR 0054](../adr/0054-reference-exchange-rates-and-tolerance.md))

Migrated by `V53`. The engine checks a declared rate against them (ADR 0054 decisions 4-7). A rate
and a tolerance are configuration, not balance-bearing: no journal, no projection and no audit
amount is written, so the atomicity fixture of ADR 0018 does not apply to them.

`exchange_rate` (authoritative, accounting, tenant-scoped, identifier pair and the standard audit set):

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `currency_code` | `CHAR(3)` | no | The foreign currency; never the functional one |
| `functional_currency_code` | `CHAR(3)` | no | The tenant's functional currency, copied as `V40` copies it |
| `rate_type` | `TEXT` | no | `DAILY` (the posting check) or `CLOSING` (ADR 0055) |
| `rate_date` | `DATE` | no | The business date the rate is for |
| `functional_per_unit_rate` | `NUMERIC(20, 10)` | no | Functional units per one unit of `currency_code` (ADR 0050 decision 3), `> 0` |
| `source` | `TEXT` | no | `MANUAL` now; a provider code later |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED` or `REVOKED` (`V125`) |
| `proposed_by`, `decided_by`, `decided_at` | `UUID`, `UUID`, `TIMESTAMPTZ` | no, yes, yes | `V47`'s shape: no foreign key on the actors, the proposer never decides, a decision is recorded whole |
| `superseded_by_rate_id` | `UUID` | yes | `V125`: the approved correction that replaced a `SUPERSEDED` rate, of the same tenant; null for one replaced before `V125` |
| `revoked_by`, `revoked_at`, `revocation_reason` | `UUID`, `TIMESTAMPTZ`, `TEXT` | yes | `V125`: set together exactly when `REVOKED`; never the approver; the reason is 1-500 characters |

The CHECKs: `chk_exchange_rate_currency` (both codes three capitals and different),
`chk_exchange_rate_type`, `chk_exchange_rate_positive`, `chk_exchange_rate_source`,
`chk_exchange_rate_status`, `chk_exchange_rate_decision` (a decision is recorded whole exactly when
the row is no longer `PENDING`), `chk_exchange_rate_second_actor` (the proposer never decides an
`APPROVED`, `REJECTED`, `SUPERSEDED` or `REVOKED` row), `chk_exchange_rate_withdrawn_by_proposer`,
`chk_exchange_rate_revocation`, `chk_exchange_rate_superseded_by` (a `SUPERSEDED` row only, never
itself; `fk_exchange_rate_superseded_by` holds the tenant),
`chk_exchange_rate_decision_reason` (a reason on a `REJECTED` row only) and
`chk_exchange_rate_version`. A superseded row keeps its approver's `decided_by` and `decided_at`.
Also `proposed_at`, `decision_reason` (`TEXT`, null unless rejected, 1-500 characters) and the
standard audit set.

Indexes: `uq_exchange_rate_approved` (partial unique, `(organisation_id, currency_code, rate_type,
rate_date) WHERE status = 'APPROVED'`) and the lookup index `(organisation_id, currency_code,
rate_type, rate_date DESC) WHERE status = 'APPROVED'`, which answers "the rate in force for this
currency on this date" as one probe. Privileges: `SELECT, INSERT` and a column-level `UPDATE` on the
decision, supersession and revocation columns only.

`exchange_rate_tolerance` (the same lifecycle plus `RETIRED`): `currency_code` (null is the tenant
default), `tolerance_bps INTEGER` (`0` to `10000`), `max_rate_age_days INTEGER` (`0` to `31`). One
`APPROVED` row per tenant and currency (null counted as one value). An approved default turns the
check on; retiring it turns it off. It adds `proposed_by`, `proposed_at`, `decided_by`, `decided_at`,
`decision_reason`, `retired_by`, `retired_at` (a retirement is recorded whole exactly when the
row is `RETIRED`) and `retirement_reason` (`V125`; null for a band its successor replaced or one
retired before it), and the indexes `uq_exchange_rate_tolerance_pending` and
`uq_exchange_rate_tolerance_approved` (one `PENDING` and one `APPROVED` row per tenant and currency,
a null currency counted as one value). The application role holds `SELECT, INSERT` and a
column-level `UPDATE` on the decision and retirement columns. **Approving a tolerance for a scope
that already has an `APPROVED` row retires that row in the same transaction**, and the new approver
must not be the approver of the row retired (`accounting.exchange_rate_tolerance_retirer_is_approver`).

Error codes (all `accounting.`): `exchange_rate_batch_invalid`, `exchange_rate_currency_functional`,
`exchange_rate_not_found`, `exchange_rate_not_pending`, `exchange_rate_pending` (a `PENDING` rate
already exists for the currency, type and date), `exchange_rate_self_approval`,
`exchange_rate_not_the_proposer`, `exchange_rate_not_approved`,
`exchange_rate_revoker_is_approver`, `exchange_rate_reason_required`, `exchange_rate_reason_too_long`
and the `exchange_rate_tolerance_` forms of the same (`invalid`, `not_found`, `not_pending`,
`pending`, `not_approved`, `self_approval`, `not_the_proposer`, `retirer_is_approver`,
`reason_required`, `reason_too_long`).

### #445: period-end revaluation ([ADR 0055](../adr/0055-period-end-fx-revaluation.md))

Migrated by `V54`. What it holds:

- `gl_account.is_monetary BOOLEAN NOT NULL`, no default, backfilled `account_class IN ('ASSET',
  'LIABILITY')`; `chk_gl_account_monetary_class` keeps it `false` for `EQUITY`, `INCOME` and
  `EXPENSE`. The backfill is a guess the operator reviews with
  `docs/operations/sql/fx-revaluation-monetary-flag-review.sql`
  (`docs/operations/fx-revaluation-monetary-flag-review.md`). The flag is on the chart API
  (`is_monetary`, nullable on create and update, defaulting by class) and changes through an
  amendment of an `ACTIVE` account until a revaluation line references the account, after which it
  is fixed (409 `accounting.gl_account_monetary_flag_fixed`).
- `chk_gl_account_designation` admits `FX_REVALUATION` beside `FX_ROUNDING`;
  `chk_gl_account_designation_fx_revaluation` makes it an `INCOME` or `EXPENSE`, postable, not a
  control account and **not** `manual_posting_allowed`; `uq_gl_account_designation` (V48) already
  allows one live holder. The chart service adds the functional-currency rule and, with the engine,
  the entry-type restriction: only a `REVALUATION` journal and a `REVERSAL` (and, since `V58`, a
  `CLOSING` journal) may post to it, and a posting rule that names it is refused when drafted,
  amended, submitted (the preview) and approved (422
  `accounting.fx_revaluation_account_restricted`).
- `chk_journal_line_amount` is `amount > 0 OR (amount = 0 AND currency_code <>
  functional_currency_code)`, added `NOT VALID` and validated. The engine admits a zero foreign
  amount only for a `REVALUATION` journal and the reversal of one (a mirror, and only where the
  original line is zero); the declared rate and a positive functional amount are required.
  `chk_journal_line_functional_amount` is unchanged, so a line is never zero in both currencies.
- `chk_journal_entry_type` admits `REVALUATION`. The source-module CHECKs are patterns and need no
  widening. A revaluation journal takes neither the FX-rounding bound nor the reference-rate check.
- `chk_gl_account_daily_balance_account_currency_movement` (V51) is relaxed to admit a zero
  own-currency movement for a foreign account (`... OR account_currency_code <> currency_code`), so
  the projection of a day holding only a revaluation line stores; a functional account's row still
  cannot (the movement and identity CHECKs both refuse it).
- `fx_revaluation_run` (period, number, date, counts, actor; unique per period and number) and
  `fx_revaluation_line` (per account and branch: foreign and functional balance, closing rate and the
  `exchange_rate` row it came from, target, adjustment and journal; `adjustment = target - balance`
  and a journal exactly when the adjustment is not zero; unique per run, account and branch, with
  `branch_key` as in V40). Append-only: the application role holds `SELECT, INSERT`.
- `fx_revaluation.view` (`VIEW`, `LOW`, id `…034`) and `fx_revaluation.run` (`MUTATION`, `MEDIUM`,
  id `…035`, requires `fx_revaluation.view`, `gl_account.view` and `journal.view`). Administrators
  hold both (V23's rule), the seeded `ACCOUNTING_APPROVER` both, no other bundle. The catalogue is
  now 95 codes, 94 `ACTIVE`; the accounting block is `…01`-`…35`.

New error codes: `accounting.fx_revaluation_account_in_use` (409, the account cannot be
deactivated), `accounting.fx_revaluation_account_restricted` (422),
`accounting.gl_account_monetary_class_invalid` (422) and `accounting.gl_account_monetary_flag_fixed`
(409).

Not in `V54` (built after it, with no further migration, ADR 0055): the run computation
(`FxRevaluationPlanner`), the run service and routes (`/api/v1/accounting/fx-revaluations`), and the
close readiness check `fx_revaluation_current`, which read only these tables. New error codes:
`accounting.fx_revaluation_period_not_ended` (409), `accounting.fx_revaluation_closing_rate_missing`
(409), `accounting.fx_revaluation_not_current` (409, the close), `accounting.fx_revaluation_account_missing`
(422) and `accounting.fx_revaluation_run_not_found` (404). The close's `closeProof` gains
`accountsRevalued`.

### #446: foreign-currency control accounts ([ADR 0056](../adr/0056-foreign-currency-control-accounts.md))

- `uq_gl_account_control_kind` is rebuilt over `(organisation_id, control_subledger_kind,
  currency_code) WHERE is_control_account`.
- `control_account_reconciliation_run.currency_code` is restated as "the currency proven"; no column
  or constraint changes, since its CHECK is a shape check only.

### #447: exchange rules ([ADR 0057](../adr/0057-posting-rules-that-exchange-between-currencies.md))

- Migrated by `V55`. `posting_rule_leg.is_rounding BOOLEAN NOT NULL`; `amount_source` and `direction` become nullable;
  `chk_posting_rule_leg_rounding_shape` ties a null fact and a null side to a rounding leg exactly;
  `uq_posting_rule_leg_rounding` allows at most one rounding leg per version.
- Delivered with no migration: the request DTO's `rounding` leg (ADR 0057 decision 9) and the
  worked exchange-rule example in `docs/architecture/accounting-foundation.md` ("Posting Across
  Currencies"), with the fingerprint, replay and reference-check tests.

## Issue #489: realised FX gain or loss (built in `V57`)

[ADR 0058](../adr/0058-realised-fx-gain-loss-at-settlement.md) is **Accepted** and `V57` built what
follows. It adds no table, no permission and no trigger. The wording below is the design's.

### `gl_account` addition

`designation` (created by `V48`, widened by `V54`, and by `V58` after this one) gains
`FX_REALISED`. The designations share the column, so each migration extends the earlier's set.

| Constraint | Definition | Why |
| --- | --- | --- |
| `chk_gl_account_designation` (widened) | adds `'FX_REALISED'` to the closed set | One net account for the result a settlement realises (decision 7) |
| `chk_gl_account_designation_fx_realised` | `CHECK (designation IS DISTINCT FROM 'FX_REALISED' OR (account_class IN ('INCOME', 'EXPENSE') AND account_usage = 'POSTABLE' AND NOT is_control_account AND NOT manual_posting_allowed))` | The shape of `FX_REVALUATION`'s: a manual journal cannot post to it; the engine's derived line can. The functional-currency rule is the chart service's, as for the other two designations |
| `uq_gl_account_designation` | unchanged from `V48` | One live holder per designation per tenant |

### `journal_line` addition

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `market_functional_amount` | `NUMERIC(23, 6)` | yes | `M = round(amount × exchange_rate)` on a line the engine restated at carrying; `NULL` on every other line. `functional_amount` on such a line is the carried value `C` (what moved `Φ`), and the realised figure is `±(market_functional_amount - functional_amount)` |

| Constraint | Definition | Why |
| --- | --- | --- |
| `chk_journal_line_market_amount` | `CHECK (market_functional_amount IS NULL OR (currency_code <> functional_currency_code AND amount > 0 AND market_functional_amount > 0 AND abs(market_functional_amount - amount * exchange_rate) <= 0.5 * entry_line_count))` | A restated line is foreign and positive, and its market value is within half a unit per line of the journal of `amount × rate`: a residual leg is the rest of the fact's total, so it carries every other share's rounding (ADR 0057); the exact minor-unit rounding is the engine's, as for every conversion (ADR 0050 decision 4) |

`exchange_rate` keeps meaning the declared (market) rate, which ADR 0054's check judges, and
`chk_journal_line_same_currency_identity` is unchanged. A reversal's mirrored lines carry `NULL`.
The engine adds a derived line on the `FX_REALISED` account (functional currency, amount
`|M - C|`, written only when non-zero), which is why the header's `line_count` and each line's
`entry_line_count` (`V50`) are set from the final list. The application role's `INSERT` on
`journal_line` covers the column.

### `manual_journal_line` and `posting_rule_leg` additions

| Table | Column | Type | Null | Meaning |
| --- | --- | --- | --- | --- |
| `manual_journal_line` | `settles_at_carrying` | `BOOLEAN` | no | The caller asks the engine to restate this foreign line at the carrying value; backfilled `FALSE` |
| `posting_rule_leg` | `settles_at_carrying` | `BOOLEAN` | no | The same, for a rule's leg; backfilled `FALSE` |

| Constraint | Definition | Why |
| --- | --- | --- |
| `chk_posting_rule_leg_settles_not_rounding` | `CHECK (NOT (is_rounding AND settles_at_carrying))` | A rounding leg (ADR 0057) is derived and never a settlement |

The rule leg's flag is rule configuration and stays **out** of the posting fingerprint (a retry
stays valid after a rule changes or retires). A manual line's flag is not hashed either: a manual
journal's source reference derives from its immutable draft, so a retry cannot differ (an
assumption of the #489 delivery; ADR 0058 left it open).
The rules a CHECK cannot state are the engine's and the rule service's: the line reduces a foreign
monetary balance within its branch scope, does not exceed it, is the only flagged line for its
account and scope in the journal, and the tenant holds a live `FX_REALISED` account (ADR 0058
decisions 2, 6 and 7).

### What the #489 migration proves (`RealisedFxSchemaIntegrationTests`)

- A `FX_REALISED` designation on a non-income-or-expense, header, control or
  `manual_posting_allowed` account is refused, as is a second holder.
- `market_functional_amount` on a functional-currency line, a zero-amount line or a non-positive
  value is refused, and a value more than half a unit from `amount × exchange_rate` is refused.
- Every existing row satisfies the new CHECKs (`NOT VALID`, then `VALIDATE`), and the
  `NOT NULL` flags backfill `FALSE`.
- The application role's privileges on every table are unchanged
  (`ApplicationRolePrivilegesTests`).

## Issue #449: balance watch (suspense and clearing thresholds)

`V56` adds `gl_account.balance_watch` (`SUSPENSE` or `CLEARING`, nullable) and the maker-checker
table `balance_watch_threshold`. **A tag, not a designation:** `V48`'s designations allow one
live account per tenant, and a tenant has several suspense and clearing accounts.
`chk_gl_account_balance_watch` holds the closed set and `chk_gl_account_balance_watch_shape` an
`ASSET` or `LIABILITY`, `POSTABLE`, non-control account (a control account has its own proof; a
header account holds no balance). The tag changes on a `DRAFT` or an `ACTIVE` account by a
`gl_account.update` holder.

`balance_watch_threshold` is a request a second person approves or rejects and only the proposer
withdraws (`PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, then `SUPERSEDED` when a successor is
approved), one per `watch_kind` and tenant. `threshold_amount` is `NUMERIC(23, 6)`, not negative, in
the tenant's functional currency. Its CHECKs state a decision is recorded whole, the approver is not
the proposer, a withdrawal is the proposer's and only a rejection has a reason; partial unique
indexes allow one `PENDING` and one `APPROVED` row per kind and tenant. The application role holds
`SELECT, INSERT` and a column-level `UPDATE` on the decision columns (`NarrowedTablePrivileges`).
There is no retire act: approving a successor supersedes the one in force.

## E1 (ADR 0061): migrated (`V69` to `V75`)

[ADR 0061](../adr/0061-core-accounting-completion.md) is **Accepted** (2026-12-23), and every
entry below is built, one migration per sub-issue: `V69` (#518), `V70` (#519), `V71` (#520), `V72`
(#521), `V73` (#523), `V74` (#524) and `V75` (#525, data only). #522 and #526 added no migration.
The next free number is `V126`. Where an entry's wording still reads as a plan, the migration and
its "As built" note govern.

Where the epic's ERD diagram differs from the table definitions here, these definitions govern.
This section also widens the settled question "`account_resolution` admits `FIXED_ACCOUNT` only"
above: `ROLE` is admitted by #518 (ADR 0061 D2). The entry for `account_mapping` under "Tables
deliberately not created" is not reversed. The mapping set is the one role indirection, not a
second posting-rule mechanism.

Conventions for each new tenant table, unless a table says otherwise: `id UUID PRIMARY KEY DEFAULT
uuidv7()`, `guid` unique, the audit columns, `row_version >= 0`, `UNIQUE (organisation_id, id)` and
tenant-composite foreign keys. Actor columns carry no foreign key. A reason is 1 to 500 characters
and not only spaces. `CREATE TABLE` runs without `IF NOT EXISTS`. Grants follow a `REVOKE ALL`. Each
new table is listed in `NarrowedTablePrivileges` and in `ApplicationRolePrivilegesTests`, and each
tenant table also gets a `SegregationRegistry` entry. "Lifecycle columns" means `status`,
`status_reason`, `submitted_by`, `submitted_at`, `decided_by`, `decided_at`, `updated_at`,
`updated_by` and `row_version`. Every second-person CHECK requires that `decided_by` differs from
`created_by` and from `submitted_by` whenever the status is approved or posted, or one that
follows it (`RETIRED`, `REVERSED`).

Global tables (`reporting_line`, `chart_template`, `chart_template_account`) have no
`organisation_id`. Their rows are seeded by migration, and the application role reads them with
`SELECT` only.

No `posting_group` table or `posting_group_id` column exists in E1 (ADR 0061 D3, A1).

### Account-role catalogue v1 (#518, built in V69)

`accounting/domain/AccountRole.kt` is a closed enum with its allowed account classes. The database
holds only a pattern CHECK, `^[A-Z][A-Z0-9_]{1,63}$`, so a product epic adds a role without a
migration. A role never names a product or a country. Control accounts are allowed for the roles
marked as control.

| Role | Meaning | Classes | Control |
| --- | --- | --- | --- |
| `CASH` | Notes and coin held by a till or vault; the `TELLER_CASH` control account (#570) | ASSET | yes |
| `SETTLEMENT` | Bank, mobile-money or switch balance a payment settles through | ASSET, LIABILITY | no |
| `PRINCIPAL` | Principal owed by a borrower | ASSET | yes |
| `INTEREST_RECEIVABLE` | Interest accrued and not yet received | ASSET | yes |
| `INTEREST_INCOME` | Interest earned | INCOME | no |
| `INTEREST_IN_SUSPENSE` | Interest accrued but not recognised as income; may be the `INTEREST_IN_SUSPENSE` control account (ADR 0070 N1) | ASSET, LIABILITY | yes |
| `FEES` | Fee and commission income | INCOME | no |
| `FEES_RECEIVABLE` | Fees charged and not yet received | ASSET | yes |
| `PENALTY_INCOME` | Penalties for late payment | INCOME | no |
| `MEMBER_DEPOSITS` | Non-withdrawable (BOSA) deposits owed to members; the `MEMBER_DEPOSITS` control account (ADR 0068 N2) | LIABILITY | yes |
| `SAVINGS_DEPOSITS` | Withdrawable savings and term deposits (FOSA) owed to members; the `SAVINGS_DEPOSITS` control account (ADR 0068 N2) | LIABILITY | yes |
| `SHARE_CAPITAL` | Members' share capital | EQUITY, LIABILITY | yes |
| `INTEREST_EXPENSE` | Interest payable on deposits, as a cost | EXPENSE | no |
| `INTEREST_PAYABLE` | Interest accrued to depositors and not yet paid | LIABILITY | yes |
| `TAX_PAYABLE` | Tax withheld or charged and owed to the authority | LIABILITY | no |
| `LOSS_ALLOWANCE` | Credit loss allowance (contra asset); may be the `LOAN_LOSS_PROVISION` control account (ADR 0070 N1) | ASSET, LIABILITY | yes |
| `IMPAIRMENT_EXPENSE` | Charge or release of the loss allowance | EXPENSE | no |
| `RECOVERY_INCOME` | Recoveries on balances already written off | INCOME | no |
| `CLEARING` | Items in transit between two steps of one process; may be the account designated `RECEIPTS_CLEARING`, which a receipt requires (#573) | ASSET, LIABILITY | no |
| `DIVIDEND_RESERVE` | Surplus an appropriation has set aside for dividends (ADR 0064) | EQUITY | no |
| `DEPOSIT_INTEREST_RESERVE` | Surplus an appropriation has set aside for the interest of BOSA deposits (ADR 0068 N6) | EQUITY | no |
| `UNCLAIMED_RESERVE` | Savings nobody claimed, kept by the society under its regulator's rule (ADR 0068 N10) | EQUITY | no |
| `MEMBER_PAYABLE` | What the society owes a member until it is paid out (ADR 0064) | LIABILITY | yes |
| `PAYOUTS_CLEARING` | Money a product released, until it is paid out; only the account designated `PAYOUTS_CLEARING` (ADR 0067) | ASSET, LIABILITY | no |
| `CASH_OVER_SHORT` | What was counted over or short in a till; only the account designated `CASH_OVER_SHORT` (ADR 0067) | INCOME, EXPENSE | no |
| `TRANSIT` | Money on its way between a vault, a bank and a mobile-money float (ADR 0067) | ASSET | no |
| `SUSPENSE` | Money that came and whose owner is not known; the `SUSPENSE` control account (ADR 0067) | LIABILITY | yes |
| `INSURANCE_PAYABLE` | Premiums taken from members for an insurer, until they are paid over (ADR 0069) | LIABILITY | no |

- `SHARE_CAPITAL` admits `LIABILITY`, because redeemable member shares may be a liability under
  IFRIC 2. The tenant's chart decides.
- No role is given to a designated account (`FX_*`, `RETAINED_EARNINGS`, `STATUTORY_RESERVE`,
  `INTER_BRANCH`). The engine, or its own service, finds those. The exception is a role that names a
  designation (`AccountRole.designation`, #572): it takes that designated account and no other. `CLEARING`
  takes an undesignated account or the receipts clearing one (`AccountRole.alsoDesignated`, #573).

### Entry types and designations (#519, #520, #524)

Two entry types are new in E1: `OPENING` (#520) and `APPROPRIATION` (#524). `CLOSING` and
`RETAINED_EARNINGS` have existed since `V58`.

| Entry type | Issue | Source module | Own authority (backdate, session) | Branch postable | `boundsFxRoundingLine` | `checksDeclaredRates` | Multi-branch | Currency | Generic reversal |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `OPENING` | #520 | `accounting` only | yes | required | yes | no | yes | any, declared rate | refused |
| `APPROPRIATION` | #524 | `accounting` only | no | not applicable (head office) | yes | no | no | functional only | refused |

`ACCRUAL` (`V130`, #592) came later and is a product module's: what a day that is over earned or
cost. It posts on its own authority at any branch, checks declared rates, and is reversed through
the module that posted it.

- `postsOnItsOwnAuthority` today also waives branch postability. It is split: a separate predicate
  waives branch postability, and it is true for `REVALUATION` and `CLOSING` only.
- `requireClosingFromAccounting` is extended to all three types that need `source_module =
  'accounting'`.
- Every exhaustive `when` (`PostingEngine.settleLegs`, `kindOf`, `LegConversionPolicy`,
  `DeclaredRatePolicy`) must answer for both new types. An ArchUnit rule keeps each posting service
  to one caller, as `YearEndCloseRuleTests` does.

The designations of E1 and the entry types each one admits:

| Designation | Issue | Shape CHECK | Service rules | Admits only |
| --- | --- | --- | --- | --- |
| `INTER_BRANCH` | #519 | class ASSET or LIABILITY, POSTABLE, not contra, not control, not `manual_posting_allowed`, not `is_monetary`, no `balance_watch` | functional currency; never deactivated (409 `accounting.inter_branch_account_in_use`) | the engine's derived line on `STANDARD` (`OPENING` joins it with #520), and `REVERSAL` |
| `STATUTORY_RESERVE` | #524 | class EQUITY, POSTABLE, not contra, not control, not `manual_posting_allowed` | functional currency; never deactivated (409 `accounting.statutory_reserve_account_in_use`) | `APPROPRIATION`, `OPENING`, `REVERSAL` |
| `RETAINED_EARNINGS` (existing, V58) | #524 restricts it | unchanged | unchanged | `CLOSING`, `APPROPRIATION`, `OPENING`, `REVERSAL` |
| `FX_REVALUATION` (existing, V54) | #520 adds `OPENING` | unchanged | unchanged | `REVALUATION`, `CLOSING`, `OPENING`, `REVERSAL` |
| `FX_REALISED` (existing, V57) | #520 adds `OPENING` | unchanged | the realised-FX proof leaves `OPENING` out | the engine's derived line, `CLOSING`, `OPENING`, `REVERSAL` |
| `RECEIPTS_CLEARING`, `PAYOUTS_CLEARING` | #568 (`V113`) | class ASSET or LIABILITY, POSTABLE, not contra, not control, not `manual_posting_allowed`, `balance_watch` `CLEARING` | functional currency; never deactivated (409 `accounting.receipts_clearing_account_in_use`, `accounting.payouts_clearing_account_in_use`) | every entry type |
| `CASH_OVER_SHORT` | #568 (`V113`) | class INCOME or EXPENSE, POSTABLE, not contra, not control, not `manual_posting_allowed` | functional currency; never deactivated (409 `accounting.cash_over_short_account_in_use`) | every entry type |

- One live holder per tenant comes from `uq_gl_account_designation` (`V48`).
- The restriction is applied by `GlAccountPostingPolicy.requireAdmitsEntryType`. Refusals are 422
  `accounting.inter_branch_account_restricted`, `accounting.statutory_reserve_account_restricted`
  and `accounting.retained_earnings_account_restricted`. Manual-journal and rule submission and
  approval refuse them too.
- `is_monetary` defaults to true for ASSET and LIABILITY. The chart service sets it to false for
  `INTER_BRANCH`. `chk_gl_account_monetary_class` (`V54`) already forces it false for equity.

### Permissions (#518, #519, #520, #523, #524)

Module `accounting`, scope `TENANT`, in the block `41000000-…`. `…050` is the last code; the
migrations named by the Issue column (`V69`, `V70`, `V71`, `V73`, `V74`) seed them.

| Id | Code | Kind | Risk | Requires | Operator | Approver | Issue |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `41000000-0000-0000-0000-000000000038` | `account_mapping.view` | VIEW | LOW | none | yes | yes | #518 |
| `41000000-0000-0000-0000-000000000039` | `account_mapping.propose` | MUTATION | MEDIUM | `account_mapping.view`, `gl_account.view` | yes | no | #518 |
| `41000000-0000-0000-0000-000000000040` | `account_mapping.approve` | MUTATION | HIGH | `account_mapping.view`, `gl_account.view` | no | yes | #518 |
| `41000000-0000-0000-0000-000000000041` | `journal.post_inter_branch` | MUTATION | MEDIUM | `journal.view` | no | no | #519 |
| `41000000-0000-0000-0000-000000000042` | `opening_balance.approve` | MUTATION | HIGH | `opening_balance.view`, `journal.view` | no | yes | #520 |
| `41000000-0000-0000-0000-000000000043` | `opening_balance.prepare` | MUTATION | MEDIUM | `opening_balance.view`, `gl_account.view` | yes | no | #520 |
| `41000000-0000-0000-0000-000000000044` | `opening_balance.reverse` | MUTATION | HIGH, break-glass | `opening_balance.view`, `journal.view` | no | no | #520 |
| `41000000-0000-0000-0000-000000000045` | `opening_balance.view` | VIEW | LOW | none | yes | yes | #520 |
| `41000000-0000-0000-0000-000000000046` | `chart_template.adopt` | MUTATION | MEDIUM | `gl_account.view` | yes | no | #523 |
| `41000000-0000-0000-0000-000000000047` | `chart_template.approve` | MUTATION | HIGH | `gl_account.view` | no | yes | #523 |
| `41000000-0000-0000-0000-000000000048` | `appropriation.view` | VIEW | LOW | none | yes | yes | #524 |
| `41000000-0000-0000-0000-000000000049` | `appropriation.prepare` | MUTATION | MEDIUM | `appropriation.view`, `gl_account.view` | yes | no | #524 |
| `41000000-0000-0000-0000-000000000050` | `appropriation.approve` | MUTATION | HIGH | `appropriation.view`, `journal.view` | no | yes | #524 |

- "Operator" and "Approver" are the seeded `ACCOUNTING_OPERATOR` and `ACCOUNTING_APPROVER`. The
  migration grants them to existing tenants' system roles, as `V53` does, and the codes are added to
  `OrganisationBootstrapDefaults`.
- Every code goes to `PLATFORM_SUPER_ADMIN`, every seeded `TENANT_ADMIN` and the bootstrap
  `local-admin` (`V23`'s rule). `journal.post_inter_branch` goes to no default bundle except the
  administrators. The product epics give it to their teller roles.
- `opening_balance.reverse` joins `AccountingPermissions.BREAK_GLASS`.
- Each HIGH code needs an audit call site in the same change
  (`HighRiskOperationAuditCoverageTests`).
- #521, #522, #525 and #526 add no permission. Classification uses `gl_account.view` and
  `gl_account.update`. Statements use `accounting_report.view`. Platform reads of lines and
  templates use `regulatory_pack.view`.

### `gl_account_mapping_set` (#518, new, built in V69)

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id` | `UUID` | no | primary key, `DEFAULT uuidv7()` |
| `guid` | `UUID` | no | unique, `DEFAULT uuidv7()` |
| `organisation_id` | `UUID` | no | tenant foreign key |
| `code` | `TEXT` | no | 1 to 64 characters, `^[A-Z0-9][A-Z0-9_.-]*$` |
| `name` | `TEXT` | no | 1 to 200 characters |
| `description` | `TEXT` | yes | |
| `status` | `TEXT` | no | `DRAFT`, `PENDING_APPROVAL`, `APPROVED`, `RETIRED`, `CANCELLED` |
| lifecycle columns | | | as defined above |
| `retired_by`, `retired_at` | `UUID`, `TIMESTAMPTZ` | yes | set on `RETIRED` |

- **Keys:** `UNIQUE (organisation_id, id)`. A partial unique index on `(organisation_id, code)`
  `WHERE status <> 'CANCELLED'`.
- **CHECKs:** `status` in the five values. An approved or retired set has a submitter and a decider,
  and the decider is a second person.
- **Privileges:** `SELECT, INSERT`. A column-level `UPDATE` on the lifecycle columns, `retired_by`,
  `retired_at`, `name` and `description`.
- **Transition log:** `gl_account_mapping_set_transition_log`, in `V8`'s log shape,
  `SELECT, INSERT`.

**As built (V69).** The code pattern is `^[A-Z0-9][A-Z0-9_.-]{0,63}$`, so it is at most 64
characters. The name is 1 to 200 characters and not only spaces; the description is at most 1000.
The CHECKs are `chk_gl_account_mapping_set_{code,name,description,status,submission,decision,
second_actor,retirement,reason,version}`, and the code is unique among the live (not `CANCELLED`)
sets of a tenant (`uq_gl_account_mapping_set_code`). The column grant is `UPDATE (name,
description, status, status_reason, submitted_by, submitted_at, decided_by, decided_at,
retired_by, retired_at, updated_at, updated_by, row_version)`; `code` and `created_by` cannot be
rewritten.

### `gl_account_mapping` (#518, new, built in V69)

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | as above |
| `organisation_id` | `UUID` | no | tenant foreign key |
| `mapping_set_id` | `UUID` | no | foreign key to `gl_account_mapping_set`, tenant-composite |
| `account_role` | `TEXT` | no | the catalogue above |
| `gl_account_id` | `UUID` | no | foreign key to `gl_account`, tenant-composite |
| audit and `row_version` columns | | | as the conventions |

- **Keys:** `UNIQUE (mapping_set_id, account_role)`. Index `(organisation_id, gl_account_id)`.
- **CHECK:** the role pattern `^[A-Z][A-Z0-9_]{1,63}$`. The constraint name is set by #518.
- **Privileges:** `SELECT, INSERT, DELETE`, with no `UPDATE`. An amendment of a draft replaces its
  lines. The database does not stop a delete under an approved set. Only the service does, under
  the set's row lock.

**As built (V69).** `uq_gl_account_mapping_set_role` is the one-account-per-role key,
`fk_gl_account_mapping_set` and `fk_gl_account_mapping_account` are tenant-composite, and
`chk_gl_account_mapping_role` is the pattern above. The indexes are `idx_gl_account_mapping_set`
and `idx_gl_account_mapping_account`.

**Rulings of the #518 build (ADR 0061, dated 2026-12-22).** Each is recorded in ADR 0061 too.

- **R1.** The role catalogue is the closed enum `AccountRole`; an unknown role is a 400 and
  cannot be stored.
- **R2.** A set is checked against the approved rule versions that still govern today or later,
  not every version ever approved.
- **R3.** A named set must be `APPROVED` even when the resolved rule has no role leg.
- **R4.** A rule with role legs, dry-run or previewed with no set, reports
  `accounting.mapping_set_required`.
- **R5.** No extra lock serialises set approval with rule approval; `SERIALIZABLE` and
  `GlAccountStore.lockForPosting` order it with account deactivation.
- **R6.** `AccountMappingSets.requireCovers` runs the real rule selection for each event code.
- **R7.** A named set must exist before the claim (and in a dry run); `APPROVED` is checked in
  rule resolution, which a replay never reaches.
- **R8.** Retiring needs a reason, `account_mapping.approve` and a person other than the
  approver; cancelling needs a reason, and the author or an approver may cancel.

### `posting_rule_leg` (#518, changed, built in V69)

- `account_role TEXT NULL` is added. `gl_account_id` loses its `NOT NULL`.
- `chk_posting_rule_leg_resolution` is replaced:

  ```sql
  CHECK ((account_resolution = 'FIXED_ACCOUNT' AND gl_account_id IS NOT NULL
          AND account_role IS NULL)
      OR (account_resolution = 'ROLE' AND gl_account_id IS NULL
          AND account_role IS NOT NULL AND NOT is_rounding))
  ```

- A role CHECK on `account_role` is added, as the catalogue's pattern. Its name is set by #518.
- No new grant.

**As built (V69).** The CHECK is `chk_posting_rule_leg_resolution` as above, with
`chk_posting_rule_leg_role` for the pattern. `gl_account_id` is nullable, and the `FIXED_ACCOUNT`
branch requires it.

**Deploy (ADR 0061):** an instance older than the release that ships `V69` cannot read a `ROLE`
leg. Approve no role rule until the rollout is complete.

### `posting_request` (#518, changed, built in V69)

- `gl_account_mapping_set_id UUID NULL` is added, with a tenant-composite foreign key. The key is
  added `NOT VALID`, then validated.
- It is written in the claim `INSERT`, and has no new `UPDATE` grant.

**As built (V69).** The foreign key is `fk_posting_request_mapping_set`, added `NOT VALID` and then
validated. The partial index is `idx_posting_request_mapping_set`, on the rows that name a set.

### `journal_entry` (#519, changed)

- The unique key `uq_journal_entry_posting_request` (`V7`) is replaced by
  `uq_journal_entry_posting_request_branch`, on `(organisation_id, posting_request_id, branch_key)`.
  It is built `CONCURRENTLY` in a non-transactional migration, with a `.sql.conf` and an
  invalid-index guard (the `V25` convention), then swapped in one statement.
- No new column. `branch_key` (`V40`) is already stored and not null.
- #519 does not change `chk_journal_entry_type`.
- A posting across branches needs a leg of its own in the origin, and a rounding leg does not count
  toward it: a posting whose facts are all in a counterpart branch is refused
  `accounting.inter_branch_origin_required` (review of #519, M9; ADR 0061 B2).
- A version preview names no origin and applies no origin refusal (ADR 0061 R7). A rule may flag
  one account once per fact, so two branches can settle it (R8); the posting refuses two
  settlement lines for one account and branch.

**As built (V70).** The key is `uq_journal_entry_posting_request_branch`, a unique constraint over
`(organisation_id, posting_request_id, branch_key)`, made `USING INDEX` on the concurrent build of
the same name. The old `uq_journal_entry_posting_request` is dropped in the same statement. One
request writes at most one journal per branch; the head office is one branch (the all-zero
`branch_key`). `V40`'s agreement key and `V46`'s commit check are unchanged. A `V70` run that fails
part-way is re-run: each step is re-runnable, and an `INVALID` index of the name is refused, with
the operator step named in the error.

### `gl_account` designation (#519 and #524, changed)

- #519 rebuilds `chk_gl_account_designation` to add `INTER_BRANCH`. `V74` (#524) rebuilt it again to
  add `STATUTORY_RESERVE`. Both keep the values `V58` left (`FX_ROUNDING`, `FX_REVALUATION`,
  `FX_REALISED`, `RETAINED_EARNINGS`). Each rebuild lists every value on `main` at that time.
- Each new value has a shape CHECK, as in the designation table above. The names are set by the
  migration that adds them, in the pattern of `V54`.

**As built (V70).** `INTER_BRANCH` joins the CHECK with `chk_gl_account_designation_inter_branch`
(the shape in the table above, plus `NOT is_monetary` and `balance_watch IS NULL`). The chart
defaults `is_monetary` to `false` for it, and an explicit `true` is refused by the shape rule
(422 `accounting.gl_account_designation_invalid`). Deploy: create the tenant's `INTER_BRANCH`
account only after every instance runs this release; an older instance cannot read the designation.

### `opening_balance_batch` (#520, as built in V71)

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid`, `organisation_id` | | no | as the conventions |
| `opening_date` | `DATE` | no | supplied by the maker; strictly before the current business date (A8), checked at submission and at approval |
| `description` | `TEXT` | yes | |
| `functional_currency_code` | `CHAR(3)` | no | |
| `status` | `TEXT` | no | `DRAFT`, `PENDING_APPROVAL`, `POSTED`, `CANCELLED`, `REVERSED` |
| `posting_request_id` | `UUID` | yes | foreign key to `posting_request`; set on `POSTED` and `REVERSED` |
| lifecycle columns | | | as defined above |
| `reversed_by`, `reversed_at` | `UUID`, `TIMESTAMPTZ` | yes | set on `REVERSED` |
| `reversal_posting_request_id` | `UUID` | yes | foreign key to `posting_request`; set on `REVERSED` |

- **Totals:** none are stored. They are computed from the lines, so they cannot disagree.
- **CHECKs:** `POSTED` or `REVERSED` exactly when `posting_request_id` is set. `REVERSED` exactly
  when the reversal fields are set. A `POSTED` or `REVERSED` batch's decider is neither its creator
  nor its submitter, and the reverser is not the decider. A submission is recorded whole
  (`submitted_by` and `submitted_at` together) and is set for `PENDING_APPROVAL`, `POSTED` and
  `REVERSED`.
- **Keys:** a partial unique index on `(organisation_id)` `WHERE status IN ('DRAFT',
  'PENDING_APPROVAL', 'POSTED')`. One batch is open or posted per tenant.
- **Privileges:** `SELECT, INSERT`. A column-level `UPDATE` on `status`, `status_reason`,
  `submitted_by`, `submitted_at`, `decided_by`, `decided_at`, `opening_date`, `description`,
  `posting_request_id`, `reversed_by`, `reversed_at`, `reversal_posting_request_id`, `updated_at`,
  `updated_by` and `row_version`. Nothing is deleted, and `organisation_id`, `id`, `guid`, the
  creator and the functional currency are never rewritten.
- **Transition log:** `opening_balance_batch_transition_log`, in `V10`'s shape, `SELECT, INSERT`.

### `opening_balance_line` (#520, as built in V71)

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid`, `organisation_id` | | no | as the conventions |
| `batch_id` | `UUID` | no | foreign key to `opening_balance_batch` |
| `line_number` | `INTEGER` | no | greater than 0 |
| `branch_id` | `UUID` | yes | null is head office |
| `gl_account_id` | `UUID` | no | |
| `currency_code` | `CHAR(3)` | no | |
| `direction` | `TEXT` | no | debit or credit |
| `amount` | `NUMERIC(23, 6)` | no | greater than 0 |
| `exchange_rate` | `NUMERIC(20, 10)` | no | greater than 0 |
| `functional_amount` | `NUMERIC(23, 6)` | no | greater than 0 |
| `subledger_item_count` | `INTEGER` | yes | greater than 0 when set |

- **Keys:** a foreign key `(organisation_id, gl_account_id, currency_code)` to
  `uq_gl_account_currency_key` (`V48`). `UNIQUE (batch_id, line_number)`. `UNIQUE NULLS NOT DISTINCT
  (batch_id, branch_id, gl_account_id)` (`uq_opening_balance_line_account`), so there is one line
  per account and branch, head office included. A composite foreign key pins the branch to the
  tenant, and an index `idx_opening_balance_line_account` serves the account's lookups.
- **Privileges:** `SELECT, INSERT, DELETE`. A draft's lines are replaced, so a delete is needed.

### `journal_entry` for `OPENING` (#520) and `APPROPRIATION` (#524)

`main` admits `STANDARD`, `MANUAL`, `REVERSAL`, `REVALUATION` and `CLOSING`. V71 (#520, as built)
rebuilds `chk_journal_entry_type` to add `OPENING`, `NOT VALID` and then validated in the same
transaction. `V74` (#524) rebuilt it again to add `APPROPRIATION`. Each
rebuild is `NOT VALID`, then validated, and lists every value on `main` at that time. No column is
added.

### `reporting_line` (#521, new, global)

Built in `V72`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | as the conventions |
| `pack_id` | `UUID` | no | foreign key to `regulatory_pack` (`V59`) |
| `scheme` | `TEXT` | no | `CASH_FLOW`, `EQUITY_COMPONENT` or `RETURN_LINE` |
| `statement_code` | `TEXT` | no | a return form for `RETURN_LINE`; equal to the scheme otherwise |
| `section` | `TEXT` | yes | `CASH`, `OPERATING`, `INVESTING` or `FINANCING`, only for `CASH_FLOW` |
| `line_code` | `TEXT` | no | |
| `parent_line_id` | `UUID` | yes | self foreign key, see keys |
| `sign` | `SMALLINT` | no | 1 or -1 |
| `sort_order` | `INTEGER` | no | |
| `labels` | `JSONB` | no | an object, one label per pack language |
| `effective_from` | `DATE` | no | |
| `effective_to` | `DATE` | yes | |

- **CHECKs:** `scheme` in the three values. `section` is not null exactly for `CASH_FLOW`, and then
  it is one of the four values. `statement_code = scheme` unless `scheme = 'RETURN_LINE'`. `labels`
  is a JSON object, not empty, with string values only. The window is valid. Labels in every pack language are a test over
  the seeded rows, not a CHECK.
- **Keys:** `UNIQUE (id, scheme, statement_code)`, which the classification key uses, and
  `UNIQUE (id, pack_id, scheme, statement_code)`, which the parent foreign key
  `(parent_line_id, pack_id, scheme, statement_code)` uses, so a parent is of the same pack. An exclusion constraint on
  `(pack_id, scheme, statement_code, line_code)` with overlapping date ranges, using
  `extensions.gist_uuid_ops` and the text operator class from schema `extensions`, as `V59` does.
- **Privileges:** `SELECT` only.
- **As built (`V72`, #521):** as above, with the audit columns and `row_version`.
- **A replaced line** (ADR 0061, "Reporting lines after #521"): the replacement is the row with
  the same `(pack_id, scheme, statement_code, line_code)`. A classification keeps its stored id
  and is resolved at read time to the row of that code in force on the business date; with none,
  the account is unclassified. A migration that changes or merges line codes must repoint the
  classifications itself, with change rows.

The cash flow and changes in equity (#526) do not use `sign`: they present inflows and equity as
positive from the ledger's direction, and take their section from `section`.

### `gl_account_classification` (#521, new)

Built in `V72`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | as the conventions |
| `organisation_id` | `UUID` | no | tenant foreign key |
| `gl_account_id` | `UUID` | no | tenant-composite foreign key to `gl_account` |
| `scheme` | `TEXT` | no | as `reporting_line.scheme` |
| `statement_code` | `TEXT` | no | as `reporting_line.statement_code` |
| `reporting_line_id` | `UUID` | no | foreign key `(reporting_line_id, scheme, statement_code)` to `reporting_line` |

- **Keys:** `UNIQUE (organisation_id, gl_account_id, scheme, statement_code)`. One current row per
  account, scheme and return form. There are no effective dates (ADR 0061 B6).
- **Applicability:** `CASH_FLOW` to ASSET, LIABILITY and EQUITY; `EQUITY_COMPONENT` to EQUITY;
  `RETURN_LINE` to all five classes. Only `POSTABLE` accounts. The service enforces this, not a
  CHECK.
- **Privileges:** `SELECT, INSERT, DELETE`, and a column-level `UPDATE` on `reporting_line_id`,
  `updated_at`, `updated_by` and `row_version`. Every write is recorded through
  `ConfigurationChangeRecorder`.
- **As built (`V72`, #521):** as above, with the audit columns and `row_version`. The entity of a
  change row is the account (`GL_ACCOUNT`), the column `<scheme>.<statement_code>` and the value
  the line id.

### `chart_template` (#523, new, global)

Built in `V73`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | as the conventions |
| `pack_id` | `UUID` | no | foreign key to `regulatory_pack` |
| `code` | `TEXT` | no | |
| `version_number` | `INTEGER` | no | greater than 0 |
| `name` | `TEXT` | no | |
| `status` | `TEXT` | no | `ACTIVE` or `RETIRED` |
| `effective_from` | `DATE` | no | |

- **Keys:** `UNIQUE (pack_id, code, version_number)`. A partial unique index on `(pack_id, code)`
  `WHERE status = 'ACTIVE'`.
- **Privileges:** `SELECT` only.

### `chart_template_account` (#523, new, global)

Built in `V73`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | as the conventions |
| `chart_template_id` | `UUID` | no | foreign key to `chart_template` |
| `account_code` | `TEXT` | no | |
| `parent_code` | `TEXT` | yes | |
| `account_class` | `TEXT` | no | the five classes |
| `account_usage` | `TEXT` | no | replaces the ERD's `is_postable` (ADR 0061 B8) |
| `is_contra_account` | `BOOLEAN` | no | |
| `manual_posting_allowed` | `BOOLEAN` | no | |
| `is_monetary` | `BOOLEAN` | no | |
| `control_subledger_kind` | `TEXT` | yes | |
| `designation` | `TEXT` | yes | |
| `balance_watch` | `TEXT` | yes | `SUSPENSE` or `CLEARING` |
| `names` | `JSONB` | no | one name per language |
| `classifications` | `JSONB` | no | default `{}`; scheme to statement code and line |
| `sort_order` | `INTEGER` | no | |

- **Keys:** `UNIQUE (chart_template_id, account_code)`. A foreign key `(chart_template_id,
  parent_code)` to it.
- **Privileges:** `SELECT` only.
- A test adopts every seeded template, which proves the shapes. The CHECKs of `gl_account` are not
  copied here.
- **`classifications` shape:** `scheme -> statement code -> line code`, for example
  `{"RETURN_LINE": {"FORM_A": "1.2"}}`. The line code is resolved to the line of the pack in force
  on the tenant's business date when the adoption is approved; a missing one refuses the approval.

### `chart_template_adoption` (#523, new)

Built in `V73`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid`, `organisation_id` | | no | as the conventions |
| `chart_template_id` | `UUID` | no | foreign key to `chart_template` |
| `language_code` | `TEXT` | no | one of the pack's languages |
| `account_count` | `INTEGER` | yes | set on approval; at most 500 |
| `status` | `TEXT` | no | `PENDING_APPROVAL`, `APPROVED`, `REJECTED` or `WITHDRAWN` |
| lifecycle columns | | | as defined above |

- **Keys:** a partial unique index on `(organisation_id)` `WHERE status IN ('PENDING_APPROVAL',
  'APPROVED')`.
- **Precondition, in the service:** no `gl_account` other than `CANCELLED` exists for the tenant.
- **Privileges:** `SELECT, INSERT`. A column-level `UPDATE` on the lifecycle columns and on
  `account_count`.
- **Transition log:** `chart_template_adoption_transition_log`, in `V8`'s shape, `SELECT, INSERT`.
- **As built (`V73`, #523):** the four tables as above, with the audit columns and `row_version`.
  `submitted_by` and `submitted_at` are set when the request is inserted, since a request has no
  draft state. `V75` seeds the templates (#525). The adoption writes no `configuration_change` row
  of its own; the accounts and their classifications write theirs, as hand-made ones do.

### `surplus_appropriation` (#524, new)

Built in `V74`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid`, `organisation_id` | | no | as the conventions |
| `year_end_date` | `DATE` | no | the closed year's last day |
| `fiscal_year_id` | `UUID` | yes | foreign key to `accounting_fiscal_year`; required for `LEDGER` |
| `agm_date` | `DATE` | no | |
| `posting_date` | `DATE` | no | |
| `surplus_source` | `TEXT` | no | `LEDGER` or `DECLARED` |
| `net_surplus` | `NUMERIC(23, 6)` | no | may be zero or negative |
| `functional_currency_code` | `CHAR(3)` | no | |
| `minimum_percent` | `NUMERIC` | yes | set when posted; the type is fixed by #524; the percentage read on the posting date |
| `pack_version_id` | `UUID` | yes | foreign key to `regulatory_pack_version`; set when posted |
| `narrative` | `TEXT` | yes | free text, kept on the aggregate only, never in an audit row |
| `posting_request_id` | `UUID` | yes | foreign key to `posting_request`; set when posted |
| `status` | `TEXT` | no | `DRAFT`, `PENDING_APPROVAL`, `POSTED`, `CANCELLED` or `REVERSED` |
| lifecycle columns | | | as defined above |
| `reversed_by`, `reversed_at`, `reversal_posting_request_id` | | yes | as `opening_balance_batch` |

- **CHECKs:** `agm_date > year_end_date`. `posting_date >= agm_date`. `surplus_source = 'LEDGER'`
  implies `fiscal_year_id` is not null. `POSTED` or `REVERSED` exactly when `posting_request_id`,
  `pack_version_id` and `minimum_percent` are set. The decider is a second person.
- **Keys:** a partial unique index on `(organisation_id, year_end_date)` `WHERE status = 'POSTED'`.
  One posted appropriation per year.
- **Privileges:** `SELECT, INSERT`. A column-level `UPDATE` on everything a draft may change and on
  the lifecycle columns. Never `organisation_id` or the `created_*` columns.
- **Transition log:** `surplus_appropriation_transition_log`, in `V8`'s shape, `SELECT, INSERT`.

### `surplus_appropriation_line` (#524, new)

Built in `V74`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid`, `organisation_id` | | no | as the conventions |
| `appropriation_id` | `UUID` | no | foreign key to `surplus_appropriation` |
| `line_number` | `INTEGER` | no | |
| `kind` | `TEXT` | no | `STATUTORY_RESERVE`, `RESERVE_TRANSFER`, `DIVIDEND` (`V106`, #559) or `DEPOSIT_INTEREST` (`V131`, #593); at most one line of each of the last two |
| `gl_account_id` | `UUID` | no | tenant-composite foreign key to `gl_account` |
| `amount` | `NUMERIC(23, 6)` | no | greater than 0 |

- **Keys:** `UNIQUE (appropriation_id, line_number)`. A partial unique index on `(appropriation_id)`
  `WHERE kind = 'STATUTORY_RESERVE'`, so there is at most one such line. The service allows at most
  20 `RESERVE_TRANSFER` lines.
- **Privileges:** `SELECT, INSERT, DELETE`.

**As built (V74).** The three tables as above, with these specifics. `minimum_percent` is
`NUMERIC(7, 4)`, bounded 0 to 100. The lifecycle columns are `submitted_by`, `submitted_at`,
`decided_by`, `decided_at` and `status_reason`. CHECKs hold that the decider of a `POSTED` or
`REVERSED` row is neither creator nor submitter, and the reverser none of the three. The partial
unique index `uq_surplus_appropriation_posted` allows one `POSTED` row per tenant and year end.
The application role holds `SELECT, INSERT` and a column-level `UPDATE` on the mutable columns;
on lines `SELECT, INSERT, DELETE`; on the transition log `SELECT, INSERT`
(`NarrowedTablePrivileges`). `gl_account` gains the `STATUTORY_RESERVE` designation
(`chk_gl_account_designation_statutory_reserve`: postable, non-contra, non-control, non-manual
`EQUITY`) and `journal_entry.entry_type` admits `APPROPRIATION`.

### Not in E1's schema

- **No `posting_group` table and no `posting_group_id` column** (ADR 0061 A1). The posting
  request is the group.
- **No year table.** A year's closure stays derived from its periods (ADR 0059 decision 1).
- **No `opening_balance_batch` totals.** They are computed from the lines.
- **No migration for #522 or #526.** #525 is data only. #522 is built, with no migration: the
  check is application code (`StatutoryFiscalYearPolicy`) and adds no table or column.

### As built (#525): the seeded reporting lines and chart templates

`V75` is data only. It seeds 20 reporting lines and one template, `SACCO-GENERIC` version 1
("Generic SACCO chart (provisional)", `ACTIVE`, from 2026-01-01), for each of the four packs.
`ChartTemplateSeedDocumentationTests` holds the tables below to the seeded definition.

**`V126` (#587) replaced version 1 with version 2 and retired it.** Version 2 is version 1 with two
control accounts for members' money instead of one: `200901` / `2.1.1.1.01` becomes "Withdrawable
savings" (`SAVINGS_DEPOSITS`), and `200902` / `2.1.1.1.02`, "Non-withdrawable member deposits", is
added (`MEMBER_DEPOSITS`). Both codes are inferred. `ChartTemplateSeedV2` (test code) holds it. A
chart already adopted is not changed (`docs/operations/bosa-control-account.md`).

**Provenance.** The six-digit TCDC codes come from an UNOFFICIAL reference copy of Appendix 6 of
"A Risk Based Supervision Manual for SACCOS" (April 2022), with paraphrased labels. It is a list of
codes and is not a hierarchy. The hierarchy, the header codes, the classes and flags, and every
code marked "inferred" are ours. No official TCDC default chart was available. The Kenyan codes are
placeholders, not SASRA codes. All of it is provisional and will be corrected when official
documents arrive. The Kiswahili names and labels are unreviewed drafts: the owner decided that
they merge as drafts and are corrected later.

The five-level minimum and the default chart come from TCDC, "Guidelines on Acquisition or
Developing a Core SACCOS System in Tanzania" (31 October 2024), section 4(i).

**How the rows were shaped.**

- Header codes are dotted, and posting accounts sit at level 5 only, because `100000`, `200000` and
  `500000` are listed posting codes. Thirteen Tanzanian posting codes are inferred.
- The list assigns `101008` twice. It is leasehold improvements here, and the revaluation is the
  inferred `101009`.
- One control account per kind is allowed, so loan principal (`100902`) and member savings
  (`200901`) are inferred control accounts. The listed maturity and type codes (`100010` to
  `100012`, `200016` to `200019`) are seeded beside them and are not what a product posts to. **A balance therefore sits on an inferred code**: a report by listed code needs
  a split from the sub-ledger. The owner decided for one inferred control account each.
- **Opening balances must not be put on `100010` to `100012`, `200016` to `200019` or `300006`.**
  A balance there is counted twice once products post to the control account (`100902`, `200901`,
  `300005`). Nothing in code refuses it. These eight accounts allow manual journals (owner
  decision), so a mistaken opening balance can be moved off them. A manual journal cannot post to a
  control account, so it moves the balance elsewhere, not onto the control account. No Kenyan
  account is in this position: its chart has no listed account beside a control.
- `100000` is vault cash only; teller cash is on the control account `100901`.
- `100001` carries `INTER_BRANCH`, so inter-branch balances in both directions net on it alone.
  `200023` (internal payables) is an ordinary account that the engine never uses for them.
- The list has no ordinary reserve. `300901` (other reserves) and `300902` (share transfer fund) are
  inferred; GN 675 of 2019 reg 22(2)(c) names the share transfer fund beside the statutory reserve
  fund. `500901` (income tax expense) is inferred too.
- Investments are not cash, whatever their maturity (owner decision): `102003` and `102005`,
  maturing within 30 days, are on the `INVESTMENTS` cash-flow line like the longer ones.
- **The monetary flags are unverified.** They are our reading of each account's nature, not taken
  from an instrument or an accounting standard.
- **Kenyan form items with no account:** derivatives (LN 82 Form 2G item 3.5 and Form 2H item 3.6),
  proposed dividends (2G 12.4, Form 6 item 14.4) and adjustments to equity (2G 12.5, Form 6 item
  14.5). A tenant that needs one adds it.
- **Deposit-taking deposits are collapsed.** LN 95 Form 6 shows savings (7), short-term (8) and
  non-withdrawable deposits (9) separately; the chart has one control account, `2.1.1.1.01`, so
  that split comes from the sub-ledger.
- Retained earnings is closed to manual journals and posting rules (#524), so its account allows no
  manual posting; neither does the statutory reserve.
- Both Tanzanian classes share one chart, and so do both Kenyan ones: nothing read tells them
  apart.

**Reporting lines.** Every line has `sign` 1, `sort_order` as "#", no parent and no end; the
`statement_code` is the scheme. `reporting_line` has no citation column, so the citations are here
and in the migration header. "(caption)" means that the caption is taken from that item, and the
cash-flow line and its section are inferred: none of the instruments read prescribes cash-flow
lines. A cell with no "(caption)" and no "inferred" is a component that the instrument names. The
duty to produce the statements is in GN 675 of 2019 reg 5(3)(b)(vi) (projected statements,
category B licence applications only), LN 82 of 2020 reg 56(2)(e) and (f), LN 95 of 2010 as made
reg 55(2)(e) and (f) (its 2022 revision was not checked) and section B of the TCDC core-system
guidelines. The operating, investing and financing sections follow IAS 7 from general knowledge;
**IAS 7 and IAS 1 were not read (UNVERIFIED)**.

| # | Scheme | Section | Line code | Label (en) | Label (sw, TZ only) | TZ packs | KE-SASRA-NWDT | KE-SASRA-DT |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 10 | CASH_FLOW | CASH | `CASH_EQUIVALENTS` | Cash and cash equivalents | Fedha taslimu na mali zinazolingana nazo | inferred | LN 82 Form 2G item 1 (caption) | LN 95 Form 6 item 1 (caption) |
| 20 | CASH_FLOW | OPERATING | `DEPRECIATION` | Depreciation and amortisation | Uchakavu na upunguzaji wa thamani | inferred | LN 82 Form 2F item 7.4 (caption) | LN 95 Form 7 item 7.4 (caption) |
| 30 | CASH_FLOW | OPERATING | `IMPAIRMENT` | Impairment allowances and suspended interest | Matengo ya upungufu wa thamani na riba iliyositishwa | inferred | LN 82 Form 2G item 4.2; reg 40(7) (caption) | LN 95 Form 6 item 4.2; reg 42(1) (caption) |
| 40 | CASH_FLOW | OPERATING | `LOANS_TO_MEMBERS` | Change in loans to members | Mabadiliko ya mikopo kwa wanachama | inferred | LN 82 Form 2G item 4.1 (caption) | LN 95 Form 6 item 4.1 (caption) |
| 50 | CASH_FLOW | OPERATING | `MEMBER_DEPOSITS` | Change in members' savings and deposits | Mabadiliko ya akiba na amana za wanachama | inferred | LN 82 Form 2G item 7 (caption) | LN 95 Form 6 items 7-9 (caption) |
| 60 | CASH_FLOW | OPERATING | `OTHER_ASSETS` | Change in receivables and other assets | Mabadiliko ya wadaiwa na mali nyingine | inferred | LN 82 Form 2G items 2, 5, 6.5 (caption) | LN 95 Form 6 items 2, 5, 6.5 (caption) |
| 70 | CASH_FLOW | OPERATING | `OTHER_LIABILITIES` | Change in payables and other liabilities | Mabadiliko ya wadai na dhima nyingine | inferred | LN 82 Form 2G item 8 (caption) | LN 95 Form 6 item 10 (caption) |
| 80 | CASH_FLOW | OPERATING | `INTER_BRANCH` | Inter-branch balances | Salio baina ya matawi | inferred (engine need) | inferred (engine need) | inferred (engine need) |
| 90 | CASH_FLOW | INVESTING | `INVESTMENTS` | Investments | Uwekezaji | inferred | LN 82 Form 2G item 3 (caption) | LN 95 Form 6 item 3 (caption) |
| 100 | CASH_FLOW | INVESTING | `PROPERTY_EQUIPMENT` | Property and equipment | Mali za kudumu | inferred | LN 82 Form 2G item 6 (caption) | LN 95 Form 6 item 6 (caption) |
| 110 | CASH_FLOW | FINANCING | `BORROWINGS` | External borrowing | Mikopo kutoka nje | inferred | LN 82 Form 2G item 8.6 (caption) | LN 95 Form 6 item 10.6 (caption) |
| 120 | CASH_FLOW | FINANCING | `SHARE_CAPITAL` | Share capital | Mtaji wa hisa | GN 675 reg 3 "core capital" (fully paid up membership shares) (caption) | LN 82 Form 2G item 9 (caption) | LN 95 Form 6 item 11 (caption) |
| 130 | CASH_FLOW | FINANCING | `GRANTS_OTHER_CAPITAL` | Grants and other capital | Ruzuku na mtaji mwingine | GN 675 reg 3 (capital grants and donations) (caption) | LN 82 Form 2G item 10 (caption) | LN 95 Form 6 item 12 (caption) |
| 140 | CASH_FLOW | FINANCING | `RESERVES_RETAINED` | Distributions and reserve movements | Mgawanyo wa ziada na mabadiliko ya matengo | GN 675 reg 3 (statutory reserve fund, retained earnings) (caption) | LN 82 Form 2G items 11, 12 (caption) | LN 95 Form 6 items 13, 14 (caption) |
| 150 | EQUITY_COMPONENT | - | `SHARE_CAPITAL` | Share capital | Mtaji wa hisa | GN 675 reg 3 "core capital" (fully paid up membership shares) | LN 82 Form 2G item 9 | LN 95 Form 6 item 11 |
| 160 | EQUITY_COMPONENT | - | `GRANTS_DONATIONS` | Grants and donations | Ruzuku na misaada | GN 675 reg 3 (capital grants and donations) | LN 82 Form 2G item 10 | LN 95 Form 6 item 12 |
| 170 | EQUITY_COMPONENT | - | `STATUTORY_RESERVE` | Statutory reserve | Tengo la kisheria | GN 675 reg 3 and reg 22(2)(b) (statutory reserve fund) | LN 82 Form 2G item 12.1 | LN 95 Form 6 item 14.1 |
| 180 | EQUITY_COMPONENT | - | `REVALUATION_RESERVE` | Revaluation reserve | Tengo la uthamini upya | inferred; label from unofficial list, code 300008 | LN 82 Form 2G item 12.3 | LN 95 Form 6 item 14.3 |
| 190 | EQUITY_COMPONENT | - | `OTHER_RESERVES` | Other capital and reserves | Mtaji na matengo mengine | inferred; code 300009 of the unofficial list | LN 82 Form 2G item 12.2 | LN 95 Form 6 item 14.2 |
| 200 | EQUITY_COMPONENT | - | `RETAINED_EARNINGS` | Retained earnings | Malimbikizo ya faida | GN 675 reg 3 (retained earnings) | LN 82 Form 2G item 11 | LN 95 Form 6 item 13 |

**Tanzanian chart** (`TZ-TCDC-TIER3A` and `TZ-TCDC-TIER3B`): 94 headers and 96 posting accounts.
"TCDC list" is a code of the unofficial reference; "Manual" is `manual_posting_allowed`.

| Code | Lvl | Parent | Name (en) | Name (sw) | Class | Type | Contra | Manual | Monetary | Control / designation / watch | CASH_FLOW | EQUITY_COMPONENT | Source |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `1` | 1 | - | Assets | Mali | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1` | 2 | `1` | Cash and balances | Fedha taslimu na salio | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1.1` | 3 | `1.1` | Cash | Fedha taslimu | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1.1.1` | 4 | `1.1.1` | Cash on hand | Fedha taslimu mkononi | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100000` | 5 | `1.1.1.1` | Physical cash (vault) | Fedha taslimu kasikini | ASSET | POSTABLE | no | yes | yes |  | CASH_EQUIVALENTS |  | TCDC list |
| `100901` | 5 | `1.1.1.1` | Cash held by tellers | Fedha taslimu kwa watunza fedha | ASSET | POSTABLE | no | no | yes | control `TELLER_CASH` | CASH_EQUIVALENTS |  | inferred |
| `1.1.2` | 3 | `1.1` | Balances held outside the society | Salio lililo nje ya chama | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1.2.1` | 4 | `1.1.2` | Bank balances | Salio benki | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100007` | 5 | `1.1.2.1` | Current bank balances | Salio la akaunti za hundi benki | ASSET | POSTABLE | no | yes | yes |  | CASH_EQUIVALENTS |  | TCDC list |
| `100014` | 5 | `1.1.2.1` | Non-interest-earning institutional deposits | Amana zisizo na riba katika taasisi | ASSET | POSTABLE | no | yes | yes |  | CASH_EQUIVALENTS |  | TCDC list |
| `1.1.2.2` | 4 | `1.1.2` | Mobile and agent balances | Salio la simu na mawakala | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100008` | 5 | `1.1.2.2` | Mobile wallet balances | Salio la pochi za simu | ASSET | POSTABLE | no | yes | yes |  | CASH_EQUIVALENTS |  | TCDC list |
| `100015` | 5 | `1.1.2.2` | Agent banking balances | Salio la uwakala wa benki | ASSET | POSTABLE | no | yes | yes |  | CASH_EQUIVALENTS |  | TCDC list |
| `1.2` | 2 | `1` | Loans to members | Mikopo kwa wanachama | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.2.1` | 3 | `1.2` | Loan portfolio | Jalada la mikopo | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.2.1.1` | 4 | `1.2.1` | Loan principal | Mtaji wa mikopo | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100902` | 5 | `1.2.1.1` | Member loan principal (control) | Mtaji wa mikopo ya wanachama (udhibiti) | ASSET | POSTABLE | no | no | yes | control `LOAN_PRINCIPAL` | LOANS_TO_MEMBERS |  | inferred |
| `100010` | 5 | `1.2.1.1` | Short-term lending (up to one year) | Mikopo ya muda mfupi (hadi mwaka mmoja) | ASSET | POSTABLE | no | yes | yes |  | LOANS_TO_MEMBERS |  | TCDC list |
| `100011` | 5 | `1.2.1.1` | Medium-term lending (between one and three years) | Mikopo ya muda wa kati (kati ya mwaka mmoja na mitatu) | ASSET | POSTABLE | no | yes | yes |  | LOANS_TO_MEMBERS |  | TCDC list |
| `100012` | 5 | `1.2.1.1` | Long-term lending (over three years) | Mikopo ya muda mrefu (zaidi ya miaka mitatu) | ASSET | POSTABLE | no | yes | yes |  | LOANS_TO_MEMBERS |  | TCDC list |
| `100013` | 5 | `1.2.1.1` | Loan participation exposures | Ushiriki katika mikopo ya pamoja | ASSET | POSTABLE | no | yes | yes |  | LOANS_TO_MEMBERS |  | TCDC list |
| `1.2.1.2` | 4 | `1.2.1` | Loan allowances and suspended interest | Tengo la mikopo na riba iliyositishwa | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100003` | 5 | `1.2.1.2` | Allowance for impaired loans | Tengo la mikopo chechefu | ASSET | POSTABLE | **yes** | yes | yes |  | IMPAIRMENT |  | TCDC list |
| `100903` | 5 | `1.2.1.2` | Loan interest in suspense | Riba ya mikopo iliyositishwa | ASSET | POSTABLE | **yes** | yes | yes |  | IMPAIRMENT |  | inferred |
| `1.3` | 2 | `1` | Investments | Uwekezaji | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.1` | 3 | `1.3` | Financial investments | Uwekezaji wa kifedha | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.1.1` | 4 | `1.3.1` | Government securities | Dhamana za Serikali | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `102003` | 5 | `1.3.1.1` | Government securities maturing within 30 days | Dhamana za Serikali zinazoiva ndani ya siku 30 | ASSET | POSTABLE | no | yes | yes |  | INVESTMENTS |  | TCDC list |
| `102004` | 5 | `1.3.1.1` | Government securities maturing after 30 days | Dhamana za Serikali zinazoiva baada ya siku 30 | ASSET | POSTABLE | no | yes | yes |  | INVESTMENTS |  | TCDC list |
| `1.3.1.2` | 4 | `1.3.1` | Placements with financial institutions | Uwekezaji katika taasisi za fedha | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `102005` | 5 | `1.3.1.2` | Financial institution investments maturing within 30 days | Uwekezaji katika taasisi za fedha unaoiva ndani ya siku 30 | ASSET | POSTABLE | no | yes | yes |  | INVESTMENTS |  | TCDC list |
| `102006` | 5 | `1.3.1.2` | Financial institution investments maturing after 30 days | Uwekezaji katika taasisi za fedha unaoiva baada ya siku 30 | ASSET | POSTABLE | no | yes | yes |  | INVESTMENTS |  | TCDC list |
| `1.3.1.3` | 4 | `1.3.1` | Cooperative and other investments | Uwekezaji katika ushirika na mwingine | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `102007` | 5 | `1.3.1.3` | Investments in other cooperatives / second-tier institutions | Uwekezaji katika vyama vingine vya ushirika / taasisi za ngazi ya pili | ASSET | POSTABLE | no | yes | no |  | INVESTMENTS |  | TCDC list |
| `102002` | 5 | `1.3.1.3` | Miscellaneous investments | Uwekezaji mwinginewo | ASSET | POSTABLE | no | yes | yes |  | INVESTMENTS |  | TCDC list |
| `1.3.1.4` | 4 | `1.3.1` | Investment allowances | Tengo la uwekezaji | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `102008` | 5 | `1.3.1.4` | Allowance for investment impairment | Tengo la upungufu wa thamani ya uwekezaji | ASSET | POSTABLE | **yes** | yes | yes |  | IMPAIRMENT |  | TCDC list |
| `1.3.2` | 3 | `1.3` | Non-financial investments | Uwekezaji usio wa kifedha | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.2.1` | 4 | `1.3.2` | Non-financial investment assets | Mali za uwekezaji usio wa kifedha | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `102009` | 5 | `1.3.2.1` | Non-financial investments | Uwekezaji usio wa kifedha | ASSET | POSTABLE | no | yes | no |  | INVESTMENTS |  | TCDC list |
| `1.4` | 2 | `1` | Property and equipment | Mali za kudumu | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.1` | 3 | `1.4` | Property and equipment at cost | Mali za kudumu kwa gharama | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.1.1` | 4 | `1.4.1` | Land and buildings | Ardhi na majengo | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `101001` | 5 | `1.4.1.1` | Land at cost | Ardhi kwa gharama | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | TCDC list |
| `101002` | 5 | `1.4.1.1` | Buildings at cost | Majengo kwa gharama | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | TCDC list |
| `101008` | 5 | `1.4.1.1` | Leasehold improvements at cost | Maboresho ya majengo ya kupanga kwa gharama | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | TCDC list |
| `1.4.1.2` | 4 | `1.4.1` | Equipment and furniture | Vifaa na samani | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `101003` | 5 | `1.4.1.2` | Equipment | Vifaa | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | TCDC list |
| `101005` | 5 | `1.4.1.2` | Furniture and fittings | Samani na viambatisho | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | TCDC list |
| `101007` | 5 | `1.4.1.2` | Other tangible fixed assets | Mali nyingine za kudumu zinazoshikika | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | TCDC list |
| `1.4.2` | 3 | `1.4` | Revaluation and depreciation | Uthamini upya na uchakavu | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.2.1` | 4 | `1.4.2` | Revaluation of property | Uthamini upya wa mali | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `101009` | 5 | `1.4.2.1` | Fixed asset revaluation | Uthamini upya wa mali za kudumu | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | inferred code (owner), listed label |
| `1.4.2.2` | 4 | `1.4.2` | Accumulated depreciation | Malimbikizo ya uchakavu | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `101006` | 5 | `1.4.2.2` | Accumulated depreciation | Malimbikizo ya uchakavu | ASSET | POSTABLE | **yes** | yes | no |  | DEPRECIATION |  | TCDC list |
| `1.5` | 2 | `1` | Receivables and other assets | Wadaiwa na mali nyingine | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.1` | 3 | `1.5` | Receivables | Wadaiwa | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.1.1` | 4 | `1.5.1` | General receivables | Wadaiwa wa jumla | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100016` | 5 | `1.5.1.1` | Receivables due within 30 days | Madai yanayolipwa ndani ya siku 30 | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | TCDC list |
| `100017` | 5 | `1.5.1.1` | Receivables due after 30 days | Madai yanayolipwa baada ya siku 30 | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | TCDC list |
| `1.5.1.2` | 4 | `1.5.1` | Accrued income | Mapato yaliyolimbikizwa | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100018` | 5 | `1.5.1.2` | Accrued lending revenue | Riba ya mikopo iliyolimbikizwa | ASSET | POSTABLE | no | no | yes | control `ACCRUED_INTEREST_RECEIVABLE` | OTHER_ASSETS |  | TCDC list |
| `100019` | 5 | `1.5.1.2` | Accrued investment revenue | Mapato ya uwekezaji yaliyolimbikizwa | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | TCDC list |
| `100004` | 5 | `1.5.1.2` | Other income accrued | Mapato mengine yaliyolimbikizwa | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | TCDC list |
| `1.5.1.3` | 4 | `1.5.1` | Internal receivables | Madai ya ndani | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100001` | 5 | `1.5.1.3` | Receivables within the institution | Madai ya ndani ya chama | ASSET | POSTABLE | no | no | no | `INTER_BRANCH` | INTER_BRANCH |  | TCDC list |
| `1.5.2` | 3 | `1.5` | Other assets | Mali nyingine | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.2.1` | 4 | `1.5.2` | Prepayments and miscellaneous assets | Malipo ya awali na mali nyinginezo | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100005` | 5 | `1.5.2.1` | Prepayments | Malipo ya awali | ASSET | POSTABLE | no | yes | no |  | OTHER_ASSETS |  | TCDC list |
| `100020` | 5 | `1.5.2.1` | Assets under liquidation | Mali zinazofilisiwa | ASSET | POSTABLE | no | yes | no |  | OTHER_ASSETS |  | TCDC list |
| `100021` | 5 | `1.5.2.1` | Miscellaneous assets | Mali nyinginezo | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | TCDC list |
| `1.5.2.2` | 4 | `1.5.2` | Suspense and clearing | Akaunti za muda na za upatanisho | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100022` | 5 | `1.5.2.2` | Asset suspense | Akaunti ya muda ya mali | ASSET | POSTABLE | no | yes | yes | watch `SUSPENSE` | OTHER_ASSETS |  | TCDC list |
| `100904` | 5 | `1.5.2.2` | Payments clearing | Upatanisho wa malipo | ASSET | POSTABLE | no | yes | yes | watch `CLEARING` | OTHER_ASSETS |  | inferred |
| `1.5.2.3` | 4 | `1.5.2` | Other asset allowances | Tengo la mali nyingine | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `100023` | 5 | `1.5.2.3` | Allowance for other asset impairment | Tengo la upungufu wa thamani ya mali nyingine | ASSET | POSTABLE | **yes** | yes | yes |  | IMPAIRMENT |  | TCDC list |
| `2` | 1 | - | Liabilities | Dhima | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.1` | 2 | `2` | Members' savings and deposits | Akiba na amana za wanachama | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.1.1` | 3 | `2.1` | Savings and deposits | Akiba na amana | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.1.1.1` | 4 | `2.1.1` | Savings and deposit balances | Salio la akiba na amana | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `200901` | 5 | `2.1.1.1` | Member savings and deposits (control) | Akiba na amana za wanachama (udhibiti) | LIABILITY | POSTABLE | no | no | yes | control `SAVINGS_DEPOSITS` | MEMBER_DEPOSITS |  | inferred |
| `200016` | 5 | `2.1.1.1` | Savings balances | Akiba | LIABILITY | POSTABLE | no | yes | yes |  | MEMBER_DEPOSITS |  | TCDC list |
| `200017` | 5 | `2.1.1.1` | Time deposits | Amana za muda maalum | LIABILITY | POSTABLE | no | yes | yes |  | MEMBER_DEPOSITS |  | TCDC list |
| `200018` | 5 | `2.1.1.1` | Special-purpose savings | Akiba za malengo maalum | LIABILITY | POSTABLE | no | yes | yes |  | MEMBER_DEPOSITS |  | TCDC list |
| `200019` | 5 | `2.1.1.1` | Miscellaneous savings | Akiba nyinginezo | LIABILITY | POSTABLE | no | yes | yes |  | MEMBER_DEPOSITS |  | TCDC list |
| `2.1.1.2` | 4 | `2.1.1` | Interest due to members | Riba inayodaiwa na wanachama | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `200021` | 5 | `2.1.1.2` | Interest payable on savings | Riba ya akiba inayopaswa kulipwa | LIABILITY | POSTABLE | no | no | yes | control `ACCRUED_INTEREST_PAYABLE` | OTHER_LIABILITIES |  | TCDC list |
| `2.2` | 2 | `2` | External borrowing | Mikopo kutoka nje | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.2.1` | 3 | `2.2` | Near-term borrowing | Mikopo ya muda wa karibu | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.2.1.1` | 4 | `2.2.1` | Near-term lenders | Wakopeshaji wa muda wa karibu | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `200014` | 5 | `2.2.1.1` | Near-term borrowing from cooperatives / second-tier institutions | Mikopo ya muda wa karibu kutoka vyama vya ushirika / taasisi za ngazi ya pili | LIABILITY | POSTABLE | no | yes | yes |  | BORROWINGS |  | TCDC list |
| `200015` | 5 | `2.2.1.1` | Near-term borrowing from banks and financial institutions | Mikopo ya muda wa karibu kutoka benki na taasisi za fedha | LIABILITY | POSTABLE | no | yes | yes |  | BORROWINGS |  | TCDC list |
| `2.2.2` | 3 | `2.2` | Longer-term borrowing | Mikopo ya muda mrefu zaidi | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.2.2.1` | 4 | `2.2.2` | Longer-term lenders | Wakopeshaji wa muda mrefu zaidi | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `201012` | 5 | `2.2.2.1` | Longer-term borrowing from cooperatives / second-tier institutions | Mikopo ya muda mrefu zaidi kutoka vyama vya ushirika / taasisi za ngazi ya pili | LIABILITY | POSTABLE | no | yes | yes |  | BORROWINGS |  | TCDC list |
| `201013` | 5 | `2.2.2.1` | Longer-term borrowing from banks and financial institutions | Mikopo ya muda mrefu zaidi kutoka benki na taasisi za fedha | LIABILITY | POSTABLE | no | yes | yes |  | BORROWINGS |  | TCDC list |
| `2.2.3` | 3 | `2.2` | Interest on borrowing | Riba ya mikopo kutoka nje | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.2.3.1` | 4 | `2.2.3` | Interest due to lenders | Riba inayodaiwa na wakopeshaji | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `200022` | 5 | `2.2.3.1` | Interest payable on external debt | Riba ya mikopo kutoka nje inayopaswa kulipwa | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | TCDC list |
| `2.3` | 2 | `2` | Payables and other liabilities | Wadai na dhima nyingine | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.1` | 3 | `2.3` | Payables | Wadai | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.1.1` | 4 | `2.3.1` | Trade and other payables | Wadai wa biashara na wengine | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `200020` | 5 | `2.3.1.1` | Trade and other payables due within 30 days | Wadai wa biashara na wengine wa ndani ya siku 30 | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | TCDC list |
| `200000` | 5 | `2.3.1.1` | Miscellaneous payables | Wadai wengineo | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | TCDC list |
| `2.3.1.2` | 4 | `2.3.1` | Taxes | Kodi | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `200006` | 5 | `2.3.1.2` | Outstanding tax liabilities | Kodi inayodaiwa | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | TCDC list |
| `2.3.2` | 3 | `2.3` | Internal and other liabilities | Dhima za ndani na nyingine | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.2.1` | 4 | `2.3.2` | Internal payables | Madeni ya ndani | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `200023` | 5 | `2.3.2.1` | Internal payables | Madeni ya ndani ya chama | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | TCDC list |
| `2.3.2.2` | 4 | `2.3.2` | Suspense and other liabilities | Dhima za muda na nyinginezo | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `200024` | 5 | `2.3.2.2` | Liability suspense | Akaunti ya muda ya dhima | LIABILITY | POSTABLE | no | yes | yes | watch `SUSPENSE` | OTHER_LIABILITIES |  | TCDC list |
| `200025` | 5 | `2.3.2.2` | Miscellaneous liabilities | Dhima nyinginezo | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | TCDC list |
| `3` | 1 | - | Equity | Mtaji | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1` | 2 | `3` | Capital | Mtaji uliochangwa | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1.1` | 3 | `3.1` | Share capital | Mtaji wa hisa | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1.1.1` | 4 | `3.1.1` | Shares | Hisa | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `300005` | 5 | `3.1.1.1` | Members' share capital | Mtaji wa hisa za wanachama | EQUITY | POSTABLE | no | no | no | control `SHARE_CAPITAL` | SHARE_CAPITAL | SHARE_CAPITAL | TCDC list |
| `300006` | 5 | `3.1.1.1` | Voluntary share capital | Mtaji wa hisa za hiari | EQUITY | POSTABLE | no | yes | no |  | SHARE_CAPITAL | SHARE_CAPITAL | TCDC list |
| `300007` | 5 | `3.1.1.1` | Other share capital | Mtaji mwingine wa hisa | EQUITY | POSTABLE | no | yes | no |  | SHARE_CAPITAL | SHARE_CAPITAL | TCDC list |
| `3.1.2` | 3 | `3.1` | Other capital | Mtaji mwingine | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1.2.1` | 4 | `3.1.2` | Temporary capital and grants | Mtaji wa muda na ruzuku | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `300009` | 5 | `3.1.2.1` | Temporary capital | Mtaji wa muda | EQUITY | POSTABLE | no | yes | no |  | GRANTS_OTHER_CAPITAL | OTHER_RESERVES | TCDC list |
| `300010` | 5 | `3.1.2.1` | Donations and grants recorded in capital | Misaada na ruzuku iliyowekwa kwenye mtaji | EQUITY | POSTABLE | no | yes | no |  | GRANTS_OTHER_CAPITAL | GRANTS_DONATIONS | TCDC list |
| `3.2` | 2 | `3` | Reserves and surplus | Matengo na ziada | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.2.1` | 3 | `3.2` | Reserves | Matengo | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.2.1.1` | 4 | `3.2.1` | Statutory reserves | Matengo ya kisheria | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `300011` | 5 | `3.2.1.1` | Reserve funds | Fedha za matengo | EQUITY | POSTABLE | no | no | no | `STATUTORY_RESERVE` | RESERVES_RETAINED | STATUTORY_RESERVE | TCDC list |
| `3.2.1.2` | 4 | `3.2.1` | Revaluation reserves | Matengo ya uthamini upya | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `300008` | 5 | `3.2.1.2` | Fixed asset revaluation reserve | Tengo la uthamini upya wa mali za kudumu | EQUITY | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT | REVALUATION_RESERVE | TCDC list |
| `3.2.1.3` | 4 | `3.2.1` | Other reserves and funds | Matengo na mifuko mingine | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `300901` | 5 | `3.2.1.3` | Other reserves | Matengo mengine | EQUITY | POSTABLE | no | yes | no |  | RESERVES_RETAINED | OTHER_RESERVES | inferred |
| `300902` | 5 | `3.2.1.3` | Share transfer fund | Mfuko wa uhamisho wa hisa | EQUITY | POSTABLE | no | yes | no |  | RESERVES_RETAINED | OTHER_RESERVES | inferred code; name from GN 675 reg 22(2)(c) |
| `3.2.2` | 3 | `3.2` | Accumulated surplus | Ziada iliyolimbikizwa | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.2.2.1` | 4 | `3.2.2` | Prior-year surplus | Ziada ya miaka iliyopita | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `300012` | 5 | `3.2.2.1` | Accumulated prior-year surplus or loss | Malimbikizo ya faida au hasara ya miaka iliyopita | EQUITY | POSTABLE | no | no | no | `RETAINED_EARNINGS` | RESERVES_RETAINED | RETAINED_EARNINGS | TCDC list |
| `4` | 1 | - | Income | Mapato | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1` | 2 | `4` | Financial income | Mapato ya kifedha | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1.1` | 3 | `4.1` | Income from members | Mapato kutoka kwa wanachama | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1.1.1` | 4 | `4.1.1` | Interest from members | Riba kutoka kwa wanachama | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `400004` | 5 | `4.1.1.1` | Interest earned on lending | Riba ya mikopo | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `4.1.1.2` | 4 | `4.1.1` | Fees and penalties | Ada na adhabu | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `400003` | 5 | `4.1.1.2` | Fee and commission revenue | Mapato ya ada na kamisheni | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `400009` | 5 | `4.1.1.2` | Penalty revenue | Mapato ya adhabu | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `4.1.2` | 3 | `4.1` | Income from investments | Mapato ya uwekezaji | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1.2.1` | 4 | `4.1.2` | Interest from investments | Riba ya uwekezaji | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `400005` | 5 | `4.1.2.1` | Interest earned on public securities | Riba ya dhamana za Serikali | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `400006` | 5 | `4.1.2.1` | Interest earned on institutional deposits | Riba ya amana katika taasisi | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `400007` | 5 | `4.1.2.1` | Interest earned from cooperatives / second-tier institutions | Riba kutoka vyama vya ushirika / taasisi za ngazi ya pili | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `400008` | 5 | `4.1.2.1` | Interest earned on miscellaneous investments | Riba ya uwekezaji mwingine | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `4.2` | 2 | `4` | Other income | Mapato mengine | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.2.1` | 3 | `4.2` | Grants, recoveries and exceptional income | Ruzuku, marejesho na mapato yasiyo ya kawaida | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.2.1.1` | 4 | `4.2.1` | Miscellaneous income | Mapato mengineyo | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `400011` | 5 | `4.2.1.1` | Exceptional revenue | Mapato yasiyo ya kawaida | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `402001` | 5 | `4.2.1.1` | Donations and grants recorded as income | Misaada na ruzuku iliyowekwa kwenye mapato | INCOME | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `400901` | 5 | `4.2.1.1` | Recoveries on loans written off | Marejesho ya mikopo iliyofutwa | INCOME | POSTABLE | no | yes | no |  |  |  | inferred |
| `4.2.2` | 3 | `4.2` | Foreign exchange | Fedha za kigeni | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.2.2.1` | 4 | `4.2.2` | Foreign exchange gains and losses | Faida na hasara za fedha za kigeni | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `400902` | 5 | `4.2.2.1` | Realised foreign exchange gain or loss | Faida au hasara halisi ya fedha za kigeni | INCOME | POSTABLE | no | no | no | `FX_REALISED` |  |  | inferred |
| `400903` | 5 | `4.2.2.1` | Foreign exchange revaluation gain or loss | Faida au hasara ya uthamini wa fedha za kigeni | INCOME | POSTABLE | no | no | no | `FX_REVALUATION` |  |  | inferred |
| `400904` | 5 | `4.2.2.1` | Foreign exchange rounding | Tofauti za kuzungusha fedha za kigeni | INCOME | POSTABLE | no | yes | no | `FX_ROUNDING` |  |  | inferred |
| `5` | 1 | - | Expenses | Matumizi | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.1` | 2 | `5` | Financial expenses | Matumizi ya kifedha | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.1.1` | 3 | `5.1` | Interest expense | Gharama za riba | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.1.1.1` | 4 | `5.1.1` | Interest costs | Gharama za riba kwa aina | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `500007` | 5 | `5.1.1.1` | Interest cost of borrowing | Gharama za riba ya mikopo kutoka nje | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `500008` | 5 | `5.1.1.1` | Interest cost on member deposits and savings | Gharama za riba ya amana na akiba za wanachama | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `500009` | 5 | `5.1.1.1` | Miscellaneous interest cost | Gharama nyinginezo za riba | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `5.2` | 2 | `5` | Operating expenses | Matumizi ya uendeshaji | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.2.1` | 3 | `5.2` | Staff costs | Gharama za watumishi | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.2.1.1` | 4 | `5.2.1` | Salaries and benefits | Mishahara na stahiki | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `500000` | 5 | `5.2.1.1` | Employee wages and salaries | Mishahara na ujira wa watumishi | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `500010` | 5 | `5.2.1.1` | Other employee costs and benefits | Gharama nyingine na stahiki za watumishi | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `5.2.2` | 3 | `5.2` | Premises and administration | Majengo na utawala | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.2.2.1` | 4 | `5.2.2` | Premises and equipment | Majengo na vifaa | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `500011` | 5 | `5.2.2.1` | Premises rental | Kodi ya pango | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `501003` | 5 | `5.2.2.1` | Repairs and upkeep | Matengenezo na ukarabati | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `502000` | 5 | `5.2.2.1` | Depreciation charge | Gharama ya uchakavu | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `5.2.2.2` | 4 | `5.2.2` | Administration | Utawala | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `500012` | 5 | `5.2.2.2` | General operating costs | Gharama za jumla za uendeshaji | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `500013` | 5 | `5.2.2.2` | Professional service costs | Gharama za huduma za kitaalamu | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `500014` | 5 | `5.2.2.2` | Miscellaneous operating costs | Gharama nyinginezo za uendeshaji | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `5.3` | 2 | `5` | Impairment, tax and exceptional costs | Upungufu wa thamani, kodi na gharama zisizo za kawaida | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.3.1` | 3 | `5.3` | Impairment | Upungufu wa thamani | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.3.1.1` | 4 | `5.3.1` | Impairment charges | Gharama za upungufu wa thamani | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `500015` | 5 | `5.3.1.1` | Loan impairment expense | Gharama ya upungufu wa thamani ya mikopo | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `500016` | 5 | `5.3.1.1` | Investment and other impairment expense | Gharama ya upungufu wa thamani ya uwekezaji na mali nyingine | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `5.3.2` | 3 | `5.3` | Tax and exceptional costs | Kodi na gharama zisizo za kawaida | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.3.2.1` | 4 | `5.3.2` | Tax and exceptional expenditure | Kodi na matumizi yasiyo ya kawaida | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `500017` | 5 | `5.3.2.1` | Exceptional expenditure | Matumizi yasiyo ya kawaida | EXPENSE | POSTABLE | no | yes | no |  |  |  | TCDC list |
| `500901` | 5 | `5.3.2.1` | Income tax expense | Gharama ya kodi ya mapato | EXPENSE | POSTABLE | no | yes | no |  |  |  | inferred |

**Kenyan chart** (`KE-SASRA-DT` and `KE-SASRA-NWDT`): 80 headers and 74 posting accounts, English
only. In "Source", `2F`, `2G` and `2H` are the forms of LN 82 of 2020 (non-deposit-taking) and `6`,
`7` and `8` the forms of LN 95 of 2010 as made (deposit-taking). The source is for the caption
only; the codes are ours.

| Code | Lvl | Parent | Name (en) | Class | Type | Contra | Manual | Monetary | Control / designation / watch | CASH_FLOW | EQUITY_COMPONENT | Source |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `1` | 1 | - | Assets | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1` | 2 | `1` | Cash and cash equivalents | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1.1` | 3 | `1.1` | Cash | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1.1.1` | 4 | `1.1.1` | Cash in hand | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1.1.1.01` | 5 | `1.1.1.1` | Cash in hand (vault) | ASSET | POSTABLE | no | yes | yes |  | CASH_EQUIVALENTS |  | 2G 1.1; 6 1.1 |
| `1.1.1.1.02` | 5 | `1.1.1.1` | Cash held by tellers | ASSET | POSTABLE | no | no | yes | control `TELLER_CASH` | CASH_EQUIVALENTS |  | 2G 1.1; 6 1.1 |
| `1.1.2` | 3 | `1.1` | Balances with institutions | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1.2.1` | 4 | `1.1.2` | Cash at bank | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.1.2.1.01` | 5 | `1.1.2.1` | Current accounts with banks | ASSET | POSTABLE | no | yes | yes |  | CASH_EQUIVALENTS |  | 2G 1.2; 6 1.2 |
| `1.1.2.1.02` | 5 | `1.1.2.1` | Mobile money balances | ASSET | POSTABLE | no | yes | yes |  | CASH_EQUIVALENTS |  | inferred |
| `1.2` | 2 | `1` | Loans to members | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.2.1` | 3 | `1.2` | Loan portfolio | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.2.1.1` | 4 | `1.2.1` | Gross loan portfolio | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.2.1.1.01` | 5 | `1.2.1.1` | Member loan principal | ASSET | POSTABLE | no | no | yes | control `LOAN_PRINCIPAL` | LOANS_TO_MEMBERS |  | 2G 4.1; 6 4.1 |
| `1.2.1.2` | 4 | `1.2.1` | Loan allowances and suspended interest | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.2.1.2.01` | 5 | `1.2.1.2` | Allowance for loan loss | ASSET | POSTABLE | **yes** | yes | yes |  | IMPAIRMENT |  | 2G 4.2; 6 4.2 |
| `1.2.1.2.02` | 5 | `1.2.1.2` | Loan interest in suspense | ASSET | POSTABLE | **yes** | yes | yes |  | IMPAIRMENT |  | 2H 1.2; 8 1.2 |
| `1.3` | 2 | `1` | Financial investments | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.1` | 3 | `1.3` | Debt and placements | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.1.1` | 4 | `1.3.1` | Securities and placements | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.1.1.01` | 5 | `1.3.1.1` | Government securities | ASSET | POSTABLE | no | yes | yes |  | INVESTMENTS |  | 2G 3.1; 6 3.1 |
| `1.3.1.1.02` | 5 | `1.3.1.1` | Placements with banks, SACCOs and similar institutions | ASSET | POSTABLE | no | yes | yes |  | INVESTMENTS |  | 2G 3.2; 6 3.3 |
| `1.3.1.1.03` | 5 | `1.3.1.1` | Commercial papers, notes and bonds | ASSET | POSTABLE | no | yes | yes |  | INVESTMENTS |  | 2G 3.3; 6 3.2 |
| `1.3.2` | 3 | `1.3` | Equity and funds | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.2.1` | 4 | `1.3.2` | Funds and shares | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.2.1.01` | 5 | `1.3.2.1` | Collective investment schemes | ASSET | POSTABLE | no | yes | no |  | INVESTMENTS |  | 2G 3.4; 6 3.3 |
| `1.3.2.1.02` | 5 | `1.3.2.1` | Equity investments in subsidiaries and related entities | ASSET | POSTABLE | no | yes | no |  | INVESTMENTS |  | 2G 3.6; 6 3.3 |
| `1.3.2.1.03` | 5 | `1.3.2.1` | Investments in companies | ASSET | POSTABLE | no | yes | no |  | INVESTMENTS |  | 2G 3.7; 6 3.3 |
| `1.3.3` | 3 | `1.3` | Investment allowances | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.3.1` | 4 | `1.3.3` | Allowances on investments | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.3.3.1.01` | 5 | `1.3.3.1` | Allowance for investment impairment | ASSET | POSTABLE | **yes** | yes | yes |  | IMPAIRMENT |  | inferred |
| `1.4` | 2 | `1` | Property and equipment | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.1` | 3 | `1.4` | Property | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.1.1` | 4 | `1.4.1` | Land, buildings and leases | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.1.1.01` | 5 | `1.4.1.1` | Investment properties | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | 2G 6.1; 6 6.1 |
| `1.4.1.1.02` | 5 | `1.4.1.1` | Land and buildings | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | 2G 6.2; 6 6.2 |
| `1.4.1.1.03` | 5 | `1.4.1.1` | Prepaid lease rentals | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | 2G 6.3; 6 6.3 |
| `1.4.2` | 3 | `1.4` | Equipment and intangibles | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.2.1` | 4 | `1.4.2` | Equipment and intangible assets | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.2.1.01` | 5 | `1.4.2.1` | Furniture, equipment and vehicles | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | 2G 6.2; 6 6.2 |
| `1.4.2.1.02` | 5 | `1.4.2.1` | Intangible assets | ASSET | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT |  | 2G 6.4; 6 6.4 |
| `1.4.3` | 3 | `1.4` | Depreciation and amortisation | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.3.1` | 4 | `1.4.3` | Accumulated depreciation and amortisation | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.4.3.1.01` | 5 | `1.4.3.1` | Accumulated depreciation and amortisation | ASSET | POSTABLE | **yes** | yes | no |  | DEPRECIATION |  | inferred |
| `1.5` | 2 | `1` | Receivables and other assets | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.1` | 3 | `1.5` | Receivables | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.1.1` | 4 | `1.5.1` | Prepayments and sundry receivables | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.1.1.01` | 5 | `1.5.1.1` | Prepayments | ASSET | POSTABLE | no | yes | no |  | OTHER_ASSETS |  | 2G 2; 6 2 |
| `1.5.1.1.02` | 5 | `1.5.1.1` | Sundry receivables | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | 2G 2; 6 2 |
| `1.5.1.1.03` | 5 | `1.5.1.1` | Accrued interest on loans | ASSET | POSTABLE | no | no | yes | control `ACCRUED_INTEREST_RECEIVABLE` | OTHER_ASSETS |  | inferred |
| `1.5.1.1.04` | 5 | `1.5.1.1` | Accrued investment income | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | inferred |
| `1.5.1.2` | 4 | `1.5.1` | Tax and retirement benefit receivables | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.1.2.01` | 5 | `1.5.1.2` | Tax recoverable | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | 2G 5.1; 6 5.1 |
| `1.5.1.2.02` | 5 | `1.5.1.2` | Deferred tax assets | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | 2G 5.2; 6 5.2 |
| `1.5.1.2.03` | 5 | `1.5.1.2` | Retirement benefit assets | ASSET | POSTABLE | no | yes | no |  | OTHER_ASSETS |  | 2G 5.3; 6 5.3 |
| `1.5.2` | 3 | `1.5` | Other assets | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.2.1` | 4 | `1.5.2` | Internal, suspense and other assets | ASSET | HEADER | no | no | no |  |  |  | inferred |
| `1.5.2.1.01` | 5 | `1.5.2.1` | Inter-branch account | ASSET | POSTABLE | no | no | no | `INTER_BRANCH` | INTER_BRANCH |  | inferred |
| `1.5.2.1.02` | 5 | `1.5.2.1` | Asset suspense | ASSET | POSTABLE | no | yes | yes | watch `SUSPENSE` | OTHER_ASSETS |  | inferred |
| `1.5.2.1.03` | 5 | `1.5.2.1` | Payments clearing | ASSET | POSTABLE | no | yes | yes | watch `CLEARING` | OTHER_ASSETS |  | inferred |
| `1.5.2.1.04` | 5 | `1.5.2.1` | Other assets | ASSET | POSTABLE | no | yes | yes |  | OTHER_ASSETS |  | 2G 6.5; 6 6.5 |
| `2` | 1 | - | Liabilities | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.1` | 2 | `2` | Members' deposits | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.1.1` | 3 | `2.1` | Deposits | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.1.1.1` | 4 | `2.1.1` | Deposit balances | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.1.1.1.01` | 5 | `2.1.1.1` | Members' deposits | LIABILITY | POSTABLE | no | no | yes | control `SAVINGS_DEPOSITS` | MEMBER_DEPOSITS |  | 2G 7; 6 7-9 |
| `2.1.1.2` | 4 | `2.1.1` | Interest due to members | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.1.1.2.01` | 5 | `2.1.1.2` | Interest payable on deposits | LIABILITY | POSTABLE | no | no | yes | control `ACCRUED_INTEREST_PAYABLE` | OTHER_LIABILITIES |  | inferred |
| `2.2` | 2 | `2` | External borrowings | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.2.1` | 3 | `2.2` | Borrowings | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.2.1.1` | 4 | `2.2.1` | Lenders | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.2.1.1.01` | 5 | `2.2.1.1` | External borrowings | LIABILITY | POSTABLE | no | yes | yes |  | BORROWINGS |  | 2G 8.6; 6 10.6 |
| `2.2.1.1.02` | 5 | `2.2.1.1` | Interest payable on borrowings | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | inferred |
| `2.3` | 2 | `2` | Payables and other liabilities | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.1` | 3 | `2.3` | Payables | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.1.1` | 4 | `2.3.1` | Tax and dividends | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.1.1.01` | 5 | `2.3.1.1` | Tax payable | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | 2G 8.1; 6 10.1 |
| `2.3.1.1.02` | 5 | `2.3.1.1` | Dividends payable | LIABILITY | POSTABLE | no | yes | yes |  | RESERVES_RETAINED |  | 2G 8.2; 6 10.2 |
| `2.3.1.2` | 4 | `2.3.1` | Accounts payable | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.1.2.01` | 5 | `2.3.1.2` | Accounts payable | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | 2G 8; 6 10 |
| `2.3.2` | 3 | `2.3` | Other liabilities | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.2.1` | 4 | `2.3.2` | Deferred, suspense and other liabilities | LIABILITY | HEADER | no | no | no |  |  |  | inferred |
| `2.3.2.1.01` | 5 | `2.3.2.1` | Deferred tax liability | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | 2G 8.3; 6 10.3 |
| `2.3.2.1.02` | 5 | `2.3.2.1` | Retirement benefits liability | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | 2G 8.4; 6 10.4 |
| `2.3.2.1.03` | 5 | `2.3.2.1` | Liability suspense | LIABILITY | POSTABLE | no | yes | yes | watch `SUSPENSE` | OTHER_LIABILITIES |  | inferred |
| `2.3.2.1.04` | 5 | `2.3.2.1` | Other liabilities | LIABILITY | POSTABLE | no | yes | yes |  | OTHER_LIABILITIES |  | 2G 8.5; 6 10.5 |
| `3` | 1 | - | Equity | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1` | 2 | `3` | Capital | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1.1` | 3 | `3.1` | Share capital | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1.1.1` | 4 | `3.1.1` | Shares | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1.1.1.01` | 5 | `3.1.1.1` | Members' share capital | EQUITY | POSTABLE | no | no | no | control `SHARE_CAPITAL` | SHARE_CAPITAL | SHARE_CAPITAL | 2G 9; 6 11 |
| `3.1.2` | 3 | `3.1` | Grants and donations | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1.2.1` | 4 | `3.1.2` | Grants and donations in equity | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.1.2.1.01` | 5 | `3.1.2.1` | Grants and donations | EQUITY | POSTABLE | no | yes | no |  | GRANTS_OTHER_CAPITAL | GRANTS_DONATIONS | 2G 10; 6 12 |
| `3.2` | 2 | `3` | Reserves and surplus | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.2.1` | 3 | `3.2` | Reserves | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.2.1.1` | 4 | `3.2.1` | Statutory and other reserves | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.2.1.1.01` | 5 | `3.2.1.1` | Statutory reserve | EQUITY | POSTABLE | no | no | no | `STATUTORY_RESERVE` | RESERVES_RETAINED | STATUTORY_RESERVE | 2G 12.1; 6 14.1 |
| `3.2.1.1.02` | 5 | `3.2.1.1` | Other reserves | EQUITY | POSTABLE | no | yes | no |  | RESERVES_RETAINED | OTHER_RESERVES | 2G 12.2; 6 14.2 |
| `3.2.1.1.03` | 5 | `3.2.1.1` | Revaluation reserve | EQUITY | POSTABLE | no | yes | no |  | PROPERTY_EQUIPMENT | REVALUATION_RESERVE | 2G 12.3; 6 14.3 |
| `3.2.2` | 3 | `3.2` | Retained earnings | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.2.2.1` | 4 | `3.2.2` | Prior years' retained earnings | EQUITY | HEADER | no | no | no |  |  |  | inferred |
| `3.2.2.1.01` | 5 | `3.2.2.1` | Retained earnings | EQUITY | POSTABLE | no | no | no | `RETAINED_EARNINGS` | RESERVES_RETAINED | RETAINED_EARNINGS | 2G 11.1; 6 13.1 |
| `4` | 1 | - | Income | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1` | 2 | `4` | Financial income | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1.1` | 3 | `4.1` | Income from the loan portfolio | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1.1.1` | 4 | `4.1.1` | Interest, fees and penalties | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1.1.1.01` | 5 | `4.1.1.1` | Interest on loans | INCOME | POSTABLE | no | yes | no |  |  |  | 2F 2.1; 7 2.1 |
| `4.1.1.1.02` | 5 | `4.1.1.1` | Fees and commissions on loans | INCOME | POSTABLE | no | yes | no |  |  |  | 2F 2.2; 7 2.2 |
| `4.1.1.1.03` | 5 | `4.1.1.1` | Penalties on loans | INCOME | POSTABLE | no | yes | no |  |  |  | inferred |
| `4.1.2` | 3 | `4.1` | Income from investments | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1.2.1` | 4 | `4.1.2` | Investment income | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.1.2.1.01` | 5 | `4.1.2.1` | Income from government securities | INCOME | POSTABLE | no | yes | no |  |  |  | 2F 3.1; 7 "Government Securities" |
| `4.1.2.1.02` | 5 | `4.1.2.1` | Income from placements with institutions | INCOME | POSTABLE | no | yes | no |  |  |  | 2F 3.2; 7 "Deposit and Balances" |
| `4.1.2.1.03` | 5 | `4.1.2.1` | Income from other investments | INCOME | POSTABLE | no | yes | no |  |  |  | 2F 3.4-3.8; 7 3.3 |
| `4.2` | 2 | `4` | Other income | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.2.1` | 3 | `4.2` | Other operating and non-operating income | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.2.1.1` | 4 | `4.2.1` | Recoveries, other income and donations | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.2.1.1.01` | 5 | `4.2.1.1` | Recoveries on loans written off | INCOME | POSTABLE | no | yes | no |  |  |  | 2F 6.2; 7 6.2 |
| `4.2.1.1.02` | 5 | `4.2.1.1` | Other operating income | INCOME | POSTABLE | no | yes | no |  |  |  | 7 3.4 (2F note 3.4) |
| `4.2.1.1.03` | 5 | `4.2.1.1` | Non-operating income | INCOME | POSTABLE | no | yes | no |  |  |  | 2F 9.1; 7 9.1 |
| `4.2.1.1.04` | 5 | `4.2.1.1` | Donations recorded as income | INCOME | POSTABLE | no | yes | no |  |  |  | 2F 13; 7 13 |
| `4.2.2` | 3 | `4.2` | Foreign exchange | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.2.2.1` | 4 | `4.2.2` | Foreign exchange gains and losses | INCOME | HEADER | no | no | no |  |  |  | inferred |
| `4.2.2.1.01` | 5 | `4.2.2.1` | Realised foreign exchange gain or loss | INCOME | POSTABLE | no | no | no | `FX_REALISED` |  |  | inferred |
| `4.2.2.1.02` | 5 | `4.2.2.1` | Foreign exchange revaluation gain or loss | INCOME | POSTABLE | no | no | no | `FX_REVALUATION` |  |  | inferred |
| `4.2.2.1.03` | 5 | `4.2.2.1` | Foreign exchange rounding | INCOME | POSTABLE | no | yes | no | `FX_ROUNDING` |  |  | inferred |
| `5` | 1 | - | Expenses | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.1` | 2 | `5` | Financial expenses | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.1.1` | 3 | `5.1` | Interest and charges | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.1.1.1` | 4 | `5.1.1` | Interest, fees and other financial expenses | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.1.1.1.01` | 5 | `5.1.1.1` | Interest expense on deposits | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 4.2; 7 4.2 |
| `5.1.1.1.02` | 5 | `5.1.1.1` | Cost of external borrowings | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 4.3; 7 4.3 |
| `5.1.1.1.03` | 5 | `5.1.1.1` | Fees and commissions expense | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 4.6; 7 4.6 |
| `5.1.1.1.04` | 5 | `5.1.1.1` | Other financial expense | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 4.7; 7 4.7 |
| `5.2` | 2 | `5` | Operating expenses | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.2.1` | 3 | `5.2` | People | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.2.1.1` | 4 | `5.2.1` | Personnel and governance | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.2.1.1.01` | 5 | `5.2.1.1` | Personnel expenses | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 7.1; 7 7.1 |
| `5.2.1.1.02` | 5 | `5.2.1.1` | Governance expenses | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 7.2; 7 7.2 |
| `5.2.2` | 3 | `5.2` | Administration | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.2.2.1` | 4 | `5.2.2` | Administration and marketing | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.2.2.1.01` | 5 | `5.2.2.1` | Marketing expenses | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 7.3; 7 7.3 |
| `5.2.2.1.02` | 5 | `5.2.2.1` | Depreciation and amortisation | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 7.4; 7 7.4 |
| `5.2.2.1.03` | 5 | `5.2.2.1` | Administrative expenses | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 7.5; 7 7.5 |
| `5.3` | 2 | `5` | Impairment, tax and non-operating expenses | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.3.1` | 3 | `5.3` | Impairment | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.3.1.1` | 4 | `5.3.1` | Provisions | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.3.1.1.01` | 5 | `5.3.1.1` | Provision for loan losses | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 6.1; 7 6.1 |
| `5.3.1.1.02` | 5 | `5.3.1.1` | Impairment of investments and other assets | EXPENSE | POSTABLE | no | yes | no |  |  |  | inferred |
| `5.3.2` | 3 | `5.3` | Tax and non-operating expenses | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.3.2.1` | 4 | `5.3.2` | Taxes and other expenses | EXPENSE | HEADER | no | no | no |  |  |  | inferred |
| `5.3.2.1.01` | 5 | `5.3.2.1` | Income tax | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 11; 7 11 |
| `5.3.2.1.02` | 5 | `5.3.2.1` | Non-operating expense | EXPENSE | POSTABLE | no | yes | no |  |  |  | 2F 9.2; 7 9.2 |

**Seeding rule.** A migration that adds a pack seeds its lines, and one that ends a line leaves a
replacement of the same code. One that changes or merges line codes repoints the affected
classifications itself **and rewrites `chart_template_account.classifications` of the pack's
templates**, which the application role cannot do
(`docs/operations/publish-classification-schemes.md`).

## Cross-links to implementing issues

| Issue | Implements |
| --- | --- |
| #36 | The fiscal calendar and chart-of-accounts tables |
| #40 | `posting_request`, `journal_entry`, `journal_line`, the #40 index set only, and the `reference_sequence` backfill |
| #41, #42, #43 | The posting engine, its verification read, idempotency over `uq_posting_request_source`, and reversal |
| #44 | `posting_rule`, `posting_rule_version`, `posting_rule_leg`, their transition log, and the `posting_request` rule-version foreign key |
| #45 | The version lifecycle and the deterministic resolver over those tables |
| #46 | `V9`: the control-account classification, `control_account_reconciliation_run`, `idx_journal_line_subledger`, and the reconciliation proof contract |
| #91 | `V11`: one control account per class per tenant, so the class the proof query names has one answer |
| #92 | `V12`: `manual_journal.external_reference`, so a document number has somewhere to live other than inside prose |
| #48 | `V10`: `manual_journal`, `manual_journal_line`, their transition log, and approval through the engine |
| #47 | `gl_account_daily_balance`, its documented rebuild query and its drift proof |
| #49 | `idx_journal_line_branch_account_date`, and the trial-balance, GL-ledger and drill-down read models over it |
| #50, #51 | The remaining read models, using the query patterns and the pagination contract |
| #54 | The `REVOKE UPDATE, DELETE` operational prerequisite, delivered by #359's `V42`; also what completes `V13`'s append guard against the application role |
| #359 | `V42`: the non-owner application role, the ledger `REVOKE`s, the column-level `UPDATE` grants, and the Flyway/datasource role split |
| #128 | `V16`: the corrected `posting_request.request_fingerprint` comment (the ADR 0023 digest of the caller's asserted inputs, never the resolved legs) |
| #127 | `V17`: `chk_posting_rule_version_status` widened for `CANCELLED`, the terminal state of a withdrawn draft. Added in review of #127, which expected no migration and had no acceptance criterion for cancelling; recorded here as accepted drift, not as scope #127 set |
| #95 | `V13`: `trg_journal_line_append_guard` and `fn_journal_line_append_guard`, and ADR 0024's standard for admitting a trigger at all |
| #387 | `V43`: `gl_account_daily_balance_rebuild` (a rebuild's reason and parameters) and `manual_journal_revision` (every replaced draft version), so neither is lost and neither reaches `audit_event` |
| #360 | `V40`: the line-to-header agreement key, the same-currency identity check, the three journal proofs under `docs/operations/sql/` and `JournalIntegrityAttackTests`. Commit-time balance is #361; immutability is #359 |
| #361 | `V46`: `trg_journal_entry_balanced`, the deferred constraint trigger holding each new journal to its lines at commit, after the #119 harness measured its cost (ADR 0047); and, before it, the scheduled header-versus-lines proof in `accounting-proof-sweep` |
| #122 | `V48`: `gl_account.currency_code` and its key, `gl_account.designation` with its `FX_ROUNDING` value, `fk_journal_line_account_currency`, the agreement key without `currency_code`, and the `manual_journal_line` conversion pair (ADR 0050). Then, with no migration: the engine's conversion and FX-rounding rules, the manual-journal conversion, the fingerprint's rate, reversal's mirrored conversion, and the header-currency rule in the verification read and the journal proofs |
| #443 | `V51`: `gl_account_daily_balance`'s own-currency columns, their CHECKs and the account-currency foreign key, and the own-currency halves of the rebuild query and the proofs, then, with no migration, the own-currency reads: per-account reader, ledger and its `v2` cursor, trial balance and export, balance sheet and the account balance route (ADR 0053, Accepted) |
| #444 | `V53`: `exchange_rate` and `exchange_rate_tolerance`, their CHECKs, partial unique indexes and grants, and the five `exchange_rate*` permissions, then the stores and lifecycle services, the engine check and the routes with no further migration (ADR 0054, Accepted) |
| #445 | `V54`: `gl_account.is_monetary`, the `FX_REVALUATION` designation, the zero-foreign-amount line, the `REVALUATION` journal type, `fx_revaluation_run` and `fx_revaluation_line`, and the two `fx_revaluation.*` permissions, then the flag on the chart, the engine's zero-amount path and the rule refusal with no further migration, and the run, the close readiness check and the routes with none either (ADR 0055; realised gain or loss at settlement, its decision 9, followed as #489) |
| #446 | `V52`: the control-account key over class and currency (ADR 0056) |
| #447 | `V55`: `posting_rule_leg.is_rounding`, the nullable fact and side, `chk_posting_rule_leg_rounding_shape` and `uq_posting_rule_leg_rounding`, then, with no migration, the derived rounding leg in `PostingRulePolicy.allocate` and the submission check `accounting.posting_rule_fact_currency_conflict` (ADR 0057, Accepted), and the request DTO's `rounding` leg and the worked example |
| #370 | `V58`: the `RETAINED_EARNINGS` value of `gl_account.designation` with its shape CHECK and the `CLOSING` journal type, then the close of a year's final period, the closing journals, the reopen rules, the readiness rules, the reports and the preview with no further migration (ADR 0049, 0059) |
| #449 | `V56`: the `balance_watch` tag and `balance_watch_threshold` |
| #489 | `V57`: realised FX gain or loss at settlement (ADR 0058) |
| #518 | `V69`: account roles and mapping sets (ADR 0061 D2) |
| #519 | `V70`: inter-branch linked journals (D3) |
| #520 | `V71`: opening-balance batches (D4, D5) |
| #521 | `V72`: reporting lines and account classifications (D6, D7) |
| #522 | no migration: a fiscal year must fit the pack's `financial_year_start` (D9) |
| #523 | `V73`: chart templates and tenant adoption (D8) |
| #524 | `V74`: surplus appropriation and the statutory reserve (D11) |
| #525 | `V75`: the seeded reporting lines and provisional chart templates |
| #526 | no migration: the cash flow statement, changes in equity and comparatives (D12) |
