# Share Schema

This document is the database-design authority for epic #551 (E3 Shares and shareholding).
[ADR 0064](../adr/0064-member-share-capital-and-dividends.md) records the decisions (D1-D13),
workflows (W1-W6) and design points (S1-S22) it implements. ADR 0064 is **Accepted**, with its
refresh of 2026-12-25 proposed, except what the owner decided that day. Only "Products (#553)" is
built.

Each sub-issue transcribes its tables. If implementation proves a change is required, change this
document (and ADR 0064 where a decision moves) first, then write the forward-only migration.

## Conventions

| Shorthand | Meaning |
| --- | --- |
| **STD** | `id UUID PK DEFAULT uuidv7()`; `guid UUID NOT NULL DEFAULT uuidv7()` unique; `created_at TIMESTAMPTZ NOT NULL`; `created_by UUID` null; `updated_at TIMESTAMPTZ NOT NULL`; `updated_by UUID` null; `row_version BIGINT NOT NULL DEFAULT 0 CHECK (>= 0)` |
| **APP** | `id`, `guid`, `created_at`, `created_by` only (append-only) |
| **TENANT** | `organisation_id UUID NOT NULL` FK `organisation (id)`, and `UNIQUE (organisation_id, id)` |
| **FK(x)** | Composite `(organisation_id, x_id)` to the target's `(organisation_id, id)` |
| **DECISION** | `proposed_by UUID NOT NULL`, `proposed_at TIMESTAMPTZ NOT NULL`, `decided_by UUID`, `decided_at TIMESTAMPTZ`, `decision_reason TEXT`, `self_approved BOOLEAN NOT NULL DEFAULT FALSE`, with the five `CHECK`s below |
| Money | `NUMERIC(23, 6)`, the ledger's type |

**DECISION's checks:** decided exactly when not `PENDING`; the decider of a rejection is not the
proposer; `self_approved` is true exactly when an approval's decider is the proposer, which the
service allows only while the tenant has switched the second person off (S19); a withdrawal is the
proposer's; a reason of 1-500 characters, not only spaces, exactly when `REJECTED`. `self_approved`
is among the decision columns of every grant below.

Rules for every table:

- The application role gets what each table states, after a `REVOKE ALL`. Nothing grants `DELETE`,
  `TRUNCATE`, `REFERENCES` or `TRIGGER`, except `DELETE` on `share_opening_line` and
  `dividend_product_rate`. Each table is
  listed in `NarrowedTablePrivileges` and `ApplicationRolePrivilegesTests`.
- Actor columns have no foreign key: the record outlives the actor (`V47`).
- No trigger (ADR 0024).
- No member name, number or reason text in an audit row, log, metric or job argument. Refusals never
  state an amount.
- No table holds a journal line or a GL account. A movement names its journal by id only.

## Entity relationships

```mermaid
erDiagram
    share_product ||--o{ share_product_version : "terms"
    gl_account_mapping_set ||--o{ share_product_version : "posts through"
    share_product ||--o{ share_account : "held as"
    member ||--o{ share_account : "owns"
    share_account ||--|| share_balance : "position"
    organisation ||--o{ share_capital_total : "paid up"
    share_account ||--o{ share_movement : "moves"
    share_movement }o--|| journal_entry : "posted as"
    share_movement |o--o| share_movement : "reverses"
    share_movement ||--o{ share_reversal : "asked to reverse"
    share_account ||--o{ share_transfer : "from or to"
    share_account ||--o{ share_offset : "set off from"
    opening_balance_batch ||--o{ share_opening_line : "detailed by"
    share_account ||--o{ share_opening_line : "opens"
    surplus_appropriation ||--o{ dividend_declaration : "funds"
    dividend_declaration ||--o{ dividend_product_rate : "pays at"
    share_product ||--o{ dividend_product_rate : "earns"
    dividend_declaration ||--o{ dividend_allocation : "allocates"
    share_account ||--o{ dividend_allocation : "earns"
```

## Products (#553)

### `share_product`

STD, TENANT. What never changes about a product. It has no status: a product can be used while one
of its versions is in force (ADR 0064 S11).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `code` | `TEXT` | no | `^[A-Z][A-Z0-9_]{0,19}$`, with no hyphen (S22); `uq_share_product_code (organisation_id, code)` |
| `name` | `TEXT` | no | 1-200, not only spaces |
| `share_class` | `TEXT` | no | `COMPULSORY`, `VOLUNTARY` |
| `currency_code` | `CHAR(3)` | no | The functional currency (S3); `^[A-Z]{3}$` |

Privileges: `SELECT, INSERT`, and `UPDATE (updated_at, updated_by, row_version)`, which the row
lock needs.

### `share_product_version`

STD, TENANT, DECISION. Proposed whole and never edited (S11).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `share_product_id` | `UUID` | no | FK(share_product) |
| `version_number` | `INTEGER` | no | `> 0`, unique per product |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED` |
| `par_value` | Money | no | `> 0` |
| `minimum_paid` | Money | no | `>= 0`; not below the by-law `minimum_share_capital` for `COMPULSORY` (service rule, S4) |
| `transferable` | `BOOLEAN` | no | |
| `refund_rule` | `TEXT` | no | `AT_EXIT`, `NEVER` |
| `seizable_on_default` | `BOOLEAN` | no | |
| `mapping_set_id` | `UUID` | no | FK to `gl_account_mapping_set` |
| `regulator_approval_reference` | `TEXT` | yes | 1-200; required by the pack for an increase (S3) |
| `effective_from` | `DATE` | no | |
| `effective_to` | `DATE` | yes | `>= effective_from`; set when `SUPERSEDED` |

| Constraint or index | Definition |
| --- | --- |
| `ex_share_product_version_no_overlap` | GiST exclusion on `(share_product_id, daterange(effective_from, effective_to, '[]'))` where `APPROVED` or `SUPERSEDED`; `extensions.gist_uuid_ops` |
| `uq_share_product_version_pending` | Unique `(organisation_id, share_product_id) WHERE status = 'PENDING'` |

Privileges: `SELECT, INSERT`, `UPDATE (status, effective_to, decided_by, decided_at,
decision_reason, self_approved, updated_at, updated_by, row_version)`. The terms cannot be
rewritten.

### As built (#553)

`V101__share_products.sql` transcribes both tables, with `share_product.view` (`VIEW`, `LOW`,
`44000000-…-001`), `share_product.propose` (`MUTATION`, `MEDIUM`, `…002`) and `share_product.approve`
(`MUTATION`, `HIGH`, `…003`), held by the administrators only (`V23`'s rule).

The service adds what no `CHECK` can state, at proposal and again at approval
(`ShareTermsPolicyChecks`):

- The start is from the business date to one year after it, and after the approved version's.
- The amounts fit the currency's minor unit.
- The pack's three share keys bound the terms on the start date (S3). A key is read only when a term
  needs it.
- A compulsory product's `minimum_paid` is not below the by-law `minimum_share_capital` (S4).
- The mapping set is `APPROVED` and holds every role of the events the terms allow (S10).

The tenant setting `require_maker_checker_for_share_products` (on unless stored `false`, read under
the organisation row `FOR SHARE`) decides whether the proposer may approve. Off, a proposer who holds
`share_product.approve` may; the row records `self_approved` and the audit row is `HIGH` with
`selfApproved` (S19). A proposer never rejects their own version: they withdraw it.

The product's `FOR UPDATE` lock serialises proposals. An approval locks the pending version, the
approved one, then the business date.

## Accounts and movements (#554)

### `share_account`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `share_product_id` | `UUID` | no | FK(share_product); `uq_share_account_member_product (organisation_id, member_id, share_product_id)` |
| `branch_id` | `UUID` | no | FK(branch); the member's home branch when the account opened; never changed (S17) |
| `account_number` | `TEXT` | no | 1-61, unique per tenant; the register's share number, `<member number>-<product code>` (S22) |
| `status` | `TEXT` | no | `OPEN`, `CLOSED` |
| `opened_on` | `DATE` | no | Business date |
| `closed_on` | `DATE` | yes | Set exactly when `CLOSED`, `>= opened_on` |
| `buildup_starts_on` | `DATE` | yes | The first payment's date; set with the first movement in, for `COMPULSORY` products only (S15) |
| `dividend_payout_route` | `TEXT` | yes | `SAVINGS`, `CASH`, `REINVEST`, `PAYABLE`; null means the by-law default (S9) |

Privileges: `SELECT, INSERT`, `UPDATE (status, closed_on, buildup_starts_on, dividend_payout_route,
updated_at, updated_by, row_version)`.

### `share_balance`

The sub-ledger position. Key `(share_account_id)`, so no `id`; it has `guid`, the audit columns,
`row_version` and `organisation_id`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `share_account_id` | `UUID` | no | PK; FK(share_account) |
| `paid_amount` | Money | no | `>= 0` |
| `last_movement_on` | `DATE` | yes | |
| `last_movement_id` | `UUID` | yes | FK(share_movement) |

`full_shares` in the epic's ERD is **not stored**: it depends on the par value in force on the day
asked, so it is computed on read (D2). Privileges: `SELECT, INSERT, UPDATE`. Only the movement
service writes it, and it can be rebuilt from movements.

### `share_capital_total`

Key `(organisation_id, currency_code)`, so no `id`; it has `guid`, the audit columns and
`row_version`. One row per tenant and currency, locked first by every movement (S2, S12).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `organisation_id` | `UUID` | no | Tenant |
| `currency_code` | `CHAR(3)` | no | |
| `paid_amount` | Money | no | `>= 0`; the sum of the tenant's `share_balance` rows |

Privileges: `SELECT, INSERT, UPDATE`.

### `share_movement`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `share_account_id` | `UUID` | no | FK(share_account) |
| `movement_type` | `TEXT` | no | `CONTRIBUTION`, `TRANSFER_IN`, `TRANSFER_OUT`, `REFUND`, `OFFSET`, `SEIZURE`, `REINVESTMENT`, `OPENING`, `REVERSAL` |
| `amount` | Money | no | Signed and not zero: positive for `CONTRIBUTION`, `TRANSFER_IN`, `REINVESTMENT`, `OPENING`; negative for `TRANSFER_OUT`, `REFUND`, `OFFSET`, `SEIZURE`; either for `REVERSAL` |
| `value_date` | `DATE` | no | The journal's posting date |
| `source_reference` | `TEXT` | no | 1-200; `uq_share_movement_source (organisation_id, source_reference, share_account_id)` |
| `journal_entry_id` | `UUID` | no | FK(journal_entry); the journal of the account's own branch (S17) |
| `reverses_movement_id` | `UUID` | yes | FK(share_movement); set exactly for `REVERSAL`; unique |
| `reason` | `TEXT` | yes | 1-500; required for `REVERSAL`; overwritten with a fixed text by erasure (S18) |

The account is part of the source's uniqueness because a transfer's two legs share one reference.
Index `(organisation_id, share_account_id, value_date, id)` serves statements and the weighted
average. Privileges: `SELECT, INSERT`, `UPDATE (reason)`, for erasure alone (S18).

### `share_reversal`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`. A request to reverse a
movement. While the tenant has the second person off (S19) the request and its approval are one step,
and the row is stored `APPROVED` with `self_approved`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `share_movement_id` | `UUID` | no | FK(share_movement); one `PENDING` per movement |
| `request_reason` | `TEXT` | no | 1-500; the reason of the `REVERSAL` movement |

Privileges: `SELECT, INSERT`, `UPDATE` on `status`, the decision columns, `request_reason` (erasure
alone, S18), `updated_at`, `updated_by` and `row_version`.

### As built (#554)

`V102__share_accounts.sql` transcribes the five tables, with `share_account.view` (`VIEW`, `LOW`,
`44000000-…-004`), `share_movement.post` and `share_movement.reverse` (`MUTATION`, `HIGH`, `…005` and
`…006`), held by the administrators only (`V23`'s rule). It narrows two grants further than the
tables above say: `share_balance` takes `UPDATE (paid_amount, last_movement_on, last_movement_id,
updated_at, updated_by, row_version)` and `share_capital_total` takes `UPDATE (paid_amount,
updated_at, updated_by, row_version)`, so neither changes whose it is.

- `ShareMovementService` is the only writer of a balance (`ShareLedgerRuleTests`). A movement, its
  journal, the balance, the total and the audit row commit together. The locks are the member, the
  tenant's total, then the account.
- A contribution posts the event `SHARE_CONTRIBUTION` with one fact, `SHARE_CAPITAL`, through the
  mapping set of the terms in force on its date. The tenant's posting rule names the accounts.
- `source_reference` is 1 to 150 characters for a contribution: the ledger's own key also holds the
  account's id in its 200. It is `<source>:<reference>` (#555): `officer` for the route, the module's
  name for the port `ShareContributions`. The same reference and amount replay; another amount is
  refused `accounting.posting_request_conflict`, and the reference of a reversed payment
  `shares.contribution_reversed`.
- The ownership cap (`max_share_ownership_percent`) counts every product of the currency. The by-law
  minimum is always allowed. A pack that states no cap refuses more than the minimum
  `regulatory.parameter_missing`, so a payment is never let through for want of a value.
- Only a `CONTRIBUTION` is reversible here, once, while the account still holds that much. #556 to
  #562 bring their own reversals.
- An account becomes `CLOSED` only when its member's exit is completed (#561,
  `ShareExitClearance.settle`), and only empty. Nothing reopens one.
- Erasure replaces the typed reasons with a fixed text and keeps the figures (S18); the access export
  lists the accounts and movements (`JooqSharePersonalData`).

## Transfers (#556)

### `share_transfer`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `from_account_id` | `UUID` | no | FK(share_account) |
| `to_member_id` | `UUID` | no | FK(member); the transferee's account may not exist yet |
| `to_account_id` | `UUID` | yes | FK(share_account); set on approval |
| `amount` | Money | no | `> 0` |
| `request_reason` | `TEXT` | no | 1-500 |
| `committee_minute_reference` | `TEXT` | yes | 1-200, not only spaces; set exactly when `APPROVED` (S20) |
| `committee_met_on` | `DATE` | yes | Set with the reference |

`to_member_id` replaces the epic's required `to_account_id`: the transferee may have no account
until approval opens one, and an applicant must be admitted first (S16). Privileges: `SELECT,
INSERT`, `UPDATE (status, to_account_id, request_reason, committee_minute_reference,
committee_met_on, decided_by, decided_at, decision_reason, self_approved, updated_at, updated_by,
row_version)`; `request_reason` is written again by erasure alone (S18).

### As built (#556)

`V103__share_transfers.sql` transcribes the table, with `share_transfer.request` (`MUTATION`,
`MEDIUM`, `44000000-…-007`) and `share_transfer.approve` (`MUTATION`, `HIGH`, `…008`), both
requiring `share_account.view` and held by the administrators only (`V23`'s rule).

- `ShareTransferService` asks and decides; `ShareMovementService` stays the one writer of a balance.
  The locks are both people in ascending id, the request, the tenant's total, then the accounts in
  ascending id.
- The event `SHARE_TRANSFER` takes two facts, `SHARE_CAPITAL_OUT` (what the tenant's rule debits)
  and `SHARE_CAPITAL_IN` (what it credits), each in its own account's branch. Accounts of one branch
  share one journal; two branches get one each, linked by the `INTER_BRANCH` account (S17).
- Both movements carry the source reference `transfer:<id>`. The tenant's total does not change.
- Every rule is judged at the request and again at the approval: the pack allows transfers, the
  terms in force are transferable, the member owes nothing, the account holds the amount and has
  held it for the pack's months, what stays is the required minimum, and the receiver stays inside
  the ownership cap. Only an applicant's admission may be missing at the request.
- The minimum kept is, for a compulsory product, the higher of the product's and the by-laws'; for a
  voluntary one the product's, or nothing. An `EXITING` member may give everything away.
- `MemberIndebtedness` is the port a lender implements (E6). Until one exists nobody is indebted.
- A member whose exit is under way may transfer a product that is not transferable, and one who has
  died is not held to the pack's months (#561). Both are read from the member's open exit
  (`MemberExits`).
- A transfer has no reversal: another transfer, with its own minute, gives the shares back.

**Limits.** A transfer is seen and decided at the branch of the giver's account. The platform does
not know which staff user is also a member, so it cannot refuse an approver who is a party; the
committee's minute is that control.

## Offsets (#558)

### `share_offset`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`. As built, the proposer's columns are
`requested_by` and `requested_at`: a lending module asks, no person proposes.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `share_account_id` | `UUID` | no | FK(share_account) |
| `offset_kind` | `TEXT` | no | `DEFAULT_SEIZURE`, `EXIT_NETTING` |
| `loan_reference` | `TEXT` | no | 1-100; an opaque id, the debt set off |
| `amount` | Money | no | `> 0` |
| `notice_given_on` | `DATE` | no | The notice of set-off (S5) |
| `approving_officers` | `JSONB` | no | A non-empty array of actor ids from the loan decision (SASRA 2.d) |
| `request_reason` | `TEXT` | no | 1-500 |

Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns, `status`, `request_reason` (erasure
alone, S18), `updated_at`, `updated_by` and `row_version`.

### As built (#558)

`V105__share_offsets.sql` transcribes the table, with 1 to 20 approving officers, and seeds
`share_offset.request` and `share_offset.approve` (`MUTATION`, `HIGH`, `44000000-…-009`, `…010`),
both requiring `share_account.view` and held by the administrators only (`V23`'s rule).

- The base-package port `ShareOffsets` is how a lending module asks for an offset and approves it,
  in the posting transaction that also moves the loan (S5). A person rejects or withdraws one at
  `/api/v1/share-offsets`, where nothing of the loan moves.
- The lender divides an approved amount into principal, interest and fees, which sum to it. The
  ledger has no line of zero and a rule posts all of its lines, so each part above zero is one
  posting of its own event (S10) and one movement, `SEIZURE` on default and `OFFSET` at exit, whose
  `source_reference` is `offset:<id>:<part>`.
- Each posting takes two facts: `SHARE_CAPITAL` (what the rule debits), in the account's branch, and
  `LOAN_PAID` (what it credits), under the loan's reference and in the loan's branch. Two branches
  get a journal each, linked by the `INTER_BRANCH` account (S17).
- An offset at exit asks for a member who is `EXITING` or `EXITED`. One on default asks for terms
  that let the product be seized and, for compulsory shares, a pack that still allows it.
- The grounds are judged at the request and the rules again at the approval, which also waits until
  the pack's `share_offset_notice_days` have passed since `notice_given_on`.
- The locks are the member, the request, the organisation, the tenant's total, then the account.
- An offset has no reversal: its journal belongs to the loan as much as to the shares, so a
  correction is the lender's.

## Opening detail (#557)

### `share_opening_line`

STD, TENANT. The per-member detail of a draft opening batch (S7).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `opening_balance_batch_id` | `UUID` | no | FK(opening_balance_batch) |
| `share_account_id` | `UUID` | no | FK(share_account); unique per batch |
| `amount` | Money | no | `> 0`, the paid amount |
| `first_paid_on` | `DATE` | yes | When the member first paid, if known; else the opening date counts (S15) |

Privileges: `SELECT, INSERT, DELETE`, and `UPDATE (updated_at, updated_by, row_version)`. Rows may
be deleted only while the batch is a draft (service rule). The `OPENING` movements are the lasting
record.

### As built (#557)

`V104` creates the table as above. An `OPENING` movement's `source_reference` is `opening:<batch id>`
and its `journal_entry_id` is the batch's journal of the account's branch; its reversal's is
`reversal:<movement id>`. A member without an account of the product gets one, dated the opening
date. Where the line says when the member first paid, the build-up (S15) and the time a transfer needs a
share to have been held (S20) count from that day. The lines are stated through
`/api/v1/share-openings`: a member's line is replaced on its own, and an account opened for a line
that is then removed stays, empty.

## Dividends (#559, #562, #564)

### `dividend_declaration`

STD, TENANT. #559. `DRAFT`, `PENDING_APPROVAL`, `APPROVED`, `POSTED`, `CANCELLED`, `REVERSED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `appropriation_id` | `UUID` | no | FK(surplus_appropriation); one declaration per appropriation that is not `CANCELLED` or `REVERSED` |
| `total_declared` | Money | yes | `>= 0`; the sum of the counting run's gross amounts, set by the computation, null before the first; not above the appropriation's dividend total from submission on (service rule) |
| `basis` | `TEXT` | no | `YEAR_END_BALANCE`, `WEIGHTED_AVERAGE` |
| `eligibility` | `TEXT` | no | `HOLDER_AT_YEAR_END`, `HELD_DURING_YEAR`; the by-law in force (S21) |
| `requested_run` | `INTEGER` | no | `>= computation_run`; the last run asked for. While it is ahead, the dividend is being computed |
| `computation_run` | `INTEGER` | no | `>= 0`; the run whose allocations count |
| `withholding_tax_percent` | `NUMERIC(7, 4)` | yes | Read from the pack at approval |
| `pack_version_id` | `UUID` | yes | The pack version the gates and rate came from |
| `bylaw_version_id` | `UUID` | no | The by-laws the basis came from |
| `regulator_approval_reference` | `TEXT` | yes | 1-200; required where the pack says so |
| `capital_evidence_document_id` | `UUID` | yes | FK(stored_object); the attested document, required from `APPROVED` on (#562) |
| `deducts_share_arrears` | `BOOLEAN` | yes | The by-law on the day of the approval; required from `APPROVED` on, as the tax and the pack version are (#562) |
| `return_reason` | `TEXT` | yes | 1-500; why a checker returned it, only while `DRAFT` or `CANCELLED` (#562) |
| `submitted_by`, `submitted_at` | `UUID`, `TIMESTAMPTZ` | yes | Both or neither |
| `approved_by`, `approved_at` | `UUID`, `TIMESTAMPTZ` | yes | The creator or submitter only while the switch is off (S19) |
| `self_approved` | `BOOLEAN` | no | True exactly when they are |
| `reversed_by`, `reversed_at`, `reversal_reason` | `UUID`, `TIMESTAMPTZ`, `TEXT` | yes | All set exactly when `REVERSED`; a reason of 1-500. Not once an allocation is `ROUTED` (S21) |

The epic's `fiscal_year_id` is dropped: the appropriation names the closed year, including one that
closed before go-live and has no fiscal year here. Privileges: `SELECT, INSERT`, and `UPDATE` on
everything except `organisation_id`, `appropriation_id` and the creation columns.

### `dividend_product_rate`

STD, TENANT. #559. The rate the meeting resolved for one product (S21).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `dividend_declaration_id` | `UUID` | no | FK(dividend_declaration) |
| `share_product_id` | `UUID` | no | FK(share_product); unique per declaration |
| `rate_percent` | `NUMERIC(7, 4)` | no | `>= 0`; of the amount paid |

Written only while the declaration is a draft (service rule). Privileges: `SELECT, INSERT, DELETE`,
and `UPDATE (rate_percent, updated_at, updated_by, row_version)`.

### `dividend_allocation`

STD, TENANT. #559. A recomputation inserts a new run; earlier runs stay.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `dividend_declaration_id` | `UUID` | no | FK(dividend_declaration) |
| `share_account_id` | `UUID` | no | FK(share_account); unique per declaration and run |
| `computation_run` | `INTEGER` | no | `> 0` |
| `basis_amount` | Money | no | `>= 0` |
| `gross` | Money | no | `>= 0`; the basis times the product's rate, rounded down (S21) |
| `withholding_tax`, `dues_deducted`, `arrears_to_shares`, `net` | Money | yes | All or none; each `>= 0`; they sum to `gross`. `arrears_to_shares` is above zero only where the by-laws say so (S21) |
| `payout_route` | `TEXT` | yes | The route taken, null while nothing was paid; `PAYABLE` when only unpaid shares were, and `net` is still owed (#564) |
| `status` | `TEXT` | no | `COMPUTED`, `POSTED`, `ROUTED`, `REVERSED` |
| `journal_entry_id` | `UUID` | yes | FK(journal_entry); set from `POSTED` on |
| `tax_journal_entry_id` | `UUID` | yes | FK(journal_entry); the journal of the batch's tax, null when it owes none (#562) |

Privileges: `SELECT, INSERT`, `UPDATE (withholding_tax, dues_deducted, arrears_to_shares, net,
payout_route, status, journal_entry_id, tax_journal_entry_id, updated_at, updated_by, row_version)`. The basis and gross
cannot be rewritten (S9).

### As built (#559)

`V106__dividend_declarations.sql` transcribes the three tables, widens
`chk_surplus_appropriation_line_kind` with `DIVIDEND` (at most one line, by
`uq_surplus_appropriation_line_dividend`) and seeds `dividend.view` (`LOW`, `44000000-…-011`) and
`dividend.prepare` (`MEDIUM`, `…012`). `dividend.approve` comes with the approval (#562).

- `shares` reads the appropriation through accounting's base-package port `AppropriatedDividends`,
  and answers `AppropriationDependants`, which refuses to reverse an appropriation that a live
  dividend rests on. Declaring takes the appropriation with `claim`, which writes its row, so
  a reversal whose snapshot is older than the dividend is retried and then refused.
- A draft takes its basis and eligibility from the by-laws in force on the business date, and asks
  the pack for `dividend_allowed_bases`. Computing it again reads both again.
- Asking for a run raises `requested_run` and publishes `DividendComputationRequested`; the outbox
  handler queues one job per declaration and run. The job writes a run whole or not at all, in one
  `REPEATABLE_READ` transaction, and only while the draft still asks for that run.
- A balance on a day is the sum of the account's movements valued on or before it, so a
  contribution recorded late counts from its value date. `basis_amount` is the balance of the year's
  last day, or the mean of the twelve month-end balances; `gross` is worked out from their sum in one
  division, so the mean's own rounding never reaches it.
- An opening movement valued after the first day a basis needs makes the year incomplete, and the
  declaration is refused.
- The total may pass what was appropriated while the dividend is a draft: the read shows what is
  left, negative included. It is refused at submission (#562).

### As built (#562)

`V108__dividend_approval.sql` adds the four columns marked above, the CHECKs
`chk_dividend_declaration_gates`, `chk_dividend_declaration_return` and
`chk_dividend_allocation_tax_posted`, their column grants, and `dividend.approve` (`HIGH`,
`44000000-…-013`, requires `dividend.view`).

- `DividendGates` is the one place that judges a dividend, at submission and at approval, under the
  locks of the appropriation and then the declaration.
- The approval publishes `DividendApproved`; its handler queues one job per declaration.
  `DividendBatchPosting` posts one batch in one `SERIALIZABLE` transaction: the journals and the
  allocations' amounts commit together. The batch is found by the allocations still `COMPUTED`, so
  a job that runs again posts only what is left.
- Journals carry no member and no branch: a dividend is the institution's.
- A reversal reverses every journal in one transaction and frees the appropriation.

### As built (#564)

No migration: `V102` holds the member's choice and `V106` the route taken.

- Asking for a payout publishes `DividendPayoutRequested`; its job pays each allocation in one
  `SERIALIZABLE` transaction: the journals, the shares and `ROUTED` with the `payout_route` commit
  together.
- What a payout works through is found by status: `POSTED` with something to pay, and `ROUTED` with
  `payout_route = 'PAYABLE'`, whose unpaid shares were paid and whose `net` is still owed. A payment
  that cannot be made writes nothing, so `ROUTED` always means that a member was paid.
- Unpaid shares are bought of a compulsory product, and every purchase debits the account the
  dividend's own journal credited (`AccountMappingSets.accountPosted`), or is refused.
- What becomes shares is a `REINVESTMENT` movement whose `source_reference` is
  `dividend:<allocation id>`, or `dividend-arrears:<allocation id>` for unpaid shares, so it is
  made once.

### Members behind with their shares (#560)

Nothing is stored (ADR 0064 S8). `ShareBuildupRules` works out who is behind from the by-laws, the
pack, the terms in force, `share_balance` and `share_account.buildup_starts_on`; the listing, the
reason `SHARE_BUILDUP_OVERDUE` on a member's standing and the nightly reminder all ask it.
`V107__share_buildup_message.sql` adds the default templates of `member.shares.overdue` only.

## Changes outside `shares`

| Object | Change | Issue |
| --- | --- | --- |
| `chk_surplus_appropriation_line_kind` | Admit `DIVIDEND`, at most one line per appropriation (a partial unique index) | #559 |
| `BylawParameterKey` | `minimum_share_capital`, then the keys ADR 0064 lists under "By-law keys" (code only) | as listed there |
| `TenantSettingCatalog` | The switches of ADR 0064 S19 (code only) | as listed there |
| `RegulatoryParameterCatalog` | The keys of ADR 0064 "Pack keys" (code only) | as listed there |
| `AccountRole` | `DIVIDEND_RESERVE`, `MEMBER_PAYABLE` (code only) | #553 |
| `member` base package | The eraser and export ports; then `MemberStandingContributor` and a paged list of admitted members (code only) | #554; #560 |

## Proofs

`docs/operations/sql/` gains the query for the sweep's new step (#557). For each tenant:

1. every `share_balance.paid_amount` equals the sum of its movements;
2. every `share_capital_total.paid_amount` equals the sum of its balances;
3. per currency, that total equals the `SHARE_CAPITAL` control balance, with its sign turned.

## Quoted clauses

Read on 2026-12-23, and Tanzania's s.41 on 2026-12-25. The regulations of the E0 seed keep their own
citations in [the regulatory schema](regulatory-erd.md).

| Text | Copy read |
| --- | --- |
| Tanzania, Cooperative Societies Act, 2013 (No. 6 of 2013) | `https://faolex.fao.org/docs/pdf/tan168824.pdf` (Act Supplement No. 1, 3 January 2014) |
| Tanzania, Cooperative Societies Act, Cap. 211 R.E. 2023 (s.45(2), (3)) | `https://elibrary.osg.go.tz/server/api/core/bitstreams/013d7fd9-22d6-40ca-a3bf-173d01bf2071/content` |
| Tanzania, GN 496 of 2014 | the copy the owner supplied |
| Tanzania, Cooperative Societies Regulations, 2015 (GN 272), 2018 (GN 223), and Act No. 1 of 2025 | TCDC's copies, supplied by the owner on 2026-12-25 |
| Tanzania, GN 675 of 2019 | `https://www.bot.go.tz/Publications/Acts,%20Regulations,%20Circulars,%20Guidelines/Regulations/en/2020031803513151.pdf` |
| Tanzania, Income Tax Act, Cap. 332 R.E. 2023 | `https://www.tra.go.tz/images/uploads/acts/The_Income_Tax_Act.pdf` |
| Kenya, Co-operative Societies Act, Cap. 490 | `https://pckamunya.co.ke/wp-content/uploads/2018/07/Co-operative-Societies-Act.pdf` (a copy of the 2012 revised edition) |
| Kenya, Co-operative Societies Rules, 2004 | `https://www.findevgateway.org/sites/default/files/publications/files/mfg-en-paper-kenya-the-co-operative-societies-rules-2004-2004.pdf` |
| Kenya, LN 95 of 2010 | `https://www.sasra.go.ke/download/sacco-society-regulations/` (SASRA's copy, as made) |
| Kenya, LN 82 of 2020 | the Tufts University copy cited in [the regulatory schema](regulatory-erd.md) |
| Kenya, Income Tax Act, Cap. 470, as at 1 July 2026 | `https://www.kra.go.ke/images/publications/Income-Tax-Act-2026.pdf` |

The Kenyan Act and Rules are copies of older editions; a current consolidation was not reachable.

**Tanzania**

- Act s.41(1): "A person shall not exercise the rights of a member unless he has paid fifty percent
  or more of the required shares, entrance fees and any other dues."
- Act s.41(2): "Without prejudice to the generality of subsection (1), the unpaid up shares shall be
  paid as may be prescribed in the by-laws of the society within a period of twenty four months from
  the date of payment of the initial shares."
- Act s.45(1): "No member other than a registered society shall hold more than one fifth of the
  share capital of any cooperative society."
- Act s.45(2): "A member of a registered society shall not transfer any share held by him or his
  interest in the capital of the society or any part thereof unless- (a) such a member has held such
  share or interest for not less than two years; (b) the transfer is made to the society or to a
  member of the society or to a person whose application for membership has been accepted by the
  Board; and (c) such a person has ceased to have the qualifications laid down in section
  20(2)(b)-(d)."
- Act s.45(3): "No transfer of a share or other interest shall be valid and effective unless- (a)
  such transfer and the name of the transferee has been registered on the directions of the Board of
  the society; (b) the valuation thereof has been done."
- Act s.45(4): "Notwithstanding the provisions of subsection (2) and (3), transfer of shares in
  Cooperative Financial Institutions shall be in accordance with the prescribed procedures."
- Act s.62: "A registered society shall have a charge upon the shares or interest in the capital and
  on the deposit of a member or past member and upon any dividend, bonus, or accumulated funds
  payable to or due from such member or past member to the society and may set off any sum credited
  or payable to a member or past member or towards payment of any such debt."
- Act s.76(2)(d): "no purchase of the shares of a member whose membership has been terminated by
  reason of any causes other than death shall be made except with monies available in the share
  transfer fund"; (e) the fund "shall not exceed ten per centum of the subscribed share capital";
  (f) "the amount paid therefore shall not exceed the par value of the share".
- Act s.71(1)(e): "a share shall not be redeemed except in accordance with the provisions of by-laws
  of the society where such by-laws allow such redemption and in which case the said by-laws shall
  also specify the minimum number of shares a member shall hold while is a member."
- Act s.76(2)(c): "no payment from the share transfer funds shall be made for the purchase of the
  share of any member who has terminated his membership without the consent of the Board".
- Act s.77(1): "No society shall pay a dividend or bonus or distribute any part of its accumulated
  funds before the balance sheet has been audited by a duly authorized auditor and approved by the
  general meeting of a relevant cooperative society."
- GN 272 of 2015 reg 2: "These Regulations shall apply to all cooperative societies covered under
  the Act except for cooperative financial institutions unless otherwise specifically provided in
  their respective Regulations."
- GN 675 reg 33(1): "A member may secure a loan by voluntary shares, savings, time deposits or
  goods"; reg 33(3)(d): "membership shares are not used as collateral for loan granted by SACCOS."
- GN 675 reg 22(2): "no payment of dividends or any other form of distribution from the net income
  shall be effected unless- (a) institutional capital and net institutional capital to total assets
  ratios meet the minimum requirement established; (b) the amount in the statutory reserve fund is
  adequate to cover accumulated SACCOS losses; (c) statutory reserve fund, bad and doubtful debt
  provision and share transfer fund have been set aside; and (d) prior approval of the general
  meeting and the Bank or Delegated Authority has been obtained."
- Income Tax Act s.54(1)(a): dividends "distributed by a resident corporation shall be taxed in the
  hands of the corporation's shareholders in the form of a final withholding tax"; First Schedule,
  dividends "of any other corporation – ten percent". A corporation is "any company or body
  corporate established, incorporated or registered under any law in force in the United Republic".

**Kenya**

- Act s.15: "No member, other than a co-operative society, shall hold more than one-fifth of the
  issued and paid-up share capital of any co-operative society."
- Act s.34: "A co-operative society shall have a first charge upon the share or interest in the
  capital and on the deposits of a member or past member, and upon any dividend, bonus or
  accumulated funds payable to a member or past member, in respect of any debt due from such member
  or past member to the society, and may set off any sum credited or payable to such member, or past
  member in or towards the payment of any such debt."
- Act s.46(3): "A co-operative society shall pay a dividend at such rate as may be recommended by
  the management committee and approved by the annual general meeting of the society."
- Rules r.10(1): a member "may transfer his share or shares in a co-operative society to any other
  member of the society or to any person whose membership of the society has been approved by the
  committee"; r.10(3): no transfer is valid "if made by a member indebted to a society whether such
  debt is due for payment or not."
- Rules r.30: "Where a society intends to exercise its rights of set-off under section 34 of the
  Act, the society shall give fourteen days' notice of such intention to the members or past member
  concerned."
- LN 95 reg 21(2): "A member shall not pledge shares as collateral or security for a loan granted by
  the Sacco Society."; reg 21(3): "A member may transfer shares to other members on leaving
  membership of a Sacco Society, but the Sacco Society shall not refund shares."; reg 32(4): "A
  Sacco Society shall not grant a loan or credit facility against a member's shares."
- LN 82 reg 21(2): "A non-deposit-taking Sacco society may not increase the number of minimum shares
  or the par value of the shares without the written approval of the Authority."; reg 22(2): "A
  member of a non-deposit-taking Sacco society may transfer shares to another or other members on
  leaving membership of a Sacco society, provided the Sacco society shall not refund shares."
- Income Tax Act s.2: a qualifying dividend "shall not include a dividend paid by a designated
  cooperative society subject to tax under section 19A(2) or 19A(3)"; Third Schedule: "in respect of
  a qualifying dividend, five per cent of the amount payable which is a final tax".

LN 95 was unread when E0's packs were seeded. Its capital figures can now be checked from SASRA's
copy; that belongs to the regulatory schema's open items, not to this epic.
