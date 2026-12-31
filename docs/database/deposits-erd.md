# Deposit Schema

This document is the database-design authority for epic #585 (E5 Deposits and savings).
[ADR 0068](../adr/0068-member-deposits-and-savings.md) records the decisions (D1-D13), workflows
(W1-W8), owner decisions (O1-O7) and design points (N1-N16) it implements. Nothing below is built.

Each sub-issue transcribes its tables. If implementation proves a change is required, change this
document (and ADR 0068 where a decision moves) first, then write the forward-only migration.

## Conventions

| Shorthand | Meaning |
| --- | --- |
| **STD** | `id UUID PK DEFAULT uuidv7()`; `guid UUID NOT NULL DEFAULT uuidv7()` unique; `created_at TIMESTAMPTZ NOT NULL`; `created_by UUID` null; `updated_at TIMESTAMPTZ NOT NULL`; `updated_by UUID` null; `row_version BIGINT NOT NULL DEFAULT 0 CHECK (>= 0)` |
| **APP** | `id`, `guid`, `created_at`, `created_by` only (append-only) |
| **TENANT** | `organisation_id UUID NOT NULL` FK `organisation (id)`, and `UNIQUE (organisation_id, id)` |
| **FK(x)** | Composite `(organisation_id, x_id)` to the target's `(organisation_id, id)` |
| **DECISION** | `proposed_by UUID NOT NULL`, `proposed_at TIMESTAMPTZ NOT NULL`, `decided_by UUID`, `decided_at TIMESTAMPTZ`, `decision_reason TEXT`, `self_approved BOOLEAN NOT NULL DEFAULT FALSE`, with the checks below |
| Money | `NUMERIC(23, 6)`, the ledger's type |
| Rate | `NUMERIC(9, 6)`, percent a year, 0 to 100 |
| Envelope | `TEXT`, a `TenantDataCipher` envelope; its table registers a `TenantCiphertextSource` |
| Family | `TEXT`, `BOSA` or `FOSA` |

**DECISION's checks:** decided exactly when the status is neither `PENDING` nor one of the states
the table lists before it (`rebate_declaration`: `DRAFT`; `unclaimed_asset_case`: `OPEN` and
`NOTIFIED`), whose proposer is the person who prepares it; the decider of a rejection is not the
proposer; `self_approved` is true exactly when an approval's decider is the proposer, which the
service allows only while the tenant has the switch off (N13); a withdrawal is the proposer's; a
reason of 1-500 characters, not only spaces, exactly when `REJECTED`. "Decision columns" in a grant
means `status`, `decided_by`, `decided_at`, `decision_reason`, `self_approved`, `updated_at`,
`updated_by` and `row_version`; "stamps" means the last three.

Rules for every table:

- The application role gets what each table states, after a `REVOKE ALL`. Nothing grants `DELETE`,
  `TRUNCATE`, `REFERENCES` or `TRIGGER`, except `DELETE` on `deposit_opening_line`. Each table is
  listed in `NarrowedTablePrivileges`, `ApplicationRolePrivilegesTests` and `SegregationRegistry`.
- Actor columns have no foreign key: the record outlives the actor (`V47`).
- No trigger (ADR 0024).
- No member name, number or reason in an audit row, log, metric or job argument. Refusals never
  state an amount.
- A journal is named by id only. No table copies a journal line.
- A typed reason is personal data where it can name a person: exported with the member, and
  overwritten with a fixed text by erasure (ADR 0064 S18). "Reason" in a grant means that.
- Every migration is safe on a tenant in use: it adds tables and codes, and rewrites no tenant's
  row.

## Entity relationships

```mermaid
erDiagram
    deposit_product ||--o{ deposit_product_version : "terms"
    gl_account_mapping_set ||--o{ deposit_product_version : "posts through"
    deposit_product ||--o{ deposit_account : "opened as"
    member ||--o{ deposit_account : "owns"
    deposit_account ||--|| deposit_balance : "position"
    deposit_account ||--o{ deposit_movement : "moves"
    deposit_movement }o--|| journal_entry : "posted as"
    deposit_movement |o--o| deposit_movement : "reverses"
    deposit_account ||--o{ deposit_contribution_plan : "agreed monthly"
    deposit_account ||--o{ deposit_account_request : "asked about"
    deposit_account ||--o{ deposit_hold : "held by"
    deposit_account ||--o{ savings_withdrawal : "pays out"
    deposit_account ||--o{ deposit_term : "placed for"
    deposit_account ||--o{ standing_instruction : "pays by"
    standing_instruction ||--o{ standing_instruction_run : "runs"
    deposit_account ||--o{ unclaimed_asset_case : "may become"
    deposit_account ||--o{ deposit_offset : "set off from"
    opening_balance_batch ||--o{ deposit_opening_line : "detailed by"
    deposit_product ||--o{ deposit_charge_run : "charges"
    deposit_product ||--o{ interest_accrual_run : "accrues"
    interest_accrual_run }o--o| journal_entry : "posted as"
    deposit_product ||--o{ rebate_declaration : "earns at"
    surplus_appropriation |o--o{ rebate_declaration : "may fund"
    rebate_declaration ||--o{ rebate_allocation : "allocates"
    deposit_account ||--o{ rebate_allocation : "earns"
    rebate_allocation ||--o{ rebate_payment_return : "came back"
```

## Products (#587)

### `deposit_product`

STD, TENANT. What never changes. It has no status: a product can be used while one of its versions
is in force, as a share product.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `code` | `TEXT` | no | `^[A-Z][A-Z0-9_]{0,19}$`; `uq_deposit_product_code (organisation_id, code)` |
| `name` | `TEXT` | no | 1-200, not only spaces |
| `deposit_family` | Family | no | `uq_deposit_product_family (organisation_id, id, deposit_family)`, the target of an account's key |
| `product_type` | `TEXT` | no | `MEMBER_DEPOSIT` exactly for `BOSA`; `ORDINARY`, `TARGET`, `CHILDREN`, `HOLIDAY`, `FIXED`, `CALL` for `FOSA` |
| `currency_code` | `CHAR(3)` | no | The functional currency |

Privileges: `SELECT, INSERT`, `UPDATE` of the stamps. The family cannot be updated by anyone the
application connects as.

### `deposit_product_version`

STD, TENANT, DECISION. Proposed whole and never edited.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_product_id` | `UUID` | no | With `deposit_family` and `product_type`, a key to the product |
| `deposit_family`, `product_type` | `TEXT` | no | Copied, so that the checks below can be stated |
| `version_number` | `INTEGER` | no | `> 0`, unique per product |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED` |
| `rate_tiers` | `JSONB` | yes | `[{from, rate}]`, decimals as text, the first from `0`, ascending, at most 20; set exactly for `FOSA` with interest |
| `tier_method` | `TEXT` | yes | `WHOLE`, `SLICE`; set with the tiers |
| `day_count` | `TEXT` | no | `ACTUAL_365`, `ACTUAL_360`, `ACTUAL_ACTUAL` |
| `interest_payment` | `TEXT` | no | `NONE`, `MONTHLY`, `QUARTERLY`, `YEARLY`, `AT_MATURITY`; `YEARLY` for `BOSA`; the last for `FIXED` and `CALL` only |
| `minimum_interest_balance` | Money | no | `>= 0` |
| `minimum_balance` | Money | no | `>= 0`; what a withdrawal must leave; `0` for `BOSA`, `FIXED` and `CALL` |
| `withdrawal_limit_count` | `INTEGER` | yes | Withdrawals a month, `> 0`; not for `BOSA`, `FIXED` or `CALL` |
| `withdrawals_from`, `withdrawals_to` | `SMALLINT` | yes | The months of a `HOLIDAY` product, 1-12, both or neither |
| `charges` | `JSONB` | yes | `{withdrawal, monthly, below_minimum}`, each an amount as text, at least one above zero; not for `BOSA`, `FIXED` or `CALL` |
| `dormancy_months` | `INTEGER` | yes | 1-120; required for `FOSA` but `FIXED` and `CALL` |
| `term_months_min`, `term_months_max` | `INTEGER` | yes | 1-120; set exactly for `FIXED` |
| `call_notice_days` | `INTEGER` | yes | 1-365; set exactly for `CALL` |
| `early_interest_percent` | `NUMERIC(5, 2)` | yes | 0-100; the interest kept when ended early; set exactly for `FIXED` and `CALL` |
| `mapping_set_id` | `UUID` | no | FK to `gl_account_mapping_set` |
| `effective_from`, `effective_to` | `DATE` | no, yes | The end is set when `SUPERSEDED` |

| Constraint or index | Definition |
| --- | --- |
| `ex_deposit_product_version_no_overlap` | GiST exclusion on `(deposit_product_id, daterange(effective_from, effective_to, '[]'))` where `APPROVED` or `SUPERSEDED` |
| `uq_deposit_product_version_pending` | Unique `(organisation_id, deposit_product_id) WHERE status = 'PENDING'` |

Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns and `effective_to`.

The service checks what no `CHECK` can, at proposal and again at approval: the pack admits the type
(N1); receipts are on (N3); the family's role in the mapping set resolves to the family's control
account (N2); every role of the product's events is mapped; the amounts fit the minor unit; and the start, as for a share product. A product's name
and terms are recorded in the configuration change log.

The migration also widens `chk_gl_account_control_kind` with `MEMBER_DEPOSITS` and seeds version 2
of each `SACCO-GENERIC` template with the second control account.

**As built** (`V126`, #587). `FamilyPolicy` states the terms each type admits, more tightly than the
`CHECK`s, which hold only what one row can say. The pack bounds no `dormancy_months` yet:
`savings_dormancy_months` arrives with #599, which adds the check. Version 1 of each chart template is
`RETIRED`, and a waiting adoption request was moved to version 2.

## Accounts and movements (#588)

### `deposit_account`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `deposit_product_id`, `deposit_family` | `UUID`, Family | no | Together a key to the product, so the two agree |
| `branch_id` | `UUID` | no | FK(branch); never changed |
| `account_number` | `TEXT` | no | 1-70, unique per tenant: `D-` or `S-`, the member number, the product code, and a counter from the member's second savings account of a product |
| `name` | `TEXT` | yes | 1-100; what the member calls a savings account |
| `beneficiary_name_enc`, `beneficiary_born_on_enc` | Envelope | yes | Set exactly for a `CHILDREN` product (a service rule: the type is the product's) |
| `target_amount`, `target_on` | Money, `DATE` | yes | A `TARGET` product's goal; both or neither |
| `interest_route` | `TEXT` | yes | `DEPOSITS`, `SAVINGS`, `CASH`, `PAYABLE`; `BOSA` only; null means the by-law's |
| `status` | `TEXT` | no | `OPEN`, `FROZEN`, `DORMANT`, `CLOSED`; `DORMANT` for `FOSA` only |
| `opened_on` | `DATE` | no | Business date |
| `dormant_since`, `closed_on` | `DATE` | yes | Set exactly for their status |

`uq_deposit_account_bosa (organisation_id, member_id, deposit_product_id) WHERE deposit_family =
'BOSA'`: a member has one account of a BOSA product and any number of savings accounts.

Privileges: `SELECT, INSERT`, `UPDATE (name, beneficiary_name_enc, beneficiary_born_on_enc,
target_amount, target_on, interest_route, status, dormant_since, closed_on)` and the stamps.

### `deposit_balance`

The sub-ledger position. Key `(deposit_account_id)`, so no `id`; it has `guid`, the audit columns,
`row_version` and `organisation_id`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | PK; FK(deposit_account) |
| `ledger_balance` | Money | no | `>= 0`; the sum of the movements |
| `accrued_interest` | Money | no | `>= 0`; earned, not paid |
| `accrued_to` | `DATE` | yes | The last day accrued |
| `last_member_activity_on` | `DATE` | yes | The member's own last act: a movement they made, or what they said about a term (#599) |
| `last_movement_id` | `UUID` | yes | FK(deposit_movement) |

The epic's `held_amount` is **not stored**: it is the sum of the active holds, read under the
balance's lock. Privileges: `SELECT, INSERT, UPDATE`.

### `deposit_movement`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id`, `deposit_family` | `UUID`, Family | no | Together a key to the account |
| `movement_type` | `TEXT` | no | `CREDIT`, `WITHDRAWAL`, `TRANSFER_IN`, `TRANSFER_OUT`, `INTEREST`, `CHARGE`, `OFFSET`, `REFUND`, `UNCLAIMED`, `OPENING`, `REVERSAL` |
| `amount` | Money | no | Signed and not zero, but that tax may take all of an `INTEREST` (#592): positive for `CREDIT`, `TRANSFER_IN`, `INTEREST`, `OPENING`; negative for the others; either for `REVERSAL` |
| `value_date` | `DATE` | no | The journal's posting date |
| `source_reference` | `TEXT` | no | 1-200; `uq_deposit_movement_source (organisation_id, source_reference, deposit_account_id)` |
| `journal_entry_id` | `UUID` | no | FK(journal_entry) |
| `reverses_movement_id` | `UUID` | yes | FK(deposit_movement); set exactly for `REVERSAL`; unique |
| `accrued_interest_change` | Money | yes | #592: by how much the movement moved the account's earned interest |

`chk_deposit_movement_family`: a `BOSA` movement is never `WITHDRAWAL`, `TRANSFER_OUT`, `CHARGE` or
`UNCLAIMED`. Index `(organisation_id, deposit_account_id, value_date, id)` for statements and for
the balance at the end of a day. Privileges: `SELECT, INSERT`. It holds no reason: one is kept by
the request or the receipt that caused it.

### What a posting rule reads

Each event of `DepositPostingEvent` states one amount as the fact `DEPOSIT`. An event that may
arrive in an account of another branch states two, each in its own branch: `DEPOSIT_OUT`, which the
rule debits, and `DEPOSIT_IN`, which it credits. Those events are `SAVINGS_TRANSFER`,
`SAVINGS_TO_BOSA`, `BOSA_INTEREST_TO_SAVINGS`, `DIVIDEND_TO_SAVINGS` and `LOAN_TO_SAVINGS` (#610).

### `deposit_contribution_plan`

APP, TENANT. What a member agreed to pay each month (O4).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | FK(deposit_account), a BOSA one |
| `monthly_amount` | Money | no | `>= 0`; not below the by-law (service rule) |
| `effective_from` | `DATE` | no | The first of a month, this one or later; the last row for a month counts |

Privileges: `SELECT, INSERT`.

### `deposit_account_request`

STD, TENANT, DECISION. An act on an account that a second person approves.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | FK(deposit_account) |
| `kind` | `TEXT` | no | `FREEZE`, `UNFREEZE`, `REACTIVATE`, `END_TERM` |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` |
| `request_reason` | `TEXT` | no | 1-500, not only spaces; reason |

One `PENDING` per account. Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns and the
reason. `END_TERM` is #596's; #599 uses `REACTIVATE`, which is refused until then.

**As built** (`V127`, #588). A balance row is written with its account, at zero, so an account always
has one to lock.

**As built** (#589, no migration). Money comes in through receipts (`DepositObligations`). What a
member owes is worked out from `deposit_contribution_plan`, the by-laws' history and the
movements, and stored nowhere. A transfer is two movements of one reference, `transfer:<id>`, and
has no table of its own; it is final. A withdrawal whose payout comes back is undone like a credit.

## Holds (#590)

### `deposit_hold`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | FK(deposit_account) |
| `hold_kind` | `TEXT` | no | `LOAN_COLLATERAL`, `GUARANTEE_LIEN`, `UNCLEARED`, `LEGAL` |
| `amount` | Money | no | `> 0`; lowered by a partial release |
| `obligation_reference` | `TEXT` | no | 1-200; for `LEGAL` the order's reference, a reason |
| `status` | `TEXT` | no | `ACTIVE`, `RELEASED`, `OFFSET` |
| `ended_by`, `ended_at` | | yes | Set exactly once it is no longer `ACTIVE` |

`uq_deposit_hold_pledge (organisation_id, hold_kind, obligation_reference) WHERE status = 'ACTIVE'
AND hold_kind <> 'LEGAL'`: a pledge backs one obligation, whichever account it is on.
`uq_deposit_hold_legal (organisation_id, deposit_account_id, obligation_reference)` for the active
legal ones, because one order may name several accounts.

Privileges: `SELECT, INSERT`, `UPDATE` of `amount`, `obligation_reference`, `status`, the two
`ended_` columns and the stamps.

A legal order is asked for and approved as a `deposit_account_request`, which gains:

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `kind` | `TEXT` | no | Two more: `PLACE_HOLD`, `RELEASE_HOLD` |
| `hold_amount` | Money | yes | `> 0`; exactly for `PLACE_HOLD` |
| `hold_reference` | `TEXT` | yes | 1-200, the order's own reference; exactly for `PLACE_HOLD`; reason |
| `deposit_hold_id` | `UUID` | yes | A hold of the same account: the one an approved order placed, or the one to release |

> **As built** (`V128`, #590). The sum of the active holds is worked out with every read of an
> account, never stored. Every change of a hold moves the account's `row_version` in the same
> transaction, so a payment that began before cannot miss it. It adds no permission: the family's
> `maintain` and `approve` codes cover a legal hold as they cover a freeze.

## Opening detail (#591)

### `deposit_opening_line`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `opening_balance_batch_id` | `UUID` | no | FK to the batch |
| `member_id` | `UUID` | no | FK to the member |
| `deposit_product_id`, `deposit_family` | `UUID`, `TEXT` | no | FK to the product's own key and family |
| `branch_id` | `UUID` | no | Where the account opens |
| `account_number_stem` | `TEXT` | no | 1-65; the start of the number the account gets |
| `line_reference` | `TEXT` | yes | 1-60; the old account number; set exactly for `FOSA` |
| `amount` | Money | no | `> 0` |
| `monthly_amount` | Money | yes | `>= 0`; a BOSA plan |
| `last_activity_on` | `DATE` | yes | `FOSA`, for dormancy; not after the opening |

One line for each batch, product and member (`BOSA`), or batch, product and old number (`FOSA`).

Privileges: `SELECT, INSERT, DELETE`, `UPDATE` of the stamps. Without `last_activity_on` the opening
date counts as activity, so nobody turns dormant for want of history.

**As built** (`V129`, #591). A line is read only while its batch is a draft or waits for approval;
the account's `OPENING` movement is the lasting record. `accrued_interest` is #592's (below).
A fixed or call deposit has exactly the columns `V133` (#596) added: `term_product_version_id`,
`term_rate_percent` and `term_placed_on`, and a fixed one `term_matures_on` and `term_instruction`,
which rolls. A `CHILDREN` account opens without its child, who is named afterwards.

## Savings interest (#592)

### `interest_accrual_run`

STD, TENANT. One day of one product in one branch.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `accrued_on` | `DATE` | no | `uq_interest_accrual_run (organisation_id, deposit_product_id, branch_id, accrued_on)` |
| `deposit_product_id`, `branch_id` | `UUID` | no | |
| `status` | `TEXT` | no | `RUNNING`, `POSTED`, `PAYMENT_DUE`, `PAID`; one `RUNNING` a product and branch |
| `last_account_id` | `UUID` | yes | How far the batches are |
| `accounts` | `INTEGER` | no | `>= 0` |
| `total_accrued` | Money | no | The day's sum, six decimals, less what undone credits had earned; may be negative |
| `carried_in` | Money | no | Below one; what the day before could not post |
| `carried_out` | Money | yes | Below one; null exactly while `RUNNING` |
| `not_taken_back` | Money | no | `>= 0`; what undone credits had earned and the members had been paid |
| `journal_entry_id` | `UUID` | yes | Set exactly when a whole unit was reached |

Privileges: `SELECT, INSERT`, `UPDATE` of what a run changes and the stamps. The posted amount is
`carried_in + total_accrued - carried_out`, never negative. The migration adds the entry type
`ACCRUAL` to `chk_journal_entry_type`, `NOT VALID` and then validated, as `V74` did.

**As built** (`V130`, #592). `PAYMENT_DUE` is the last day of a month, quarter or year the product
pays on, until its accounts are credited. A payment that stopped is finished before the next day is
worked out, because what is paid earns from that day on, and a period closes only once it is. Two columns say what moves an account's earned interest
besides the days:

- `deposit_movement.accrued_interest_change`: what an `INTEREST` movement paid with its tax
  (negative; the movement's own amount is zero when the tax takes all of it), what an `OPENING`
  brought in, and what its `REVERSAL` took back. Null for all others.
- `deposit_opening_line.accrued_interest`: what the old books owed a savings account up to and with
  the opening date, proved against the batch's line on the control account for interest payable.

`GET /tenant/savings-products/{savings_product_id}/interest-runs` lists the days under
`savings_product.view`.

## BOSA interest (#593)

### `rebate_declaration`

STD, TENANT, DECISION.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `kind` | `TEXT` | no | `YEAR`, `INTERIM` |
| `deposit_product_id` | `UUID` | no | FK(deposit_product), a BOSA one |
| `fiscal_year_id` | `UUID` | yes | Set exactly for `YEAR`; one live declaration per year and product |
| `effective_from` | `DATE` | yes | Set exactly for `INTERIM`; the latest approved one is in force |
| `rate_percent` | Rate | no | Zero is allowed |
| `basis` | `TEXT` | yes | `YEAR_END_BALANCE`, `WEIGHTED_AVERAGE`; the by-law's; set exactly for `YEAR` |
| `interest_source` | `TEXT` | no | `EXPENSE`, `SURPLUS`; by the by-laws in force on the year's last day; `EXPENSE` for `INTERIM` |
| `appropriation_id` | `UUID` | yes | FK to `surplus_appropriation`; set exactly for `SURPLUS` |
| `status` | `TEXT` | no | `DRAFT`, `PENDING`, `APPROVED`, `POSTED`, `PAYING`, `PAID`, `REJECTED`, `WITHDRAWN`, `REVERSED`; an `INTERIM` one ends at `APPROVED` |
| `total_gross` | Money | yes | Set when it was worked out |
| `meeting_document_id` | `UUID` | yes | FK(stored_object); required from `PAYING` |
| `withholding_tax_percent`, `pack_version_id` | | yes | What applied when it was paid |

Under the appropriation's lock the service refuses an approval that takes the year's declarations
above its `DEPOSIT_INTEREST` line.

Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns and what a run or an act sets.

### `rebate_allocation`

STD, TENANT. One row for each account of a `YEAR` declaration, changed by its own run only.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `rebate_declaration_id`, `deposit_account_id` | `UUID` | no | Unique together |
| `basis_amount`, `gross` | Money | no | `>= 0` |
| `withholding_tax`, `net` | Money | yes | Set when paid; they add up to the gross |
| `posting_journal_id`, `payment_journal_id` | `UUID` | yes | |
| `paid_route` | `TEXT` | yes | As the account's `interest_route` |

Privileges: `SELECT, INSERT`, `UPDATE` of what posting and paying set.

**As built** (`V131`, #593). Beside what the tables above list:

- `year_start_date`, `year_end_date` copy the fiscal year. `WEIGHTED_AVERAGE` is the average of the
  balances at the ends of the year's months, and a short first year has fewer of them.
- `declared_by`, `declared_at` and the DECISION columns follow N13; `reversed_by`, `reversed_at`,
  `reversed_on` and `reversal_reason` are set exactly for `REVERSED`.
- `rebate_allocation` has `posted_on`, `tax_journal_id`, `taxed_on`, `payment_attempt` and `paid_on`.
  The tax is withheld once, with the first payment. A payout that comes back clears the payment and
  leaves the tax; the next payment is another attempt. `rebate_payment_return` (append-only:
  `SELECT, INSERT`) keeps the share, the payment's journal and day and the reversal's, because the
  proof of a day in between must know that the share was paid then.
- A payment goes the way the member's account says when it is made: the account is locked with its
  share, and one whose route changed after the run began stays owed.
- An account closed before the shares were worked out gets none: it was paid when it closed. One
  that closes afterwards keeps its share, which `DEPOSITS` cannot pay (#600 pays it at the exit).
- A year is refused while a product's accounts came in with an opening balance after the first day
  its basis reads, because the balances before it are not known.

Who acts: `bosa_interest.prepare` declares, withdraws and attaches the minute;
`bosa_interest.approve` rejects, approves, pays and reverses. Computing, posting and paying are
background jobs (`InterestComputation`, `DeclaredInterestRunner`, `InterestPaymentRunner`) that a
retry continues where they were. Interest that a year bears is dated its last day, so the closing of
that period waits for it (`DeclaredInterestCloseCheck`), and posting it needs that period open.
Interest out of the surplus is dated the business date, and its appropriation cannot be reversed
while the declaration stands.

What an operator needs before the first declaration: the by-law `deposit_interest_basis`, and where
the defaults do not suit, `deposit_interest_source` and `deposit_interest_default_route`; a mapping
set and rules that cover the events `BOSA_INTEREST_ACCRUED` or `BOSA_INTEREST_APPROPRIATED`,
`BOSA_INTEREST_TAX` and the routes in use; and before the first payment, the pack key
`interest_withholding_tax_percent`, which may be zero but is never assumed.

## Withdrawals (#595)

### `savings_withdrawal`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | FK(deposit_account), a savings one |
| `amount` | Money | no | `> 0` |
| `status` | `TEXT` | no | `NOTICE`, `POSTED`, `RETURNED`, `CANCELLED` |
| `notice_given_on`, `available_on` | `DATE` | yes | Both or neither |
| `channel` | `TEXT` | yes | `CASH`, `BANK`, `MOBILE_MONEY`, `CHEQUE`; null for the member's own |
| `signed_by` | `UUID[]` | yes | The signatories' member ids, for a member with a mandate |
| `movement_id`, `payout_id` | `UUID` | yes | From `POSTED` on; the payout is named by id only, since no product depends on `payments` |

Privileges: `SELECT, INSERT`, `UPDATE` of the state, the channel, the signatories, the ids and the
stamps.

**As built** (`V132`, #595). Beside what the table above lists:

- `deposit_family` is always `FOSA` and part of the account's key, so no row can name BOSA deposits.
- The by-laws `withdrawal_notice_above` and `withdrawal_notice_days` are stated together or not at
  all. The amount of each withdrawal is compared, never the sum of several: a member who splits a
  large one gives no notice, which the product's limit on withdrawals in a month is for.
- A notice holds no money and is good for its own amount, once, from `available_on` on.
- `payout_instruction.teller_decides` (E4's table) marks cash a teller pays without an approval of
  the payout (O8).
- A payout that fails moves the row to `RETURNED`, in the transaction that puts the money back.

## Fixed and call deposits (#596)

### `deposit_term`

STD, TENANT. One term; a rollover is a new row.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | FK(deposit_account); one `RUNNING` per account |
| `deposit_product_version_id` | `UUID` | no | Whose rules were copied |
| `principal` | Money | no | `> 0` |
| `rate_percent` | Rate | no | Fixed for the term |
| `early_interest_percent` | `NUMERIC(5, 2)` | no | |
| `placed_on`, `matures_on` | `DATE` | no, yes | A `CALL` term has no maturity until it is called |
| `called_on` | `DATE` | yes | `CALL` only |
| `instruction` | `TEXT` | yes | `ROLL_PRINCIPAL`, `ROLL_ALL`, `TRANSFER`, `PAY_OUT` |
| `transfer_to_account_id` | `UUID` | yes | Set exactly for `TRANSFER`; the member's own |
| `status` | `TEXT` | no | `RUNNING`, `MATURED`, `ROLLED`, `ENDED`, `ENDED_EARLY` |
| `ended_on`, `rolled_from_term_id` | | yes | |

Privileges: `SELECT, INSERT`, `UPDATE (matures_on, called_on, instruction, transfer_to_account_id,
signed_by, status, ended_on, forfeited_interest)` and the stamps. The rate and the principal cannot
be rewritten.

**As built** (`V133`, #596). Beside what the table above lists:

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_family` | `TEXT` | no | `FOSA`; in the keys to both accounts |
| `day_count` | `TEXT` | no | Copied like the rate |
| `term_months` | `INTEGER` | yes | A fixed deposit, and only it |
| `call_notice_days` | `INTEGER` | yes | A call deposit, and only it |
| `signed_by` | `UUID[]` | yes | Who signed for a `PAY_OUT`, by member id |
| `forfeited_interest` | Money | yes | Set exactly for `ENDED_EARLY` |

- `matures_on` is the first day that no longer earns. `instruction` is null exactly while
  `matures_on` is: a call deposit gets both when it is called, and is then moved or paid, never
  rolled.
- The end of the last day pays the interest and follows the instruction in one transaction for each
  term, in the system's name. A refusal leaves the money free (`MATURED`), its interest paid, and
  sends `member.deposit.matured`.
  A period closes only once the terms that end with its last day have ended, and no later day is
  worked out before them.
- A term whose interest cannot be paid, because the pack states no tax, waits for it. It is refused
  at placing for the same reason, so this follows only a pack that lost the value. The next term
  then starts on the day the first is settled.
- `uq_deposit_term_rolled_from` allows one rollover of a term, and `uq_deposit_term_running` one
  running term of an account.
- An opened term is held under the version in force on the opening date, else the approved one, but
  for its rate, which the old books state. Its months are the most that fit its two dates, counted as at
  placing: 31 January to 30 April is three.

## Charges and standing orders (#597)

A charge is a movement whose source reference names the account and the month, or the withdrawal, so
it is taken once. It takes no more than is available; what is missing is not owed.

### `deposit_charge_run`

STD, TENANT. How far one kind of charge of one month is. An account is looked at once, so money that
comes in later pays nothing a past month could not take.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_product_id`, `branch_id` | `UUID` | no | Unique with the kind and the month |
| `kind`, `charge_month` | `TEXT`, `DATE` | no | `MONTHLY`, `BELOW_MINIMUM`; the month's first day |
| `status` | `TEXT` | no | `RUNNING`, `DONE` |
| `last_account_id` | `UUID` | yes | The last account looked at, by id |
| `accounts` | `INTEGER` | no | How many paid |

Privileges: `SELECT, INSERT`, `UPDATE (status, last_account_id, accounts)` and the stamps.

### `standing_instruction`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `from_account_id`, `deposit_family` | `UUID`, `TEXT` | no | FK(deposit_account); always `FOSA` |
| `kind` | `TEXT` | no | `FIXED_AMOUNT`, `SWEEP_ABOVE` (what is above `amount`) |
| `target_type` | `TEXT` | no | `DEPOSIT_ACCOUNT`, `OBLIGATION`, `PAYOUT` |
| `target_account_id` | `UUID` | yes | Set exactly for `DEPOSIT_ACCOUNT` |
| `target_obligation` | `TEXT` | yes | Only for `OBLIGATION`: `FEE`, `LOAN` or `SHARES`; null for the by-laws' order |
| `signed_by` | `UUID[]` | yes | Only for `PAYOUT`: who signed for a joint, group or company member |
| `amount` | Money | no | `> 0` |
| `frequency` | `TEXT` | no | `WEEKLY`, `MONTHLY`, `QUARTERLY`, `YEARLY` |
| `given_on` | `DATE` | no | The business date it was given, before `starts_on` |
| `starts_on`, `next_run_on`, `ends_on` | `DATE` | no, yes, yes | `next_run_on` is set exactly while `ACTIVE` |
| `retries` | `SMALLINT` | no | 0-5, one a day |
| `status` | `TEXT` | no | `ACTIVE`, `PAUSED`, `ENDED` |

Privileges: `SELECT, INSERT`, `UPDATE (next_run_on, status)` and the stamps. Another amount, target
or last day is another instruction.

### `standing_instruction_run`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `standing_instruction_id`, `due_on` | `UUID`, `DATE` | no | Unique together: once for each due date |
| `status` | `TEXT` | no | `RETRYING`, `DONE`, `FAILED`, `NOTHING_DUE` |
| `attempts`, `attempted_on` | `SMALLINT`, `DATE` | no | At most one attempt a day |
| `failure_code` | `TEXT` | yes | A code; set for `RETRYING` and `FAILED` |
| `movement_id` | `UUID` | yes | Set exactly for `DONE` |

Privileges: `SELECT, INSERT`, `UPDATE` of the outcome and the stamps.

**As built** (`V134`, #597). Beside what the tables above list:

- The charges of a month are taken once the business date has left it: the monthly charge, then the
  one for a balance below the product's minimum on the last day. An account opened after the month
  began pays neither. A fixed or call deposit has no charges.
- A sweep that pays the member out leaves room for what the withdrawal costs.
- The charge of a withdrawal is posted with it, and comes back with the money when the payout fails.
- The charge is credited to the role `FEES` (event `SAVINGS_CHARGE`). It is no sign of the member.
- The due dates of an instruction are counted from `starts_on`, so one of the 31st returns to the
  31st after a shorter month. Every due date the business date passed is carried out, in order.
- An instruction to pay the member out is itself the notice the by-laws ask for, given on
  `given_on`.
- An instruction on a closed account ends at its next due date.

## Unclaimed money (#599)

### `unclaimed_asset_case`

STD, TENANT, DECISION (for its end).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | FK(deposit_account); one open case per account |
| `asset_class` | `TEXT` | no | `SAVINGS`, `MATURED_TERM`, `RENEWING_TERM` |
| `presumed_on` | `DATE` | no | When the pack's months were over |
| `pack_version_id` | `UUID` | no | Whose rule applied |
| `destination` | `TEXT` | no | `AUTHORITY`, `SOCIETY_RESERVE` |
| `notice_days` | `INTEGER` | no | 1-3650 |
| `needs_general_meeting` | `BOOLEAN` | no | |
| `member_told_on`, `kin_told_on` | `DATE` | yes | |
| `notice_ends_on` | `DATE` | yes | Set once somebody was told: the latest day plus `notice_days` |
| `status` | `TEXT` | no | `OPEN`, `NOTIFIED`, `PENDING`, `REMITTED`, `RESERVED`, `RETURNED`, `RESTORED`, `RECLAIMED` |
| `amount` | Money | yes | What was paid or moved |
| `movement_id`, `restored_movement_id` | `UUID` | yes | What left the account; what came back from the reserve |
| `meeting_document_id` | `UUID` | yes | FK(stored_object); the general meeting's minute |
| `return_reason` | `TEXT` | yes | 1-500; reason: why the last proposal was sent back |
| `external_reference` | `TEXT` | yes | 1-200; the authority's; set exactly when `RECLAIMED` |

Privileges: `SELECT, INSERT`, `UPDATE` of the progress and decision columns.

**As built** (`V135`, #599). Beside what the table above lists:

- `destination`, `notice_days` and `needs_general_meeting` are copied from the pack version that
  opened the case, so a later version changes no open case.
- A case is `OPEN` until somebody is told (`NOTIFIED`), `PENDING` while its end awaits a second
  person, and then `REMITTED` (paid to the authority) or `RESERVED` (moved to the reserve). A
  proposal sent back or withdrawn is `NOTIFIED` again. `RETURNED` is a member who came back while the
  money was still there, `RESTORED` one whose money came back out of the reserve, and `RECLAIMED`
  one who got it from the authority.
- A dormant account may be paid into, so a case may find that the member used the account since. The
  approval then refuses, and staff ask to reactivate the account instead.
- The approval adds the interest the account earned first. A term that still renews itself ends
  without loss on the way. The account is `CLOSED`, and a restored one is `OPEN` again.
- The events are `UNCLAIMED_REMITTED` (credited to the settlement account's role),
  `UNCLAIMED_TO_RESERVE` and `UNCLAIMED_RESTORED` (the role `UNCLAIMED_RESERVE`).
- Erasing a member overwrites `return_reason` and `external_reference`.

## Leaving and offsets (#600)

### `deposit_refund`

STD, TENANT. What one person was sent when the account of a member who left closed: the member, or
each nominee of a member who died.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | FK(deposit_account) |
| `member_exit_id` | `UUID` | no | FK(member_exit) |
| `member_related_party_id` | `UUID` | yes | FK(member_related_party); the nominee, `NULL` for the member. One row for each account and recipient (`NULLS NOT DISTINCT`) |
| `movement_id` | `UUID` | no | FK(deposit_movement), of the same account; the nominees of an account share it |
| `amount` | Money | no | `> 0` |
| `status` | `TEXT` | no | `SENT`; `OWED` when the payout never arrived |
| `attempt` | `INTEGER` | no | `>= 1`; part of the payout's source reference |

Privileges: `SELECT, INSERT`, `UPDATE` of `status`, `attempt` and the stamps.

### `deposit_offset`

STD, TENANT, DECISION. The shape of [`share_offset`](shares-erd.md#share_offset).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `deposit_account_id` | `UUID` | no | FK(deposit_account) |
| `obligation_reference` | `TEXT` | no | 1-200; the lender's; one `PENDING` per account and reference |
| `requested_amount` | Money | no | `> 0` |
| `principal_amount`, `interest_amount`, `fees_amount` | Money | yes | Set exactly when `APPROVED`; `>= 0`, not all zero |
| `notice_given_on` | `DATE` | no | |
| `request_reason` | `TEXT` | no | 1-500; reason |

Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns, the three parts and the reason.

**As built** (`V136`, #600). Beside what the tables above list:

- `payout_instruction.member_related_party_id` names a nominee as the recipient of a payout, which
  is then cash or a cheque.
- The exit's transaction adds the interest first, all of it into the account, whichever route the
  member had chosen: a savings account's own accrued interest, the shares of declared years it is
  still owed, and what member deposits earned since the last declared year at the approved interim
  rate. The last is posted as an expense, on the business date.
- A returned refund posts `REFUND_RETURNED` and one paid again `REFUND_PAYOUT`, through the mapping
  set of the product's terms in force on that day. A society that maps `MEMBER_PAYABLE` to another
  account in between has the old account to clear by hand.
- A standing instruction of another member that pays into the leaver's account does not hold the
  exit. Its next run fails, because the account is closed, and its owner is told.
- Whoever approves an offset need not be the person who completes the exit; an undecided offset
  holds it. `self_approved` says that the asker approved, which the tenant's switch allows.

## Permissions

Block `46000000-…`, module `deposits`, all `TENANT` scope, held by the administrators only (`V23`'s
rule). Each migration seeds its own with `kind`, `grant_scope` and view requirements.

| Id | Code | Kind, risk | Added by |
| --- | --- | --- | --- |
| `…001` | `bosa_product.view` | `VIEW`, `LOW` | #587 |
| `…002` | `bosa_product.propose` | `MUTATION`, `MEDIUM` | #587 |
| `…003` | `bosa_product.approve` | `MUTATION`, `HIGH` | #587 |
| `…004` | `savings_product.view` | `VIEW`, `LOW` | #587 |
| `…005` | `savings_product.propose` | `MUTATION`, `MEDIUM` | #587 |
| `…006` | `savings_product.approve` | `MUTATION`, `HIGH` | #587 |
| `…007` | `bosa_deposit.view` | `VIEW`, `LOW` | #588 |
| `…008` | `bosa_deposit.maintain` | `MUTATION`, `MEDIUM`; requires `member.view` too | #588 |
| `…009` | `bosa_deposit.approve` | `MUTATION`, `HIGH` | #588 |
| `…010` | `savings.view` | `VIEW`, `LOW` | #588 |
| `…011` | `savings.maintain` | `MUTATION`, `MEDIUM`; requires `member.view` too | #588 |
| `…012` | `savings.approve` | `MUTATION`, `HIGH` | #588 |
| `…013` | `savings.transfer` | `MUTATION`, `HIGH` | #588, for #589 |
| `…014` | `bosa_interest.prepare` | `MUTATION`, `MEDIUM`; requires `bosa_deposit.view` | #593 |
| `…015` | `bosa_interest.approve` | `MUTATION`, `HIGH`; requires the same | #593 |
| `…016` | `savings.withdraw` | `MUTATION`, `HIGH` | #595 |
| `…017` | `unclaimed_asset.manage` | `MUTATION`, `MEDIUM`; requires `savings.view` | #599 |
| `…018` | `unclaimed_asset.approve` | `MUTATION`, `HIGH`; requires the same | #599 |
| `…019` | `bosa_deposit.offset` | `MUTATION`, `HIGH` | #600 |
| `…020` | `savings.offset` | `MUTATION`, `HIGH` | #600 |

Each mutation requires the view of its own family. `maintain` opens accounts, sets plans, routes and
instructions, and asks for what `approve` decides. #589 has no migration, so #588 seeds the
code its transfers check. Reads of an
account are target-aware on its branch (ADR 0030); products and declarations are the whole
society's.

## Changes outside `deposits`

| Object | Change | Issue |
| --- | --- | --- |
| `chk_gl_account_control_kind`, `ControlSubledgerKind` | `MEMBER_DEPOSITS` | #587 |
| `chart_template`, `chart_template_account` | Version 2 for each pack (rows) | #587 |
| `AccountRole` | `SAVINGS_DEPOSITS`; `DEPOSIT_INTEREST_RESERVE`; `UNCLAIMED_RESERVE` (code only) | #587; #593; #599 |
| `surplus_appropriation_line` kinds | `DEPOSIT_INTEREST`, at most one for an appropriation | #593 |
| `regulatory_pack_version` | The Tanzanian packs' next version, with the unclaimed values (rows) | #599 |
| `chk_journal_entry_type`, `JournalEntryType` | `ACCRUAL` | #592 |
| Accounting's base package | The port `PeriodCloseCheck` (code only) | #592 |
| `common::dayend` | The port `DayLeftTask`, run by `lifecycle` (code only) | #592 |
| `StandingReason` | `BOSA_CONTRIBUTION_OVERDUE` (code only) | #598 |
| `payout_instruction` | `member_related_party_id` | #600 |
| `MemberExitClearance` | `dueOn`; `MemberExitFacts.noticeGivenOn` (code only) | #600 |
| `BylawParameterKey`, `RegulatoryParameterCatalog`, `TenantSettingCatalog` | The keys and switches of ADR 0068 (code only) | as listed there |
| `notification_template` | Default messages: behind with contributions (#598 has no migration, so with #597's), a failed instruction, maturity, dormancy, unclaimed notices | #596, #597, #599 |

## Proofs

Read-only queries under `docs/operations/sql/`, each run by the daily sweep and tested with a
planted violation. Each runs once for each family, and neither reads the other's rows.

| Proof | Holds | Added by |
| --- | --- | --- |
| Positions | Each `ledger_balance` equals the sum of its movements | #591 |
| Control | For each branch, a family's balances equal its control account | #591 |
| Accrued interest | For each product and branch, the accounts' accrued interest equals the days' sums and what movements moved (the sweep counts those that differ); for each branch, what the days posted less what was paid equals the control account | #592 |
| Days | No calendar day between the first and the last run is missing | #592 |
| Declared interest | The allocations of a posted declaration equal its journals, and those of an appropriation are within its line | #593 |
| Holds | No active hold but a legal one is above its account's balance | #591 |

## Personal data

| Table | What | On erasure |
| --- | --- | --- |
| `deposit_account` | The child's name and date of birth; the account's own name | Overwritten |
| `deposit_account_request`, `deposit_offset` | Reasons | Overwritten with a fixed text |
| `deposit_hold`, `deposit_account_request` | A legal order's reference | Overwritten; the money stays held |
| `savings_withdrawal` | Who signed | Kept: ids only |

`deposits` registers a `MemberDataEraser` for each, a `TenantCiphertextSource` for the envelopes,
and a `MemberHoldings` for the access export.

## Quoted clauses

GN 496 of 2014 (Tanzania), as published by TanzLII and read on 2026-12-27. In force from its
publication in 2014; whether it still applies beside GN 675 of 2019 is open (ADR 0068 O7).

> 62.(1) A SACCOS shall deem an account as dormant if no transactions have been made for a period of
> one year and shall maintain a separate accounting to record for all such accounts.
>
> (2) A SACCOS shall deem an account abandoned if a member or his legal representative has not
> contacted the SACCOS in person or in writing within a period of five years, or has otherwise not
> indicated an interest in the funds.
>
> (3) Where funds have been deemed abandoned, pursuant to sub-regulation (2), a SACCOS shall give a
> ninety day notice to the member or representative at their last known address that the account
> will be closed and the amount transferred to SACCOS reserve fund account.
>
> (5) Where the member or legal representative cannot be reached, the Board with approval of the
> annual general meeting may transfer the funds to a SACCOS reserve fund account [...]
>
> (6) Where a dormant member returns and contacts the SACCOS in respect of his dormant account the
> SACCOS shall reactivate his account and restore the old balance.

The Kenyan clauses were read in summary only (ADR 0068, "Market facts"). They are quoted here when a
platform pair prepares their values.
