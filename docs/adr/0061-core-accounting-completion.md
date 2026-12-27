# ADR 0061: Core Accounting Completion (E1)

## Status

**Accepted** (owner, 2026-12-23, recorded at the E1 readiness gate, #527). Proposed on 2026-12-22,
with decisions adopted under the owner's delegation. Built by `V69` to `V75`; see
[the readiness report](../architecture/accounting-readiness-report.md). The open items at the end
of this record carry their outcomes.

Date: 2026-12-22

Builds on:

- [ADR 0049](0049-year-end-close-and-retained-earnings.md) and
  [ADR 0059](0059-year-end-close-and-retained-earnings.md), the year-end close, built by #370;
- [ADR 0060](0060-regulatory-packs-and-market-policy.md), the regulatory packs and the
  `RegulatoryPolicy` read path that E1 reads pack values through;
- [ADR 0048](0048-period-close-request-and-approval.md), the close request and its approval;
- [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md) and
  [ADR 0057](0057-posting-rules-that-exchange-between-currencies.md), the currency rules that
  role legs and linked journals must keep;
- [ADR 0058](0058-realised-fx-gain-loss-at-settlement.md), whose settlement line an inter-branch
  posting restates per branch.

It amends:

- the epic text of #516 (E1, "Core accounting completion"), as listed in "What changed from the
  epic" below;
- [ADR 0049](0049-year-end-close-and-retained-earnings.md) owner decision 6, in part (see
  decision D10 and A7);
- the settled question "`account_resolution` admits `FIXED_ACCOUNT` only" in
  `docs/database/accounting-erd.md`, which the ERD itself says is widened by the first product
  binding (see D2).

Labels in this record: "D1" to "D13" are the E1 decisions of #516. "A1" to "A9" and "B1" to "B9"
are the further decisions of this record. ADR 0060's own decisions are written "ADR 0060 D6" and
so on.

## Context

Epic #516 is the E1 core-accounting epic. Its decisions D1 to D13 were locked on 2026-12-17 and
the owner signed them off, including six open questions (all recommended options). On 2026-12-22
the owner added amendments: missing pack values, and a go-live within eight weeks (by about
2027-02-16) for the first tenants in Kenya and Tanzania, with the waves unchanged.

Reviewing the epic against `main` found design points that the sub-issues cannot build
without. #517 lists nine: the eight in #516's amendments, plus how new pack values are published.
A1 to A9 settle them in that order. B1 to B9 settle further defects found while checking the design
against the code. This record is the design record for #517. It also records the design
that sub-issues #518 to #526 build on, so that they do not each decide it again.

The baseline is `main` at `811680e`: migrations `V1` to `V68`, ADRs up to 0060. The next free
migration is `V69` and this record is ADR 0061. The design was worked out by reading the code and
the documents. No build, test or spike was run for it, so every claim about the code is a claim
to check at the sub-issue that touches it. The bootstrap identities (#477) are not covered here.

The Tanzanian `financial_year_start` is seeded as verified (`V64`, GN 675 reg 51(3)). The Kenyan
financial year end and both countries' statutory reserve minimums are **not verified** and are in
no pack (Open item (c)).

## Decisions

### D1. One design record

**Amended.** This record is ADR 0061. Its number is fixed now, not at merge. The ERD additions go
to `docs/database/accounting-erd.md`, in the section "E1 (ADR 0061): planned, not yet migrated".
ADRs 0049 and 0059 stay Accepted; #370 is built.

### D2. Legs resolve by role

**Amended.** A leg names either a fixed account, as today, or an **account role** from the catalogue
in the ERD section. A posting request names a **mapping set** (`gl_account_mapping_set`), and the
engine resolves each role to one account through it. Accounting owns mapping sets. A product owns
which set it uses.

The role check moves in three places:

- a rule approval refuses a role that is not in the catalogue;
- a set approval runs the checks in A6;
- a product, when it activates a version, calls `AccountMappingSets.requireCovers` for its own
  event codes (B3). Posting refuses a missing role with `accounting.mapping_role_missing`.

**Superseded:** "a missing role is refused at rule approval and at posting". A rule is not
checked against sets, because a rule has no product, and a set that serves one product must not
be refused for the roles another product needs (B3).

This widens the ERD's settled question "`account_resolution` admits `FIXED_ACCOUNT` only", which
said the value would be widened by the first product binding. The mapping set is the one role
indirection. It is not a second posting-rule mechanism, so the ERD's rejection of a separate
`account_mapping` table still holds.

### D3. Inter-branch postings are linked journals

**Amended.** There is no `posting_group` table and no `posting_group_id` column. The **posting
request is the group**. A cross-branch posting writes one balanced journal per branch, in one
transaction, all linked by the posting request (A1). Each branch's journal balances through the
tenant's `INTER_BRANCH` account (B2). `V40`'s single-branch key and `V46`'s commit check are not
changed. A proof checks that `INTER_BRANCH` nets to zero tenant-wide, per request and per date.

**Superseded:** the `posting_group` table, and the link named `posting_group_id` on
`journal_entry`.

### D4. Opening balances come in approved batches

**Amended.**

- A batch belongs to a **tenant**. Each line names its branch; a null branch is head office (B4).
- States: `DRAFT`, `PENDING_APPROVAL`, `POSTED`, `CANCELLED`, `REVERSED`. There is **no `APPROVED`
  state**: the checker's approval posts the `OPENING` journals in the same transaction.
- A maker and a checker are different people.
- The journals are dated the batch's `opening_date`. The maker supplies it. It must be strictly
  before the current business date (A8). The epic's "the day before the tenant's first business
  date" is not used: accounting stores no first business date.
- A batch is refused once any other journal exists for the tenant. Only `OPENING` journals and
  their reversals do not count (B4).
- The import is a CSV of at most 2,000 lines, parsed inside the request. There is **no JobRunr
  import** (B4). The CSV travels in a JSON field, `csv`, beside `row_version` (#520 ruling 2).
- An opening takes **no amount limit**: `opening_balance.approve` alone authorises it (#520
  ruling 4). The authority limits of ADR 0060 apply to journals, not to a batch approved whole.

**Superseded:** the per-branch batch, the `APPROVED` state, the JobRunr import and the opening date
taken from the first business date.

### D5. Control accounts open only with sub-ledger detail

**Kept.** An opening line on a control account needs sub-ledger detail whose totals match it. The
detail comes through the `OpeningSubledgerDetail` port, which each product epic implements (B4).
With no implementation for the kind, submission is refused (422
`accounting.opening_subledger_detail_unavailable`). Nothing is opened into suspense.

The effect on a savings and credit society is large. It is stated in B5 and in Open item (a),
which the owner closed by keeping D5.

### D6. One classification mechanism

**Amended.** `gl_account_classification` maps an account to a line under one **scheme**:
`CASH_FLOW`, `EQUITY_COMPONENT` or `RETURN_LINE`. Statements and returns read only through it.

- Every postable account is classified in each scheme that **applies to its class** (B6) and that
  **its pack requires** (A5). The epic's "every postable account in every scheme" is replaced.
- `RETURN_LINE` is one line per return form. The key is the account, the scheme and the
  `statement_code`, because one account can appear on several forms (B6).
- A classification has one current row. It has no effective dates (B6).
- The completeness is checked at account approval and by a completeness report.

**Superseded:** "every postable account in every scheme its pack requires" as a single rule.

### D7. Reporting lines belong to the pack

**Amended.** A line's pack is `regulatory_pack`, with an `effective_from` and an `effective_to`.
It is keyed to the **pack, not the pack version**, so a new version does not orphan the lines
(A4). The lines are global reference data, seeded by migration. E1 has no write route for them
(A9). A line has a code, a parent, a sign and labels in each of the pack's languages.

A line change is a new dated row, made by migration. It is not a pack-version change, because
reporting lines are not parameters (A9).

**Superseded:** "line changes ship as new pack versions", and the key to the pack version.

### D8. Chart templates are adopted once

**Amended.** A template is global, versioned and keyed to the **pack with effective dates** (A4),
seeded by migration, and readable only (`SELECT`). A tenant adopts one through a maker-checker
request, `chart_template_adoption` (B8). On approval, in one transaction, the accounts are created
parents first, each created as a `DRAFT`, classified while it is a draft, and then taken through
the existing `SUBMIT` and `APPROVE` (B8). Later template versions are not pushed to a tenant that has adopted one.

**Superseded:** the key to the pack version.

### D9. The calendar follows the pack

**Amended.** The pack's `financial_year_start` decides which fiscal-year layouts a tenant may
materialise (Tanzania: January to December). The check is made through `RegulatoryPolicy` (A3).

- **Owner amendment, 2026-12-22:** while the value is absent, any layout is allowed.
- **What is seeded:** `V64` seeds `financial_year_start` (`01-01`, GN 675 reg 51(3)) for the two
  Tanzanian packs only, and `V66` carries it into version 2. Neither Kenyan pack has the key, so
  any layout is allowed for a Kenyan tenant until a verified value is published (A9).
- **Short years:** a transition year follows on without a gap, and no year may strand a later
  short year (A3).
- **Date of the check:** `max(year start, current business date)`. With no business date, the
  year start. A tenant that goes live in February must not fail a check made as of its 1 January
  year start.
- **Permissive refusals:** `regulatory.binding_missing` and `regulatory.parameter_missing` both
  let any layout through. An unbound tenant gets the stand-in that `RegulatoryCalendarProfileSource`
  already gives. Every other policy refusal refuses the write.
- **The rule, when the key is present** (Y is the statutory start, day and month): the year's last
  day must be the day before Y, and its first day must be Y. The first day may differ in two cases
  only: the tenant has no fiscal year ending before this one, or the year directly before it does
  not end on the day before Y (one transition year). In both cases the year may be shorter than a
  statutory year, never longer. This allows a stub year before go-live (A8).
- **Refusal:** `accounting.fiscal_year_not_statutory` (422).

**Superseded:** the check "as of the year's start", and the #522 review note that only
`regulatory.parameter_missing` is permissive.

### D10. The year-end close is as built

**Kept, with three additions.** The close is #370's: no stored year status, closing journals
functional-only, one per branch scope, to `RETAINED_EARNINGS`, and maker-checker that follows the
tenant switch (ADR 0049, ADR 0059).

- Every period close, not only the final one, refuses while `INTER_BRANCH` does not net to zero
  (B2, W4).
- `RETAINED_EARNINGS` admits only `CLOSING`, `APPROPRIATION`, `OPENING` and `REVERSAL` (A7). This
  supersedes ADR 0049 owner decision 6 in part: manual journals may no longer post to it.
- The proof sweep checks that income and expense are zero at each closed year end, as built.

### D11. Appropriation is its own journal

**Amended.** After the AGM, an `APPROPRIATION` journal moves surplus out of `RETAINED_EARNINGS`
into `STATUTORY_RESERVE` and other reserves (B7).

- It is posted in an open period, to head office (`branch_id` null), and references the closed
  year.
- The minimum is read from `RegulatoryPolicy` **on the posting date**, at submission and again at
  approval, not "as of the year end" (B7). The key is `reserve_transfer_min_of_surplus` (A2).
- With the key absent, submission and approval refuse with `regulatory.parameter_missing`. There
  is no default.
- A year that closed before go-live is appropriated from either the ledger or a declared figure
  (B7).
- A statutory transfer below the minimum is refused (422
  `accounting.reserve_transfer_below_minimum`). The refusal names the rule, never the amount.
- Dividends and interest come later, from E3 and E5, through the same journal.

**Superseded:** the minimum read as of the year end.

### D12. Statements read classifications, not account codes

**Kept.** Cash flow (indirect method) and the changes in equity are computed from the schemes in
D6. Every statement takes a period, a branch scope and an optional comparative year, and records
the pack version it used. Section rules, the treatment of `OPENING` and the comparatives are in
B6 and W6.

### D13. Exports are outside E1

**Kept.** Statements are API resources. PDF and Excel come in #528.

## What changed from the epic

| Epic text | Amendment | Where decided |
| --- | --- | --- |
| D3, ERD `posting_group`, `journal_entry.posting_group_id` | Dropped. The posting request is the group | A1 |
| D4, W3 state diagram | Batch is per tenant, branch on the line; approval posts; no `APPROVED` state; no JobRunr import; opening date is any date before the current business date | A8, B4 |
| D5 | Kept. It conflicts in practice with D4 | B5, Open (a) |
| D6 | "Every postable account in every scheme" replaced by per-scheme applicability; `RETURN_LINE` is one line per return form | B6 |
| D7, D8, ERD `pack_version_id` on lines and templates | Keyed to the pack, with effective dates | A4 |
| D9 | First year may be short; `binding_missing` is permissive | A3 |
| D11, W5 | Policy read on the posting date, not at the year end; pre-go-live years allowed | B7 |
| D2 and W1 step 6, second bullet | A missing role is refused at product activation and posting, not at rule approval. Set completeness is checked by the product's own event codes | B3 |
| W2 "legs by branch" | Branch comes from the fact | B1 |
| W2 "the counterpart branch needs journal.post_inter_branch" | Checked at the originating branch only | B2 |
| ERD "only platform routes write them" (global tables) | No write route in E1: migration-seeded, `SELECT` only | D7, D8 |
| ADR 0049 owner decision 6 | Manual journals may no longer post to `RETAINED_EARNINGS` | A7 |
| Dependency graph | #518, #519, #520 become a stack, not parallel lanes | B9 |
| ERD `account_resolution` settled question | Widened: a `ROLE` value is admitted | D2, A6 |
| ERD `chart_template_account.is_postable` | Replaced by `account_usage` | B8 |

## Workflows

Each sub-issue implements its part of these workflows and does not redefine them.

### W1. Role resolution at posting

1. A product posts with an event code, its facts and, when a rule has role legs, a `mapping_set_id`.
2. The engine loads the rule version in force. It then loads the mapping set, which must be
   `APPROVED`.
3. Each `ROLE` leg resolves to the set's account for that role. A `FIXED_ACCOUNT` leg works as
   today.
4. Resolved accounts pass every existing check: postable, active, currency, control kind and
   branch. The shape checks for exchange and settlement run again on them (A6).
5. The request fingerprint includes `mapping_set_id` when it is present (B2), so a retry with
   another set is a conflict, not a replay.
6. Checks on the roles:
   - approving a rule version refuses a role that is not in the catalogue;
   - approving a mapping set runs the checks in A6;
   - a product's activation calls `requireCovers` for its event codes, and it refuses
     `accounting.mapping_role_missing`, naming the roles (B3).
7. A retired set refuses new postings. A retry of an old request still replays, because replay is
   answered from the claim (B3).

### W2. Inter-branch posting

```mermaid
flowchart TD
    A[Posting request with legs in branches A and B] --> B[Engine groups legs by fact branch]
    B --> C[Originating branch A journal: its legs plus an INTER_BRANCH line for its net]
    B --> D[Counterpart branch B journal: its legs plus the opposite INTER_BRANCH line]
    C --> E[The posting request links every journal; one receipt lists them all]
    D --> E
    E --> F[One transaction commits all; V46 checks each journal]
    F --> G[Proof sweep: INTER_BRANCH nets to zero tenant-wide]
```

- The originating branch's journal is the **primary**. It is written first.
- A `STANDARD` posting across branches needs `journal.post_inter_branch` **at the originating
  branch**, checked before the claim (B2). The counterpart branch needs no permission of its own:
  the approved posting rule and the product's own permission govern that side. This replaces the
  epic's W2, which placed the check on the counterpart, because a teller holds authority at their
  own branch only.
- Reversing any journal in the group reverses the whole group, in one transaction. Naming any
  journal resolves to the primary (B2).
- A counterpart branch must be postable. The session's branch must be the primary's.
- `INTER_BRANCH` is a normal balance-sheet line in a branch view and zero in a tenant view.

### W3. Opening balances at go-live

```mermaid
stateDiagram-v2
    [*] --> DRAFT: create batch (maker)
    DRAFT --> DRAFT: add or import lines
    DRAFT --> CANCELLED: withdraw (maker)
    DRAFT --> CANCELLED: cancel stranded (administrator, break-glass, #520 ruling 3)
    DRAFT --> PENDING_APPROVAL: submit (balanced, accounts ACTIVE, rates, detail)
    PENDING_APPROVAL --> DRAFT: return (checker, reason)
    PENDING_APPROVAL --> DRAFT: take back (maker)
    PENDING_APPROVAL --> POSTED: approve (checker is not maker; posts OPENING journals)
    POSTED --> REVERSED: reverse (break-glass, before trading)
    POSTED --> [*]
    REVERSED --> [*]
    CANCELLED --> [*]
```

- Submission needs three things: the batch balances in functional terms; every foreign line
  declares a rate; every control-account line carries sub-ledger detail that matches it (D5).
  The totals are read again at approval.
- Posting is refused once any other journal exists for the tenant. Corrections after trading
  starts are manual journals.
- A correction before trading uses the reverse route, under `opening_balance.reverse`. It is
  break-glass, needs a reason, and the reverser is not the approver. Generic reversal of an
  `OPENING` journal is refused (B4).

### W4. Year-end close (built by #370; E1 extends it)

1. The final period closes through the existing close or close request (ADR 0048). Readiness
   already checks that FX revaluation is current, that every other period of the year is closed,
   and that a `RETAINED_EARNINGS` account exists. **E1 adds** the check that `INTER_BRANCH` nets to
   zero, and it applies to **every** period close (B2).
2. Under the period's exclusive lock, the close posts one `CLOSING` journal per branch scope. It
   clears income and expense into `RETAINED_EARNINGS`, dated the year's last day.
3. Reopening the final period reverses nothing. A `CLOSING` journal is never reversed. The re-close
   posts only the difference.
4. The trial balance is post-closing by default, with `exclude_closing_journals`. The income
   statement excludes `CLOSING` journals.
5. The proof sweep checks that income and expense are zero at closed year ends.

### W5. Surplus appropriation

1. After the AGM, a maker records the closed year, its year-end date, the AGM date and the
   transfers. The statutory reserve line comes first, as one line; other transfers are optional,
   at most 20 (B7).
2. Net surplus is taken from the ledger (`LEDGER`) or declared by the maker (`DECLARED`, allowed
   only when the year end is on or before the posted opening batch's date) (B7).
3. The minimum is net surplus times the percentage from `RegulatoryPolicy`, **read on the posting
   date**, rounded up to the functional minor unit. A net surplus of zero or less gives a minimum
   of zero (B7).
4. A transfer below the minimum is refused. The refusal names the rule, never the amount. The
   total of the lines may not exceed the tenant-wide retained-earnings credit (409).
5. A checker approves, and the approval posts the head-office `APPROPRIATION` journal in an open
   period. The record notes the pack version used.
6. A year has at most one posted appropriation. A correction is a reversal, through its own route,
   and a new appropriation (B7).

B7 as built (#524): a `LEDGER` request for a year on or before the posted opening date with no
close in the ledger is refused rather than read as zero (R3). Approval checks the
`JOURNAL_APPROVE` limit and reversal the `JOURNAL_REVERSE` limit on the journal total (R5). If the
surplus read at approval differs from the submitted one, approval is refused and the maker
submits again (R6). A reversal needs `journal.reverse` and a reason, is by none of the maker,
submitter or approver, is dated the business date unless given and is never before the original
(R10). A `DECLARED` request is also refused when the ledger holds a close for the year, and a
date the fiscal calendar covers must be the last day of a year whose final period is closed or
locked; only a date outside every calendar year records no fiscal year. Such a date is refused
while a `POSTED` appropriation has a year end less than twelve months from it
(`accounting.appropriation_declared_year_overlaps`), so two pre-calendar 52-week year ends 364
days apart are refused too: a known limit.

### W6. Statements

1. A request names a period, a branch scope, an optional comparative year and one of the pack's
   languages.
2. Balances come from the projection. Lines come from the schemes in D6.
3. If an applicable account is unclassified, the request fails and lists the codes of those
   accounts. There is no silent "other" line.
4. The response carries the pack version, the language and the labels. Comparatives use the
   **current** classification; the response documentation says so (B6).
5. Cash flow: `OPENING` journals count as the opening balance, including their income and expense
   lines. A first-year cash flow covers only the time since opening, and the response states that
   start date. The income statement keeps counting `OPENING`, so the two differ in the first year
   by the opened amounts. #526 shows that difference as a reconciling line.
6. Rendering to files belongs to #528.

**As built (#526, 2026-12-23):** an `OPENING` journal is the opening position in the statement of
changes in equity too, and the earnings not yet closed to equity are a column of their own.
Comparatives are `comparative=true` on the four statements, with dates a year earlier; only the
two new statements name the pack version and language. `covers_from` states the start date of 5.

## Further decisions

Each entry gives the options considered, the choice, and the cost if the choice is wrong.

### A1. One journal per posting request (#519)

- **Options:** (a) widen the unique key by branch, with no group table; (b) a `posting_group` table
  and a `posting_group_id` column; (c) one posting request per branch.
- **Choice: (a).** The key of `journal_entry` changes from `(organisation_id, posting_request_id)`
  to `(organisation_id, posting_request_id, branch_key)`. `branch_key` has existed since `V40`, is
  stored and is not null, so a null branch is still unique. Option (b) stores a copy of the
  posting request. Option (c) breaks idempotency: a retry could replay half a posting.
- **Migration:** `CREATE UNIQUE INDEX CONCURRENTLY` in a non-transactional migration, with a
  `.sql.conf` and an invalid-index guard (the `V25` convention). Then one statement drops
  `uq_journal_entry_posting_request` and adds `uq_journal_entry_posting_request_branch`, a unique
  constraint `USING INDEX`. `JournalSchemaIntegrationTests` asserts the old name and changes with
  it.
- **API:** `PostingReceipt.journalEntryId` stays and means the **primary** journal. A new `journals`
  list holds `ReceiptJournal(journalEntryId, entryNumber, branchId)`, primary first (named
  `ReceiptJournal` in code: `PostedJournal` is the ledger's read model). An ordinary posting has one
  element. The web reversal response gains `journals` (`PostedJournalResponse`).
- **Primary:** written first, so it has the lowest `entry_number` in the group.
  `findJournalEntryForRequest` returns it; `findJournalEntriesForRequest` returns all. Replay,
  lineage and correction use the primary. A correction is admitted only when every journal of
  its target is reversed.
- **Cost if wrong: low.** A group table can be added later from `posting_request_id`.

### A2. The statutory reserve minimum (#524)

- **Options:** (a) a catalogue key; (b) an application property; (c) a constant in code.
- **Choice: (a).** The key is `reserve_transfer_min_of_surplus`, value type `PERCENT`, citation
  `INSTRUMENT`, required for no licence class until it is sourced. Its `CatalogueSamples` entry and
  its ERD "Parameter catalogue v1" row are added in the same change. `PolicySnapshot` gets
  `reserveTransferMinOfSurplus()`. The detekt function budget is 20 and 18 are used.
- **While absent:** submission and approval refuse with `regulatory.parameter_missing`. There is
  no default.
- **Cost if wrong: low.** It is a key that nothing reads until #524 ships.

### A3. A missing `financial_year_start` (#522)

- **Options:** (a) the epic's check as of the year start, which refuses every mid-year go-live;
  (b) a strict start-and-end rule, which forbids a stub year that A8 needs; (c) the rule of D9.
- **Choice: (c).** Its parts are in D9. The code is an accounting port
  `StatutoryFiscalYear.startFor(organisationId, date): MonthDay?`, with the adapter
  `accounting/adapter/outbound/regulatory/RegulatoryStatutoryFiscalYear.kt`. `regulatory::policy` is
  added to `accounting/package-info.java`'s `allowedDependencies`. There is no cycle, because
  `regulatory` depends only on `common` and jOOQ. It is checked in `FiscalCalendarService`'s
  `materialiseYear` and `createYear`. `addPeriod` cannot change bounds, so it needs no check. The
  layouts 4-4-5 and 13 by 4 weeks are refused for a tenant under a statutory start, because their
  year end moves. "Never longer" means the first day is not before the statutory start: with a last
  day `E` that fits, the statutory year starts at `E + 1 day - 1 year`, and an earlier first day is
  refused in every case. A year shorter than a full statutory year must, when an earlier year
  exists, start on the day after the latest earlier year's end. A year is also refused when the
  tenant's next later year is shorter than a full year and does not start on the statutory start,
  because every accepted year ends on the statutory end and so none could fill the gap between
  them. There is no migration, and existing years are not judged again.
- **Cost if wrong: medium.** Too strict blocks go-live. Too loose makes a year that the regulator
  rejects, and years cannot be edited after posting.

### A4. Keying of reporting lines and templates (#521, #523)

- **Options:** (a) the pack version, as D7 and D8 said; (b) the pack, with effective dates; (c) copy
  the rows into each new version.
- **Choice: (b).** Every pack already has version 2, and version 3 is coming (A9). Under (a) each
  parameter-only version would orphan the lines. Under (c) tenant classifications, which point at
  line ids, would break.
- **Pack id in the snapshot:** accounting must find lines by pack without reading regulatory
  tables. `PolicySnapshot` deliberately holds no pack, so `packId: UUID` is added. It is an opaque
  id, not the code, so no code can branch on a market. `PolicySnapshotTests` and the
  `SnapshotForgery` fixture change with it. `packVersionId` is still what a statement or an
  appropriation records.
- **Foreign keys:** from accounting tables to `regulatory_pack (id)` and
  `regulatory_pack_version (id)` are plain database references, as `V65`'s are.
- **Cost if wrong: medium.** Re-keying after tenants have classified accounts is a data migration.

### A5. Required classification schemes (#521)

- **Options:** (a) a catalogue key; (b) derive the schemes from which lines exist; (c) a constant.
- **Choice: (a).** The key is `required_classification_schemes`, an `ENUM` list built like
  `weekend_days`. So it needs no new value type and no CHECK migration. Allowed values:
  `CASH_FLOW`, `EQUITY_COMPONENT`, `RETURN_LINE`. Its citation is the decision form, `ADR 0061`.
  It is required for no class. The accessor is `requiredClassificationSchemes(): Set<String>`. A
  missing key gives the empty set in the accounting adapter, not in the snapshot.
- **Ordering:** the key is not published before the pack has lines for that scheme (#525). Otherwise
  every account approval would be refused.
- **As built (#525):** the catalogue admits `CASH_FLOW` and `EQUITY_COMPONENT` only. No pack has a
  return line, so `RETURN_LINE` is added with the first one (E8).
- **Cost if wrong: low.**

### A6. Role legs (#518)

`PostingRuleLeg.accountId` is not null today, and `V8` has `gl_account_id NOT NULL` and a CHECK
that admits only `FIXED_ACCOUNT`. Today `ExchangeRulePolicy.requireExchangeShape` and
`requireSettlementShape` read the accounts at submission and approval.

- **Options:** (a) check at set approval and at posting; (b) check at posting only; (c) declare the
  currency on the leg.
- **Choice: (a).** In the domain, `accountId` is replaced by a sealed `LegAccount` with `Fixed` and
  `Role` variants, so the compiler finds every reader. The schema is in the ERD section.

| Check | Fixed leg | Role leg |
| --- | --- | --- |
| Rule submit and approve | As today | Role is in the catalogue; leg shape and can-balance as today; exchange and settlement shape skipped |
| Set submit and approve | Not applicable | Account belongs to the tenant, is `ACTIVE`, is `POSTABLE`, its class is allowed for the role, and it has no designation. For every approved rule version whose roles the set maps **all** of, exchange and settlement shape pass |
| Posting | As today | Rule and set resolve, then **every** existing account check, plus both shape checks again |

- A rounding leg is always `FIXED`. A rule may mix fixed and role legs; the shape checks run on
  the resolved accounts.
- Rule approval runs the same shape check against every `APPROVED` set that maps all its roles,
  and refuses on conflict, naming the set code. Otherwise a new rule version could break a live
  set.
- A dry run and a preview take an optional mapping set. Without one, a rule with role legs reports
  `accounting.mapping_set_required` as a problem.
- **Cost if wrong: low.** Posting still refuses a bad combination.

**Rulings of the #518 build (dated 2026-12-22).** Each is recorded in the ERD's "E1" section too.

- **R1.** The role catalogue is enforced by the type. `LegAccount.Role` and the mapping rows hold
  `AccountRole`, a closed enum; an unknown role is a 400 at the API and cannot be stored by the
  application. Rule approval has no separate "role in the catalogue" check, because that check could
  never fail.
- **R2.** **Changes the set check above.** A set is checked against the approved rule versions that
  still govern today or later (`PostingRuleVersion.governsAnyDateFrom(businessDate)`), not every
  version ever approved: a long-retired version would otherwise block every new set for ever. A
  backdated posting is still checked at posting.
- **R3.** A named set must be `APPROVED` even when the resolved rule has no role leg: one rule, and
  no silent acceptance of a dead set. A reversal and accounting's own postings name no set.
- **R4.** Rule submission takes an optional `mapping_set_id`. Without it, a version with role legs
  is previewed for arithmetic only (stand-in accounts, conversion, balance); the account checks are
  skipped and happen at set approval, rule approval and posting. With an `APPROVED` set the full
  preview runs. A dry run or a preview with role legs and no set reports
  `accounting.mapping_set_required` with an empty `legs` list, and throws it in `STRICT` mode (422).
- **R5.** No extra lock serialises set approval with rule approval. Every accounting mutation is
  `SERIALIZABLE`, so one of two concurrent acts aborts with 40001 and the boundary retries it. Set
  approval locks the mapped accounts with `GlAccountStore.lockForPosting` in ascending id, which
  orders it with account deactivation.
- **R6.** `AccountMappingSets.requireCovers` asks the real rule selection (this refines B3). For
  each event code it takes the rules governing the date, collects the distinct selector currencies
  plus one "any other" currency (`XXX`), runs `PostingRulePolicy.select` for each, and requires the
  role legs of every selected version. No rule is `accounting.posting_rule_not_found`; an ambiguous
  one is `accounting.posting_rule_ambiguous`.
- **R7.** Existence before the claim, status after it. The engine checks that a named set exists
  beside `requireValidCorrectionTarget`, because the claim's foreign key would otherwise fail with a
  raw error. `APPROVED` is checked in rule resolution, which a replay never reaches, so a retry
  after retirement still replays.
- **R8.** Retiring needs a reason, `account_mapping.approve`, and a person other than the approver,
  as a posting-rule version does. Cancelling a draft: its author under `account_mapping.propose`,
  anyone else under `account_mapping.approve`; a reason is always required, as `requireMayCancel`
  asks.

### A7. Closing the reserve bypass (#524)

Today `V58` keeps `manual_posting_allowed` available on `RETAINED_EARNINGS`. Its comment says
dividends are manual journals out of it, and that is ADR 0049 owner decision 6.

- **Options:** (a) restrict by entry type in `GlAccountPostingPolicy.requireAdmitsEntryType`, as
  `FX_REVALUATION` and `FX_REALISED` are restricted; (b) only force `manual_posting_allowed` to
  false; (c) report it afterwards in a proof.
- **Choice: (a).** Option (b) leaves posting rules open. Option (c) detects the problem too late.
  The column keeps the value `V58` left it. The restriction is by entry type.

| Designation | Admits only |
| --- | --- |
| `RETAINED_EARNINGS` | `CLOSING`, `APPROPRIATION`, `OPENING`, `REVERSAL` |
| `STATUTORY_RESERVE` | `APPROPRIATION`, `OPENING`, `REVERSAL` |
| `INTER_BRANCH` | the engine's derived line on `STANDARD` and `OPENING`, and `REVERSAL` |

- `FX_REVALUATION` and `FX_REALISED` keep their restrictions and additionally admit `OPENING`
  (B4).
- Codes (422): `accounting.retained_earnings_account_restricted`,
  `accounting.statutory_reserve_account_restricted`, `accounting.inter_branch_account_restricted`.
  Manual-journal submission, and rule submission and approval, refuse them too, as the FX
  precedent does.
- **`REVERSAL` gap:** a manual journal posted to retained earnings before #524 can still be
  reversed. This is accepted.
- **Prior-period errors:** they are corrected in current-year income or expense, or by reopening
  the final period and re-closing. A direct restatement of retained earnings is not possible until
  a separate, governed act exists. The ADR says so so that operations know it.
- The change lands with #524 in wave 4, so waves 2 and 3 do not change. Until E3 and E5 add
  dividend and interest kinds, `RESERVE_TRANSFER` is the only other way out of retained earnings.
- **Cost if wrong: medium for operations** (an auditor may want a prior-year adjustment), **zero
  for ledger integrity.**

### A8. Opening date and period (#520)

Accounting checks `chk_journal_entry_dates`, which needs `posting_date <= business_date`. It also
needs an `OPEN` period that covers the date, and `journal.post_prior_period` for a backdate unless
the entry type posts on its own authority.

- **Options:** (a) store a first business date in accounting; (b) the maker supplies the date,
  within bounds.
- **Choice: (b).** Accounting stores no "first business date", and it must not read lifecycle or
  binding tables for one. The current business date may already have moved when a batch is
  approved.
  - `opening_date` is supplied. It defaults to the day before the current business date.
  - It must be strictly before the current business date, at submission and at approval.
  - Because a batch is refused once any other journal exists (B4), no earlier date can disturb
    anything.
  - The covering period must exist and be `OPEN` (existing refusals). If go-live is 1 January, a
    stub year for the previous year is materialised (an explicit layout, for example 1 to 31
    December) and closed normally afterwards. A3 allows it.
  - `OPENING` joins `postsOnItsOwnAuthority`: no backdate break-glass and no session-branch match.
    The batch's own approval is the authority. Unlike `CLOSING`, **branches must be postable**.
- **Cost if wrong: low.**

### A9. How new parameter values are published

- **Options:** (a) the lifecycle routes; (b) a seed migration.
- **Choice: (a).** ADR 0060 D7 and the `V64` entry of CLAUDE.md say that a later version is
  proposed through the lifecycle, never by migration. `V66` was a recorded exception (Q16).
- **Constraint:** `V68`'s `approve_pack_version` refuses a start on or before a bound tenant's
  business date, and versions may not leave a gap. Version 2 starts on 2027-01-01. So **a new value
  can never apply to a past date**. This is why A3 and B7 read the policy at a current date.
- **Publication:** the verified Kenyan `financial_year_start`, `reserve_transfer_min_of_surplus` and
  `required_classification_schemes` are published together, in one version 3 per pack, after #524
  and #525, and after the sources are verified. Two platform people are needed. The runbook is
  written in #525.
- **Tests** add the new keys through a test-only pack version. They never change a seeded row.
- Reporting lines and templates are not parameters. They are migration-seeded reference data (#525).
- **Cost if wrong: low.**

### B1. Facts carry no branch (#519)

`FinancialFact` is `(code, amount, positionReference, functionalPerUnitRate)` today, and a rule leg
has no branch. So nothing says which branch a leg belongs to.

- **Options:** (a) `FinancialFact.branchId`; (b) an origin or counterpart marker on the rule leg;
  (c) a separate list of counterpart facts.
- **Choice: (a).** `branchId: UUID? = null`. Null means the posting's own branch. All legs of a fact
  take its branch. A cross-branch rule uses one fact per branch side, for example
  `WITHDRAWAL_PAID` at the teller's branch and `WITHDRAWAL_CHARGED` at the member's branch.
  `PostingRulePolicy.requireCanBalance` already admits two one-sided facts. No rule schema changes,
  and more than two branches work.
- Naming the originating branch explicitly is normalised to null before hashing. The fingerprint
  marker is `3` plus the branch id, only when present (B2).
- **Limits:** a cross-branch posting must originate in a branch, and a counterpart is always a
  branch, never head office. Refused: `accounting.inter_branch_origin_required`. `OPENING` may
  include head office, so this limit does not apply to it (B4).
- **Cost if wrong: low.** The field is optional.

### B2. Inter-branch algorithm and what stays unchanged (#519)

Before the claim, in `PostingEngine.post`, only structural checks: read the branches from the
facts. If there is more than one, refuse any entry type but `STANDARD` and `REVERSAL` (a group
reversal, #519); `OPENING` joins the admitted types when #520 builds it. For `STANDARD`, refuse a
posting with no originating branch (`accounting.inter_branch_origin_required`).

Then, inside `PostingEngine.postNew`, which runs for a new claim only, and before any lock or
write: for `STANDARD`, require `journal.post_inter_branch` at the originating branch. This is the
first `journal.*` check on product postings. It is not made before the claim, because a faithful
retry of a committed posting must replay after the permission is revoked (ADR 0023: the claim comes
first). A replay writes nothing.

A group reversal follows the same rule. `JournalReversalService.reverse` finds a replay of a
reversal before its new-group check, so a faithful retry of a committed group reversal still
replays after `journal.post_inter_branch` is revoked, and a new group reversal is refused 403. A
group reversal needs no `INTER_BRANCH` account, because it adds no balancing line (review of #519,
verdicts a and c).

A posting across branches must carry a leg of its own in the origin. A rounding leg (V55, ADR 0057)
sits in the origin but does not satisfy that rule: a posting whose facts are all in a counterpart
branch, with only a rounding residue in the origin, is refused `accounting.inter_branch_origin_required`,
the same refusal an origin with no leg gets (review of #519, M9).

1. Resolve the legs. Each gets a `branchId`.
2. If there is more than one branch, an `ACTIVE` `INTER_BRANCH` account must exist, or 409
   `accounting.inter_branch_account_missing`.
3. Lock the counterpart branches `FOR SHARE`, in ascending id, with the origin. Each must be
   postable. No session match applies to counterparts.
4. The `INTER_BRANCH` account id joins the existing ascending-id account lock set.
5. Convert, check the declared rates, and apply the FX-rounding rule over **all** legs together, as
   today. The derived rounding line belongs to the originating branch.
6. `SettlementCarrying.restate` runs per leg branch. The realised line takes that leg's branch. The
   test "one flagged line per account" becomes "per account and branch".
7. The whole request must balance in functional terms. This is the existing check.
8. Split by branch. For each branch with a functional net `D - C` that is not zero, append one
   `INTER_BRANCH` line of `|D - C|`, in the functional currency at rate 1, on the opposite side.
   A net of zero gets no line. The nets sum to exactly zero, so the account nets to zero per
   request and per date.
9. Write the origin's journal first, then the others in ascending branch id. Each has its own
   header, `line_count`, totals and entry number.

| Existing mechanism | Effect |
| --- | --- |
| `V40` and `V50` line agreement key | Unchanged: each journal has one branch |
| `V46` balance at commit | Unchanged: each journal balances alone |
| `V48` header currency | Computed per journal after the split |
| FX-rounding bound | Judged **once on the whole request**, before the split. It is not judged per journal, because a half without its rounding line can be off by the residue |
| `V57` realised FX | Per branch, in step 6 |
| Daily balance and trial balance | Unchanged; they are keyed by branch already |
| At least two lines per journal | Always true: a branch with one leg has a non-zero net and gets the second line |

- **Proofs:** the header-versus-lines proof and the realised-FX proof read one journal at a time,
  so they stay valid. `journal-realised-fx.sql` must accept a journal whose restated line is
  balanced by an `INTER_BRANCH` line. That is added as a test case.
- **Fingerprint:** after a fact's existing fields, marker `3` plus the branch id, only when present.
  After all facts, marker `4` plus the mapping set id, only when present. Existing requests keep
  their digests, as the `RATE = 2` precedent does. Golden-digest tests pin this.
- **Group reversal (`JournalReversalService`):** naming any journal resolves to the primary. The
  advisory lock and the source reference use the primary (`reversal:<primary>`), so existing
  references do not change. One reversal request posts one mirrored `REVERSAL` journal per group
  journal. The `INTER_BRANCH` lines are mirrored like the rest, all on one date, not before the
  originals. The session branch must be the primary's. Counterpart branches must be postable.
  `journal.post_inter_branch` is also required for a group. The authority limit is checked against
  the largest single journal total in the group. A group with any already-reversed journal is
  refused whole.
- **Net-zero check (narrowed by R5):** `docs/operations/sql/inter-branch-net-zero.sql` returns the
  tenant's net on the account, and each request in a posting-date range whose net is not zero. The
  proof sweep reads the requests posted in its window and reports them through
  `AccountingTelemetry`; it never reads the tenant total. Every period close, after the FX guard,
  proves the whole balance: it refuses with 409 `accounting.inter_branch_not_zero` when the
  account's tenant-wide balance at the period's last day is not zero. The guard passes when no such
  account exists.
- **Options considered:** judge the FX-rounding bound per journal (rejected, see the table);
  judge it once on the whole request before the split (chosen).
- **Cost if wrong: high.** It touches the posting core. It is built with the
  `FinancialTransactionAtomicityFixture` probes for a two-branch posting and its reversal.

**Rulings of the #519 build (dated 2026-12-22).** Each is recorded in the ERD's "E1" section too.

- **R1. Null is the origin.** `PostingLeg.branchId` and `FinancialFact.branchId` null mean the
  request's own branch, which is the context's branch and null for head office. An explicit origin
  is normalised to null before hashing and in the resolved legs, so both spellings give one digest
  and one journal. Cost if wrong: low.
- **R2. The origin must have a leg.** A standard posting across branches whose legs all name other
  branches would have no primary journal. It is refused 422
  `accounting.inter_branch_origin_required` after resolution, inside the posting's own transaction,
  so nothing is left behind. Added to B1's limits.
- **R3. The branches written are those of the resolved legs.** The branches checked before the
  claim are those of the facts, plus the origin. A resolved leg that names a branch outside that
  checked set is a `check()` failure: a rule's legs take their branch from its facts only, so this
  is a programming error, not a 4xx.
- **R4. `PostingReceipt.lineCount` is the total over all the request's journals.** A single-branch
  posting has one journal, so its count does not move.
- **R5. The sweep proves requests in its window; the close guard proves the whole balance.** See
  the net-zero check above. Narrows B2. Cost: low.
- **R6. Lineage shows the journal asked for.** `findBySource` and the source-entity page show the
  primary (the lowest entry number of the request). `findByJournal` shows the journal named. No
  sibling list is added to the lineage API.
- **R7. A version preview names no origin.** It does not apply the origin refusals (head office,
  or no leg in the origin), which only a dry run and a posting can judge: facts naming every
  branch may name the origin among them. It still reports a missing `INTER_BRANCH` account.
- **R8. A rule may settle one account from several facts.** Submission and approval refuse two
  flagged legs on one account only when they draw on one fact, since a fact has one branch. Legs
  of different facts may be of different branches. The engine still refuses, at posting, two
  settlement lines for one account and branch (`accounting.settlement_lines_not_combined`).
- **R-REVIEW (review of #702, overrides the earlier text where they differ).** The
  `journal.post_inter_branch` check runs only for a new claim, at the start of `postNew`, before any
  lock or write. `admit` before the claim keeps the structural checks only. So a faithful retry of
  a committed posting replays after the permission is revoked, and a new source reference is
  refused 403. This is the text of B2 above.

### B3. Set coverage is checked by the product, not by the set (#518)

Roles belong to different products. A deposit set would be refused for lacking `PRINCIPAL`, so no
set could be approved once two products exist. A rule has no product or source module
(`PostingRuleSelector(eventCode, productClass, currencyCode)`), so accounting cannot tell which
rules a set serves.

- **Options:** (a) scope the set by `product_class`; (b) the product names its event codes when it
  activates; (c) one tenant-wide set.
- Option (a) fails, because a rule with a null product class matches every set. Option (c) removes
  the reason for sets.
- **Choice: (b).** Set approval validates what the set contains (A6). A product calls
  `AccountMappingSets.requireCovers(organisationId, mappingSetId, eventCodes, productClass, date)`
  when it activates a product version. It refuses with `accounting.mapping_role_missing`, naming
  the roles. Posting refuses the same way.
- An approved set is **immutable**. A change is a new set, and the product re-points to it.
  States: `DRAFT`, `PENDING_APPROVAL`, `APPROVED`, `RETIRED`, `CANCELLED`. A return to draft by a
  checker needs a reason.
- `posting_request` gains `gl_account_mapping_set_id`, written in the claim `INSERT` and null for a
  posting without a set. It has no `UPDATE` grant. This table change is not in the epic.
- `GlAccountDeactivationPolicy` refuses to deactivate an account that an `APPROVED` set names
  (`accounting.gl_account_referenced_by_mapping_set`), next to `requireNotReferencedByApprovedRule`.
- **Cost if wrong: low.**

### B4. Opening batches (#520)

- **Per tenant, not per branch.** A branch's share of a tenant's opening trial balance normally
  does not balance on its own. So a line carries `branch_id` (null is head office). The batch must
  balance in total, and the engine derives the `INTER_BRANCH` lines (B2). **So #520 depends on
  #519.**
- **Primary journal:** the opening's posting request has a null branch. Its primary is the
  head-office journal when the batch has head-office lines, otherwise the journal of the lowest
  branch id. It is written first.
- For `OPENING`, `journal.post_inter_branch` is not required. `opening_balance.approve` is the
  authority.
- **Approval posts.** A separate `APPROVED` state is one in which an approved batch can go stale.
  Manual journals and the year-end close have no such state.
- **Once per tenant.** A partial unique index allows one row per organisation with status in
  `DRAFT`, `PENDING_APPROVAL` or `POSTED`. Any journal that is not an `OPENING` or a reversal of one
  refuses the batch with 409 `accounting.opening_after_first_journal`. No extra lock is taken. At
  `SERIALIZABLE`, both sides update the tenant's `JOURNAL` counter row, so a race fails with 40001,
  and the retry sees the other journal.
- **Correction before trading:** `POST` to the reverse route, under `opening_balance.reverse`. It is
  break-glass, needs a reason, and the reverser is not the approver. It reverses the journals dated
  the opening date, and sets `REVERSED`. The reversal journals keep the entry type `REVERSAL`. The
  route passes the engine an internal flag that waives the backdate break-glass and the
  session-branch match for this act only, because `opening_balance.reverse` is its authority.
  `REVERSAL` itself never joins `postsOnItsOwnAuthority`. The period holding the opening date must
  still be `OPEN`, and every branch postable. Then a new batch can be made. After trading starts,
  corrections are manual journals. Retained earnings and reserves then have no correction path
  (A7), so the maker must get them right.
- **Import:** a CSV of at most 2,000 lines, parsed inside the request. It travels in a JSON field,
  `csv`, beside `row_version` (#520 ruling 2). Any row error refuses the file, with row numbers.
  There is no JobRunr job and no staging table. The engine has no line cap of its own. 2,000
  matches the year-end close's per-scope cap (`YearEndCloseService`'s `MAX_ACCOUNTS_PER_SCOPE`). A
  manual journal is capped at 200, so openings need their own route and bound.
- **Rates:** each foreign line declares its rate, and the service computes the functional amount,
  as manual journals do. The reference-rate tolerance does not apply (`checksDeclaredRates` is
  `false`). A residue is an explicit `FX_ROUNDING` line under the existing bound.
- **Income and expense:** a go-live in mid year may open year-to-date income and expense. The
  year-end close clears them.
- **FX results:** `OPENING` is admitted on the `FX_REVALUATION` and `FX_REALISED` accounts, so the
  opening trial balance can reproduce the source's year-to-date FX results. It is admitted through
  an approved batch only; manual journals and posting rules stay refused. Such a line is in the
  functional currency and is not derived by the engine, so #520 also leaves `OPENING` journals out
  of the realised-FX proof (`docs/operations/sql/journal-realised-fx.sql`).
- **Control accounts:** the `OpeningSubledgerDetail` port sits in the accounting API package.

  ```kotlin
  interface OpeningSubledgerDetail {
      val kind: ControlSubledgerKind
      fun totals(organisationId: UUID, batchId: UUID): List<OpeningDetailTotal>
  }
  // Amended by #557 (ADR 0064 S7): the total names no account, since a class, branch and currency
  // name one, and `posted` and `reversed` tell the owner what the batch's transaction did.
  // OpeningDetailTotal(glAccountId, branchId?, currencyCode, signedAmount,
  //                    signedFunctionalAmount, itemCount)
  ```

  With no implementation for the kind, 422 `accounting.opening_subledger_detail_unavailable`. A
  mismatch by account, branch or amount, 422 `accounting.opening_subledger_detail_mismatch`. The
  totals are read again at approval. The journal line's sub-ledger reference is the batch id. A
  test-only provider proves the path.
- **Options considered:** per-branch batches (rejected: branch shares do not balance); an
  `APPROVED` state (rejected: it can go stale); a JobRunr import with a staging table (rejected:
  2,000 rows are small); opening control accounts into suspense (rejected, the epic's open
  decision 3).
- **Cost if wrong: medium.** Wrong openings show in the first trial balance, and they are reversible
  before trading starts.

### B5. D4 and D5 together: a savings and credit society cannot open its books with E1 alone

Member shares, deposits and loans sit on control accounts. Under D5 they cannot be opened until the
epics that own them provide detail. The other accounts do not balance without them, and suspense
was rejected.

**Corrected at the gate (2026-12-23).** The first text said "E2 to E4". The sub-ledgers belong to:
E3 (#551) for share capital, with E2 (#530) providing the members; E5 (#585) for member and savings
deposits; E6 (#603) for loan principal and accrued interest; and E6B (#621) for loss provisions and
interest in suspense. E4 (#566) owns teller cash and suspense and is outside the go-live scope, so
a tenant with a teller-cash balance cannot open that control account until E4 is built. In the
seeded charts vault cash is not a control account, but E4's epic (#566) plans tills plus vault to
equal `TELLER_CASH`: that conflict is E4's to settle. E5 also owns accrued interest payable. The
control kinds for member (BOSA) deposits, loss provisions and interest in suspense do not exist
yet. E5 and E6 also depend on parts of E4 (#569, #572, #575).
Under D4 the opening happens once, before any other journal. So **the opening batch can be posted
only when the product detail providers for that tenant exist**. This is by design, and it is not a
defect of #520. But it bears directly on the go-live date of about 2027-02-16.

- **Recommendation: keep D5.** The build order does not change.
- **Alternative**, only if the owner chooses to go live on the general ledger first: open member
  balances as totals on **non-control** migration accounts, then make a governed transfer to the
  control accounts as each product arrives. That is close to the suspense option already rejected,
  and it needs an `OPENING` transfer that E1 does not have.
- The owner's decision is Open item (a).

### B6. Classification rules (#521, #526)

- **Applicability:** `CASH_FLOW` applies to `ASSET`, `LIABILITY` and `EQUITY`. `EQUITY_COMPONENT`
  applies to `EQUITY`. `RETURN_LINE` applies to all five classes. Only `POSTABLE` accounts are
  classified. An income account has no equity component. The completeness report and the approval
  check use this rule.
- **Complete (as built, #521):** for `CASH_FLOW` and `EQUITY_COMPONENT`, the account's line; for
  `RETURN_LINE`, at least one return line. A line counts when it is of the pack in force and in
  its window.
- **Status (as built, #521):** an `INACTIVE` account may be reclassified and is in the
  completeness report. A `PENDING_APPROVAL` or `CANCELLED` account is not reclassified.
- **No pack (as built, #521):** nothing is classified, but an empty set still clears an account's
  rows, so that a draft is never stuck.
- **Return forms:** one account can appear on several forms. So "one line per scheme" cannot hold
  for `RETURN_LINE`. The key is the account, the scheme and the `statement_code`. For the other two
  schemes, `statement_code` equals the scheme name.
- **No effective dates on a classification.** A statement would need line history per account.
  Each account keeps one current row. Its history is the `configuration_change` log.
- **Who may change it:** a draft's classifications are part of the draft, and are approved with it.
  On an `ACTIVE` account, the change is single-step under `gl_account.update`, and it is recorded,
  as `is_monetary` and `balance_watch` are. No new permission is needed.
- **Cash flow sections:** `reporting_line.section` is `CASH`, `OPERATING`, `INVESTING` or
  `FINANCING`, for `CASH_FLOW` lines only. Net surplus comes from income and expense. The
  `REVALUATION` movement on `CASH` accounts is the "effect of exchange rates" line. `CLOSING`
  movements are excluded.
- **Pack change:** if a tenant changes pack, its classifications point at the old pack's lines.
  The completeness report then lists them as unclassified.
- **As built (#526, 2026-12-23):** the exchange differences of a revaluation, and of its
  reversal, are taken out of the surplus and of every non-cash line and shown once, as the effect
  on cash (a reversal takes the class of the journal it reverses). An appropriation moves equity
  to equity and is outside the cash flow; a later distribution in cash (E3, E5) must revisit
  this. A line's movement is the difference of the account's balances less its classed movements.
- **Options considered:** one line per scheme per account (rejected: fails for return forms);
  effective-dated classifications (rejected: it needs line history per account).
- **Cost if wrong: medium** for statement presentation. There is no ledger effect.

### B7. Appropriation as written could not run (#524)

- **As-of date:** W5 read the minimum "as of the year end". A new key is never in force at a past
  date (A9), so every early appropriation would fail. The minimum is therefore **read on the
  posting date**, at submission and again at approval, and `pack_version_id` is recorded.
- **Year before go-live:** a tenant that goes live in February 2027 holds its AGM for 2026
  afterwards, but has no 2026 closing journals. So `surplus_source` is:
  - `LEDGER`: the `RETAINED_EARNINGS` lines of `CLOSING` journals dated the year end, credit
    positive. It requires the final period to be `CLOSED` or `LOCKED`;
  - `DECLARED`: the maker states the figure. It is allowed only when the year end is on or before
    the posted opening batch's date.
- **Minimum:** net surplus times the percentage, rounded **up** to the functional minor unit. A net
  surplus of zero or less gives a minimum of zero. Refusal: 422
  `accounting.reserve_transfer_below_minimum`, with no amounts. The total of the lines may not
  exceed the tenant-wide retained-earnings credit (409
  `accounting.appropriation_exceeds_retained_earnings`).
- **Which balance:** closing journals are per branch, so retained earnings sits in branch scopes.
  An AGM decision, though, is for the society. So one head-office journal is posted (`branch_id`
  null). Branch views then show retained earnings before the appropriation. Tenant totals are right.
- **Lines** (missing from the epic's ERD): one `STATUTORY_RESERVE` line, then up to 20
  `RESERVE_TRANSFER` lines. A transfer goes to a postable, functional, non-control `EQUITY` account
  that is not `RETAINED_EARNINGS`. E3 and E5 widen `kind`.
- **States:** `DRAFT`, `PENDING_APPROVAL`, `POSTED`, `CANCELLED`, `REVERSED`. Approval posts. There
  is one `POSTED` per organisation and `year_end_date`. The posting date must be after the year end
  and on or after the AGM date. The journal does not post on its own authority: ordinary dating
  applies.
- **Reversal:** through its own route, under `journal.reverse`, with a reason, and not by the maker.
  Generic reversal is refused (`accounting.appropriation_journal_not_reversible`).
- **Reopen guard:** reopening the year's final period is refused while a `POSTED` appropriation
  names it (`accounting.fiscal_year_appropriated`). Approval locks that final period `FOR SHARE`
  before it reads the surplus. Reopening already takes the lock exclusively. The lock order is:
  the closed year's period, then the appropriation, then the posting's own locks.
- **Options considered:** the minimum as of the year end (rejected, see A9); one appropriation per
  branch (rejected: an AGM decision is for the society).
- **Cost if wrong: medium.**

### B8. Chart templates and adoption (#523)

- **Missing table:** `chart_template_adoption`. A maker-checker act needs a stored request.
- **Missing columns:** `chart_template_account` needs usage, contra, manual posting, monetary and
  balance-watch columns. The ERD's `is_postable` becomes `account_usage`.
- **Precondition:** no `gl_account` other than `CANCELLED` may exist. One adoption may be
  `PENDING_APPROVAL` or `APPROVED` per tenant.
- **On approval,** in one transaction, account by account and parents first: create it as a
  `DRAFT`, write its classifications while it is a draft, then take it through `SUBMIT` (actor:
  the maker) and `APPROVE` (actor: the checker) in the existing lifecycle. Classification is
  checked at account approval (D6, A5), so it cannot be written afterwards. A parent finishes
  before its child is created. So the transition logs and the `configuration_change` rows match
  hand-made accounts. The currency is the functional one. The bound is 500 accounts.
- **Names** are stored in the language the tenant chose, given in the request and one of the pack's
  languages.
- **Runbook warning:** a tenant with an approved account and no fiscal year has its business-date
  advance blocked (#437). The calendar must be materialised **before** the tenant adopts a chart.
- **The approval is the authority (as built, #523):** the maker's acts run while the checker is the
  caller, so the accounts are created, submitted and approved through entry points that reconcile
  no caller and check no permission, callable only from the adoption. `chart_template.adopt` and
  `.approve` therefore do not require `gl_account.create` or `gl_account.approve`. Every person rule
  of the chart services still holds. The template is checked against the tenant's pack at the
  request and again at the approval.
- **The maker's audit rows** (create, classify, submit) name the maker as `actor_user_id` and are
  written in the checker's request: their IP address, user agent and request id are the checker's,
  and `actor_external_subject` is `NULL`, since it is stored only for the authenticated caller.
- **Options considered:** a hand-built chart is still possible, and remains so.
- **Cost if wrong: low.** A tenant can still build its chart by hand.

### B9. Build order in wave 2

#518, #519 and #520 all change `PostingEngine`, `PostingCommands`, `PostingFingerprint` and the
entry-type and designation CHECKs. In parallel they would conflict.

- **Choice: a stack.** #518, then #519, then #520. Each branch must compile and pass
  `./gradlew qualityGate` on its own base.
- #521 and #522 are independent lanes. #522 is merged before #521, because both add
  `regulatory::policy` to accounting's dependencies.
- Each later rebuild of `chk_journal_entry_type` or `chk_gl_account_designation` lists every value
  on `main` at that time, not only the values this record names.
- **Cost if wrong:** wave 2 is slower, because the three lanes wait on one another. Parallel lanes
  would cost more in conflicts.

## Also stated

- ADRs 0049 and 0059 are Accepted and built (#370). ADR 0059 lists six owner questions. Questions
  1 to 5 take option A. Question 6, the start date, has no options and is a scheduling matter. The
  epic's "three questions" is out of date. ADR 0049 owner decision 6 is superseded in part by A7.
- W4 stands. Its "#519 adds the inter-branch check" applies to every period close, not only the
  final one (W4, D10).
- Every new financial write is registered in `FinancialTransactionAtomicityFixture`: cross-branch
  postings, group reversal, opening batches, opening reversal, appropriation and its reversal.
  A product-facing path also proves `assertDuplicateAppliesOnce`.
- Audit rows of these acts carry ids, counts and dates only, through `AccountingAuditCommands`. No
  free text reaches `audit_event`.
- Every new accounting route is `@IdempotentMutation(transaction = SERIALIZABLE)`.
- Every new entry type answers both compile-time policies,
  `LegConversionPolicy.boundsFxRoundingLine` and `DeclaredRatePolicy.checksDeclaredRates`.
- No market logic enters accounting. Pack values (the financial-year start, the reserve minimum and
  the required schemes) come only through `RegulatoryPolicy`.
- A dated note is due on ADR 0060 D6 with #521, recording `packId` on `PolicySnapshot`. This record
  does not edit ADR 0060.
- The permissions are pre-assigned in the block `41000000-…` (`…038` to `…050`). Each branch
  re-checks `main` before it takes its number.
- The ERD's "Tables deliberately not created" entry for `account_mapping` is not reversed. The
  mapping set is the one role indirection and not a second mechanism (D2).

## Consequences and risks

- **Posting core.** B2 changes `PostingEngine` on the path of every posting. The cost is high, so
  the change ships with the atomicity probes and the golden-digest tests.
- **Go-live.** The go-live date depends on the product providers of B5 (Open item (a)). A savings
  and credit society cannot open its member balances until its product providers exist, and a
  general-ledger-first start is an owner choice.
- **Statutory values.** Until the values are verified and published (A9), the calendar, the reserve
  and the required schemes are either permissive or refused. This is the intended failure mode,
  and it is not a silent default.
- **Retained earnings.** After A7 nothing but a reversal can change retained earnings by hand. A
  prior-year error needs a reopen or a correction in the current year.
- **The epic's ERD diagram.** Where the diagram and the table definitions differ (for example
  `gl_account_classification`), the table definitions govern. The ERD section says so.
- **Owner-decided permissions.** `journal.post_inter_branch` goes only to administrators. The
  product epics give it to their teller roles.
- **Schema churn.** `chk_journal_entry_type` and `chk_gl_account_designation` are rebuilt more than
  once. Each rebuild must list every value on `main` at that time.
- **Reporting-line changes.** A9 treats reporting lines as migration data, not as parameter
  versions. So a change to a line is a migration. The owner should know this before a pack changes.

## Reporting lines after #521

**Accounts follow a replaced line (owner decision).** D7 makes each change to a line a new dated
row. A replacement is the row with the same pack, scheme, `statement_code` and `line_code`. A
classification keeps the id it was written with and is resolved when it is read: it counts, is
reported and is returned as the row of that code in force on the business date. This holds in the
completeness report, the check at submission and approval, and the classification reads. Nothing
is written to the tenant's rows. A line ended with no row of its code in force leaves the account
unclassified.

A migration that **changes or merges line codes** therefore repoints the affected
classifications itself, with their change rows: resolution follows the code and nothing else. A
change of pack is not covered: the accounts are unclassified against the new pack.

**Closed by #525.** `V75` seeds the lines of the four packs, `RETURN_LINE` is not an allowed value
until a return line exists, and the runbook (`docs/operations/publish-classification-schemes.md`)
checks the lines before the key is proposed (A5). A migration that adds a pack seeds its lines, and
one that ends a line leaves a replacement of the same code. One that changes or merges line codes
also rewrites `chart_template_account.classifications` of the pack's templates.

**Manual journals beside a control (owner decision, #525).** The listed Tanzanian accounts seeded
beside a control account (`100010` to `100012`, `200016` to `200019`, `300006`) allow manual
journals, so that an opening balance put there by mistake can be moved off.

## Open for the owner

**(a) A savings and credit society cannot open its books until its product providers exist.** D4
and D5 together mean that member shares, deposits and loans cannot be opened in the general ledger
until their epics provide sub-ledger detail (B5). The go-live of about 2027-02-16 depends on this.
The alternative was to open member balances on non-control migration accounts and make a governed
transfer later, which needs an `OPENING` transfer that E1 does not have.
**Outcome (owner, 2026-12-23): keep D5.**

**(b) Nothing creates a platform administrator in a new production database (O13).** A new
production database starts with the bootstrap memberships of #477 (`local.admin` and
`local.checker`) as active tenant administrators. The check that refuses such a start needs a
platform administrator to deprovision them, and no migration creates one.
**Outcome (owner, 2026-12-23): a start-up setting creates the first platform administrator. #719
delivers it, last in E1; until then it is an open go-live condition.**

**Built (#719).** `finaxis.security.first-platform-administrators.subjects` names one or two
Keycloak subjects, with these rulings:

- **R1.** Only the `sub` claim names a person.
- **R2.** It runs after every start-up refusal and never refuses a start.
- **R3.** An administrator exists only when settled: `ACTIVE` assignment, user and membership, and a
  live identity link. A bootstrap identity never counts.
- **R4.** It works again when no settled administrator remains, for new identities only.
- **R5.** One refused identity stops the whole run.
- **R6.** Subjects are lower-case UUIDs.
- **R7.** The rows are inserted directly, not through the lifecycle FSMs: there is no transition-log
  row for the creation, and the audit row is the record.
- **R8.** The issuer is recorded in the audit row, not configured a second time.

The limits are in [production hardening](../security/production-hardening.md), "First platform
administrators". Replacing a second administrator is #748.

**(c) Legal values are not verified.** The Kenyan financial year end (31 December, Sacco Societies
Act s.39) and the statutory reserve minimum (at least 20% in Tanzania under GN 675 reg 21; one
fifth of net surplus in Kenya under the Co-operative Societies Act s.47 and Rules r.37) were found
by research. The Kenyan Rules were read from a non-official copy. None of these is in a pack, and
nothing in this record treats them as approved.
**Outcome: still unverified. The reserve minimum is carried by #733 and by the readiness report's
go-live conditions; the year end has no issue and is listed in that report's known limits.**
