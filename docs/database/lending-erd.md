# Lending Schema

This document is the database-design authority for epic #603 (E6 Lending).
[ADR 0069](../adr/0069-lending.md) records the decisions (D1-D14), the owner decisions (O1-O7) and
the design points (N1-N18) it implements. Built so far: "Policies and set-up" and the first 17
permissions, by `V138__loan_approval_policies.sql` (#606), and "Products" with the permissions
`…018` to `…020`, by `V139__loan_products.sql` (#605).

Each sub-issue transcribes its tables. If implementation proves a change is required, change this
document (and ADR 0069 where a decision moves) first, then write the forward-only migration.

## Conventions

| Shorthand | Meaning |
| --- | --- |
| **STD** | `id UUID PK DEFAULT uuidv7()`; `guid UUID NOT NULL DEFAULT uuidv7()` unique; `created_at TIMESTAMPTZ NOT NULL`; `created_by UUID` null; `updated_at TIMESTAMPTZ NOT NULL`; `updated_by UUID` null; `row_version BIGINT NOT NULL DEFAULT 0 CHECK (>= 0)` |
| **APP** | `id`, `guid`, `created_at`, `created_by` only (append-only) |
| **TENANT** | `organisation_id UUID NOT NULL` FK `organisation (id)`, and `UNIQUE (organisation_id, id)` |
| **FK(x)** | Composite `(organisation_id, x_id)` to the target's `(organisation_id, id)` |
| **DECISION** | `proposed_by UUID NOT NULL`, `proposed_at TIMESTAMPTZ NOT NULL`, `decided_by UUID`, `decided_at TIMESTAMPTZ`, `decision_reason TEXT`, `self_approved BOOLEAN NOT NULL DEFAULT FALSE`, with the checks below |
| Money | `NUMERIC(23, 6)`, the ledger's type |
| Percent | `NUMERIC(9, 6)`, 0 to 100 unless the table says otherwise |
| Envelope | `TEXT`, a `TenantDataCipher` envelope; its table registers a `TenantCiphertextSource` |

**DECISION's checks:** decided exactly when the status is not `PENDING`; the decider of a rejection
is not the proposer; `self_approved` is true exactly when an approval's decider is the proposer,
which the service allows only while the tenant has the switch off (N14); a withdrawal is the
proposer's; a reason of 1-500 characters, not only spaces, exactly when `REJECTED`. "Decision
columns" in a grant means `status`, `decided_by`, `decided_at`, `decision_reason`, `self_approved`,
`updated_at`, `updated_by` and `row_version`; "stamps" means the last three.

Rules for every table:

- The application role gets what each table states, after a `REVOKE ALL`. Nothing grants `DELETE`,
  `TRUNCATE`, `REFERENCES` or `TRIGGER`, except `DELETE` on `loan_opening_line`. Each table is
  listed in `NarrowedTablePrivileges`, `ApplicationRolePrivilegesTests` and `SegregationRegistry`.
- Actor columns have no foreign key: the record outlives the actor (`V47`).
- No trigger (ADR 0024). Status sets are `CHECK`s.
- No name, number, purpose, reason or amount in an audit row, log, metric or job argument.
- A journal is named by id only. No table copies a journal line.
- A typed text is personal data where it can name a person: exported with the member, and
  overwritten with a fixed text by erasure. "Reason" in a grant means that.
- `JSONB` holds decimals as text, never as numbers, and its shape is checked by the application.
- Every migration is safe on a tenant in use: it adds tables and codes, and rewrites no tenant's
  row.

## Entity relationships

```mermaid
erDiagram
    loan_product ||--o{ loan_product_version : "terms"
    loan_product_version ||--o{ loan_charge : "charges"
    loan_product_version }o--|| approval_policy : "names the policy of"
    gl_account_mapping_set ||--o{ loan_product_version : "posts through"
    approval_policy ||--o{ approval_policy_stage : "stages"
    member ||--o{ loan_insider : "is an insider as"
    loan_insider |o--o{ loan_insider : "related to"
    member ||--o{ loan_application : "applies"
    loan_product_version ||--o{ loan_application : "under"
    loan_application ||--o{ loan_application_stage : "routes through"
    loan_application_stage ||--o{ loan_decision : "decided by"
    loan_application ||--o{ loan_document : "evidenced by"
    loan_application ||--o{ loan_application_transition_log : "logs"
    loan_application ||--o{ loan_account : "becomes"
    loan_account ||--o{ loan_schedule_line : "due as"
    loan_account ||--|| loan_balance : "position"
    loan_account ||--o{ loan_movement : "moves"
    loan_movement }o--|| journal_entry : "posted as"
    loan_movement |o--o| loan_movement : "reverses"
    loan_account ||--o{ loan_disbursement : "paid out in"
    loan_account ||--o{ loan_adjustment : "waived by"
    loan_account ||--o{ loan_restructure : "changed by"
    loan_product_version ||--o{ loan_accrual_run : "accrues"
    loan_accrual_run }o--o| journal_entry : "posted as"
    opening_balance_batch ||--o{ loan_opening_line : "detailed by"
```

`core_capital_figure` stands alone.

## Policies and set-up (#606)

#606 is built before #605, which refers to a policy, so it also creates the module.

### `approval_policy`

STD, TENANT, DECISION. One version of a policy, proposed whole and never edited.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `code` | `TEXT` | no | `^[A-Z][A-Z0-9_]{0,19}$`; what the versions of one policy share |
| `name` | `TEXT` | no | 1-200, not only spaces |
| `version_number` | `INTEGER` | no | `> 0`; `uq_approval_policy_version (organisation_id, code, version_number)` |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED` |
| `effective_from`, `effective_to` | `DATE` | no, yes | The end is set when `SUPERSEDED` |

`ex_approval_policy_no_overlap`: GiST exclusion on `(organisation_id, code,
daterange(effective_from, effective_to, '[]'))` where `APPROVED` or `SUPERSEDED`.
`uq_approval_policy_pending`: one `PENDING` for each code.

Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns and `effective_to`.

### `approval_policy_stage`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `approval_policy_id` | `UUID` | no | FK(approval_policy) |
| `sequence` | `SMALLINT` | no | 1-20 |
| `stage_type` | `TEXT` | no | `RECOMMENDATION`, `APPROVAL`, `COMMITTEE`, `BOARD` |
| `band_from`, `band_to` | Money | no, yes | Above the first and up to the second; an open end is null; `band_to > band_from >= 0` |
| `flags` | `TEXT[]` | no | Of `INSIDER`, `TOP_UP`, `RESTRUCTURE`, `OVER_MULTIPLE`, `NEW_MEMBER`; empty for a stage that always applies in its band |
| `scope` | `TEXT` | no | `BRANCH`, `TENANT` |
| `quorum` | `SMALLINT` | no | 1-15 |
| `rejection_rule` | `TEXT` | no | `ANY_REJECTS`, `MAJORITY` |
| `uses_authority_limit` | `BOOLEAN` | no | True for an `APPROVAL`, false for the others |
| `may_override_appraisal` | `BOOLEAN` | no | False for a `RECOMMENDATION` |

The permission follows from the type and is not a column: `loan.recommend`, `loan.approve`,
`loan.committee_approve`, `loan.board_approve`. `EMPLOYER_CONFIRMATION`, `APPRAISAL` and
`SECURITY_CONFIRMATION` are the product's stages, not a policy's. Privileges: `SELECT, INSERT`.

The bands of one sequence, the deciding stage for every amount, the board for insiders and the
committee where the law wants one are checked by the service at proposal and at approval (N2).

### `loan_insider`

STD, TENANT, DECISION. An entry of the insider register.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `capacity` | `TEXT` | no | `BOARD`, `COMMITTEE`, `MANAGER`, `EMPLOYEE`, `RELATED` |
| `related_to_member_id` | `UUID` | yes | FK(member), not the member itself; set exactly for `RELATED` |
| `relationship` | `TEXT` | yes | `SPOUSE`, `CHILD`, `PARENT`, `SIBLING`, `BUSINESS`, `OTHER`; set exactly for `RELATED` |
| `user_account_id` | `UUID` | yes | FK `user_account (id)`: the member's own staff login, with a membership of this tenant (service rule) |
| `effective_from` | `DATE` | no | |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` |
| `end_proposed_by`, `end_proposed_at`, `ends_on` | `UUID`, `TIMESTAMPTZ`, `DATE` | yes | All or none: somebody asks for the entry to end. `ends_on >= effective_from` |
| `ended_by`, `ended_at` | `UUID`, `TIMESTAMPTZ` | yes | Both or neither, and only with the three above: a second person agreed |
| `end_self_approved` | `BOOLEAN` | no | True exactly when both are the same person |

An entry counts from its approval and `effective_from` until `ends_on`, once the end was agreed.
`uq_loan_insider_login`: `(organisation_id, member_id, user_account_id, capacity, related_to_member_id)`
over entries `PENDING` or `APPROVED` that have not ended, `NULLS NOT DISTINCT`. One login belongs to
one member (service rule, under a lock on the login's rows).

Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns, the six of its end, and
`relationship` for erasure.

### `core_capital_figure`

STD, TENANT, DECISION.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `as_of` | `DATE` | no | Not after the business date (service rule) |
| `amount` | Money | no | `> 0`, in the functional currency |
| `source_note` | `TEXT` | no | 1-500, where it comes from, such as the audited accounts |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED` |

One `PENDING` for each tenant; one `APPROVED` for each date, a later one of the same date
superseding it. The figure in force is the approved one with the latest `as_of`. Privileges:
`SELECT, INSERT`, `UPDATE` of the decision columns.

## Products (#605)

### `loan_product`

STD, TENANT. `code` (`^[A-Z][A-Z0-9_]{0,19}$`, unique for the tenant), `name` (1-200) and
`currency_code` (the functional currency). It has no status: a product can be used while one of its
versions is in force. Privileges: `SELECT, INSERT`, `UPDATE` of the stamps.

### `loan_product_version`

STD, TENANT, DECISION. Proposed whole and never edited.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_product_id` | `UUID` | no | FK(loan_product) |
| `version_number` | `INTEGER` | no | `> 0`, unique for the product |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED` |
| `interest_method` | `TEXT` | no | `FLAT`, `REDUCING_ANNUITY`, `REDUCING_EQUAL_PRINCIPAL`, `BULLET` |
| `annual_rate` | Percent | no | 0-200 |
| `late_interest` | `TEXT` | no | `ACTUAL_BALANCE`, `AS_SCHEDULED`; the latter for `FLAT` |
| `day_count` | `TEXT` | no | `ACTUAL_365`, `ACTUAL_360`, `ACTUAL_ACTUAL`, `THIRTY_360` |
| `frequency` | `TEXT` | no | `WEEKLY`, `FORTNIGHTLY`, `MONTHLY`, `QUARTERLY` |
| `instalments_min`, `instalments_max` | `SMALLINT` | no | 1-520, ordered |
| `amount_min`, `amount_max` | Money | no | `> 0`, ordered |
| `principal_grace`, `interest_grace` | `SMALLINT` | no | Instalments, `>= 0`; interest not above principal, and both below `instalments_min`; `0` for `BULLET` |
| `due_day` | `SMALLINT` | yes | 1-31; `MONTHLY` and `QUARTERLY` only |
| `first_instalment_days` | `SMALLINT` | no | 0-92 |
| `rounding_step` | Money | no | `> 0`; a multiple of the currency's minor unit (service rule). The equal instalment, or the equal part of the principal, is a multiple of it |
| `route` | `TEXT[]` | no | The product's own stages in order: `APPRAISAL` always, `EMPLOYER_CONFIRMATION`, `SECURITY_CONFIRMATION`. The policy's follow |
| `appraisal_rules` | `JSONB` | no | `[{type, limit}]`, each type once (N5) |
| `security` | `JSONB` | no | `[{kind, cover_percent}]`, each kind once; empty for none |
| `allocation_order` | `TEXT[]` | no | `PENALTY`, `FEE`, `INTEREST`, `PRINCIPAL`, each once |
| `penalty_rule` | `JSONB` | yes | `{basis, value, base, grace_days, monthly, maximum}` (N8) |
| `prepayment_mode` | `TEXT` | no | `REDUCE_TERM`, `REDUCE_INSTALMENT` |
| `acceptance_methods` | `TEXT[]` | no | At least one; `SIGNED_AGREEMENT` is the only one the application admits now |
| `offer_days` | `SMALLINT` | no | 1-365 |
| `top_up_allowed`, `tranches_allowed` | `BOOLEAN` | no | |
| `new_member_months` | `SMALLINT` | yes | 1-120; until then an applicant has the flag `NEW_MEMBER` |
| `authority_approval_reference` | `TEXT` | yes | 1-200 |
| `mapping_set_id` | `UUID` | no | FK to `gl_account_mapping_set` |
| `approval_policy_id` | `UUID` | no | FK(approval_policy): any version of the policy meant (N1) |
| `effective_from`, `effective_to` | `DATE` | no, yes | The end is set when `SUPERSEDED` |

`ex_loan_product_version_no_overlap` and `uq_loan_product_version_pending` are as those of a deposit
product. Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns and `effective_to`.

### `loan_charge`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_product_version_id` | `UUID` | no | FK(loan_product_version) |
| `code`, `name` | `TEXT` | no | The code unique for the version |
| `basis` | `TEXT` | no | `FLAT`, `PERCENT` (of the principal) |
| `value` | Money | no | `> 0`; at most 100 for `PERCENT` |
| `minimum`, `maximum` | Money | yes | `PERCENT` only; ordered |
| `timing` | `TEXT` | no | `DEDUCTED`, `CAPITALISED`, `PERIODIC`, `AT_PAYOFF` |
| `role` | `TEXT` | no | `FEES`, `INSURANCE_PAYABLE`; the latter not for `AT_PAYOFF` |

Privileges: `SELECT, INSERT`.

## Applications (#608)

### `loan_application`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `application_number` | `BIGINT` | no | From the counter `LOAN_APPLICATION`; unique for the tenant |
| `origin` | `TEXT` | no | `STAFF`; epic #911 adds a member's own (N4) |
| `kind` | `TEXT` | no | `NEW`; #615 adds `TOP_UP`, `REFINANCE`, `RESCHEDULE`, `RESTRUCTURE` |
| `member_id`, `branch_id` | `UUID` | no | FK each; the branch keeps the loan |
| `loan_product_version_id` | `UUID` | no | FK; the version in force at submission |
| `approval_policy_id` | `UUID` | yes | FK; set at submission |
| `requested_amount` | Money | no | `> 0` |
| `approved_amount` | Money | yes | `> 0`; what the stages have agreed to so far |
| `instalments` | `SMALLINT` | no | `> 0` |
| `purpose`, `economic_sector` | `TEXT` | yes | 1-500; a code of the society's own, 1-60 capitals |
| `insider_declared`, `credit_consent` | `BOOLEAN` | yes | The applicant's own answers; required at submission |
| `finances_enc` | Envelope | yes | Marital status, dependants, income, deductions, expenses, assets, other loans |
| `flags` | `TEXT[]` | no | As a policy's; worked out at submission and appraisal |
| `appraisal` | `JSONB` | yes | Each rule, its limit, whether it passed, and the versions of the by-laws and the pack |
| `appraisal_facts_enc` | Envelope | yes | The figures the rules used |
| `round` | `SMALLINT` | no | `>= 0`; the submissions so far |
| `status` | `TEXT` | no | The states of D3 |
| `captured_by`, `submitted_by`, `appraised_by` | `UUID` | yes | Staff users; the first is required while the origin is `STAFF` |
| `submitted_on`, `decide_by`, `decided_on` | `DATE` | yes | Business dates; the second from `loan_decision_days` |
| `refusal_code` | `TEXT` | yes | A word of a closed list; set exactly for `REJECTED` |
| `status_reason` | `TEXT` | yes | 1-500; reason of a return, rejection or withdrawal |
| `offer`, `offer_digest` | `JSONB`, `CHAR(64)` | yes | The whole offer and the SHA-256 of its canonical text (no blanks, names in alphabetical order, amounts as text); both from `OFFERED` on |
| `offer_expires_on` | `DATE` | yes | With the offer |
| `acceptance_method`, `accepted_at`, `acceptance_recorded_by` | `TEXT`, `TIMESTAMPTZ`, `UUID` | yes | All from `ACCEPTED` on; the evidence is a `loan_document` |
| `signed_by_member_ids` | `UUID[]` | yes | Who signed for a joint, group or company member |

Indexes: `(organisation_id, branch_id, status, id)`; `(organisation_id, member_id)`;
`(organisation_id, decide_by) WHERE status IN ('SUBMITTED', 'IN_REVIEW')`.

`approved_amount <= requested_amount` is not a `CHECK`: more is possible after a new appraisal.
Privileges: `SELECT, INSERT`, `UPDATE` of everything from `loan_product_version_id` down and the
stamps; never the number, origin, kind, member, branch or `captured_by`.

### `loan_application_stage`

STD, TENANT. One row for each stage of a round.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_application_id` | `UUID` | no | FK |
| `round`, `sequence` | `SMALLINT` | no | Unique together for the application |
| `stage_type` | `TEXT` | no | The seven of D3 |
| `approval_policy_stage_id` | `UUID` | yes | FK; set exactly for the policy's types |
| `quorum` | `SMALLINT` | no | Copied; 1 for the product's stages |
| `status` | `TEXT` | no | `WAITING`, `OPEN`, `PASSED`, `REJECTED`, `RETURNED`, `SKIPPED`; one `OPEN` for each application |
| `opened_at`, `closed_at` | `TIMESTAMPTZ` | yes | |

A stage that a lower amount no longer needs becomes `SKIPPED`. Privileges: `SELECT, INSERT`,
`UPDATE (status, opened_at, closed_at)` and the stamps.

### `loan_decision`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_application_stage_id` | `UUID` | no | FK; `uq_loan_decision (organisation_id, loan_application_stage_id, decided_by)` |
| `loan_application_id` | `UUID` | no | FK, so that earlier deciders are found by one index |
| `decided_by` | `UUID` | no | |
| `permission_used` | `TEXT` | no | The code that was checked |
| `outcome` | `TEXT` | no | `CONFIRM`, `RECOMMEND`, `APPROVE`, `REJECT`, `RETURN` |
| `amount` | Money | no | What they decided on |
| `no_interest_declared` | `BOOLEAN` | no | `CHECK` that it is true (N3) |
| `overridden_rules` | `TEXT[]` | no | Empty unless the stage may override |
| `reason` | `TEXT` | yes | 1-500; required to reject, return, lower the amount or override |

Privileges: `SELECT, INSERT`, `UPDATE (reason)` for erasure alone.

### `loan_document`

STD, TENANT. A stored file of an application.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_application_id` | `UUID` | no | FK |
| `document_type` | `TEXT` | no | `APPLICATION_FORM`, `PROOF_OF_INCOME`, `EMPLOYER_CONFIRMATION`, `MINUTE`, `AGREEMENT`, `OTHER` |
| `stored_object_id` | `UUID` | no | FK(stored_object), unique |
| `status` | `TEXT` | no | `CURRENT`, `REMOVED`; an `AGREEMENT` is never removed once it was accepted |

At most 20 `CURRENT` for an application. Opening one needs `loan_finances.view` and is audited.
Privileges: `SELECT, INSERT`, `UPDATE (status)` and the stamps.

### `loan_application_transition_log`

The common transition log's columns, `SELECT, INSERT`. It holds no reason and no amount.

## The loan (#609)

### `loan_account`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_number` | `TEXT` | no | 1-70, unique for the tenant: `L-`, the member number, the product code and the member's counter |
| `member_id`, `branch_id` | `UUID` | no | FK each; never changed |
| `loan_application_id` | `UUID` | yes | FK; null for an opened loan; one that is not `CANCELLED` for each application |
| `loan_product_version_id` | `UUID` | no | FK; for life |
| `currency_code` | `CHAR(3)` | no | |
| `annual_rate` | Percent | no | 0-200; copied |
| `approved_principal` | Money | no | `> 0` |
| `instalments` | `SMALLINT` | no | |
| `schedule_version` | `INTEGER` | no | `>= 1`; the running one |
| `replaces_loan_id` | `UUID` | yes | FK(loan_account): the loan a top-up or refinancing cleared |
| `status` | `TEXT` | no | `ACTIVE`, `CLOSED`, `CANCELLED`; `WRITTEN_OFF` is E6B's to use |
| `disbursed_on`, `matures_on` | `DATE` | no | The first payout; the last due date |
| `closed_on` | `DATE` | yes | Set exactly when not `ACTIVE` |

Privileges: `SELECT, INSERT`, `UPDATE (schedule_version, instalments, status, matures_on,
closed_on)` and the stamps.

### `loan_schedule_line`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_account_id` | `UUID` | no | FK |
| `schedule_version`, `instalment_number` | `INTEGER`, `SMALLINT` | no | Unique together for the loan |
| `period_from`, `due_on` | `DATE` | no | The day the period's interest starts, and the day it is due; ordered |
| `principal_due`, `interest_due`, `fees_due` | Money | no | `>= 0`; all zero in interest grace, and for a loan without interest in principal grace |
| `interest_earned` | Money | no | `>= 0`; what the period earns. It differs from `interest_due` in interest grace and at the first instalment after it (N7); both add up to the same over a version |

A new version holds only the instalments still ahead. Privileges: `SELECT, INSERT`.

### `loan_balance`

The sub-ledger position. Key `(loan_account_id)`, so no `id`; it has `guid`, the audit columns,
`row_version` and `organisation_id`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `principal_outstanding` | Money | no | `>= 0` |
| `interest_accrued` | Money | no | `>= 0`; earned and not paid, to six decimals |
| `fees_due`, `penalty_due` | Money | no | `>= 0`; charged and not paid |
| `scheduled_paid` | Money | no | `>= 0`; principal and interest repaid, and interest waived, under the running schedule |
| `scheduled_principal_paid` | Money | no | `>= 0`, not above the last |
| `principal_due`, `interest_due` | Money | no | `>= 0`; how N10 divides what is due, as the last act or run left it |
| `accrued_to` | `DATE` | yes | The last day whose interest is in `interest_accrued` |
| `past_due_since` | `DATE` | yes | The due date of the oldest unpaid instalment |
| `days_past_due` | `INTEGER` | no | `>= 0`; zero exactly when the last is null, or it is due today |
| `delinquent_since`, `owed_when_delinquent`, `charged_since` | `DATE`, Money, Money | yes | All or none: for the limit of N7 |
| `accrual_suspended_from` | `DATE` | yes | Set by E6B's hook |
| `last_movement_id` | `UUID` | yes | FK(loan_movement) |

`principal_due` and `interest_due` are kept for lists. A payment works them out again for its own
day. Index `(organisation_id, days_past_due) WHERE days_past_due > 0`. Privileges: `SELECT, INSERT,
UPDATE`.

### `loan_movement`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_account_id` | `UUID` | no | FK |
| `movement_type` | `TEXT` | no | `DISBURSEMENT`, `CHARGE`, `REPAYMENT`, `FEE`, `PENALTY`, `WAIVER`, `ARREARS_CAPITALISED`, `OPENING`, `REVERSAL` |
| `principal`, `interest`, `fees`, `penalty` | Money | no | Signed: what the movement does to each part of the balance; not all zero |
| `value_date` | `DATE` | no | The journal's posting date |
| `source_reference` | `TEXT` | no | 1-200; `uq_loan_movement_source (organisation_id, source_reference, loan_account_id)` |
| `paid_from` | `TEXT` | yes | `RECEIPT`, `DEPOSITS`, `SHARES`, `NEW_LOAN`; set exactly for `REPAYMENT` |
| `clears_loan` | `BOOLEAN` | no | True for a repayment that closed the loan |
| `schedule_version` | `INTEGER` | no | The running one when it was made; before the schedule it made itself, if any |
| `made_schedule_version` | `INTEGER` | yes | `V143`: the schedule an early repayment gave the loan; only for a `REPAYMENT` that does not clear it, and later than `schedule_version` |
| `interest_adjustment` | Money | yes | What rounding or an undone payout took from or gave to the accrued interest beside `interest` |
| `journal_entry_id` | `UUID` | no | FK(journal_entry); a run's journal serves many movements |
| `reverses_movement_id` | `UUID` | yes | FK(loan_movement); set exactly for `REVERSAL`; unique |

The signs of each type are a `CHECK`: a `REPAYMENT` has no part above zero, a `FEE` only `fees`
above zero, and so on. A repayment's amount is the sum of its parts, and no column repeats it. The
daily interest is no movement: the runs hold it. Index `(organisation_id, loan_account_id,
value_date, id)`. Privileges: `SELECT, INSERT`.

## Payout (#610)

### `loan_disbursement`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_account_id` | `UUID` | no | FK |
| `tranche_number` | `SMALLINT` | no | Unique for the loan |
| `gross_amount` | Money | no | `> 0`; what is added to the principal |
| `charges_amount` | Money | no | `>= 0`; deducted or added charges |
| `cleared_amount` | Money | no | `>= 0`; what cleared the old loan (#615) |
| `net_amount` | Money | no | `gross - charges - cleared`, `>= 0`; what the member gets |
| `channel` | `TEXT` | yes | `SAVINGS`, `BANK`, `MOBILE_MONEY`, `CHEQUE`; null exactly when the net amount is zero |
| `deposit_account_id` | `UUID` | yes | An opaque id of `deposits`, no foreign key; set exactly for `SAVINGS` |
| `payout_id` | `UUID` | yes | An opaque id of `payments`; set exactly for the other channels |
| `authorised_by` | `UUID` | no | |
| `status` | `TEXT` | no | `PAID`, `RETURNED` |
| `returned_on` | `DATE` | yes | Set exactly for `RETURNED` |

Privileges: `SELECT, INSERT`, `UPDATE (status, returned_on)` and the stamps.

**As built (`V142`).** `uq_loan_disbursement_tranche (organisation_id, loan_account_id,
tranche_number)` counts returned payouts too, so a number is never used again, and
`uq_loan_disbursement_payout` keeps a payout to one row. What a payout posts is named after it:
`payout:<id>` for the money and `payout:<id>:<charge code>` for each charge, and a later way to pay
a loan may not use that prefix. Accepting an offer needs no table: `V140` holds it.

## Daily interest (#612)

### `loan_accrual_run`

STD, TENANT. The shape of [`interest_accrual_run`](deposits-erd.md#interest_accrual_run): one day of
one product version in one branch, unique together. The version names the accounts.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_product_version_id`, `branch_id`, `accrued_on` | `UUID`, `UUID`, `DATE` | no | `uq_loan_accrual_run` |
| `status` | `TEXT` | no | `RUNNING`, `POSTED`; one `RUNNING` for a version and branch |
| `last_loan_id` | `UUID` | yes | How far the batches are |
| `loans` | `INTEGER` | no | `>= 0` |
| `total_accrued` | Money | no | The day's sum, six decimals; may be negative |
| `carried_in`, `carried_out` | Money | no, yes | Between minus one and one unit, or lower while an undone payout is given back; the second null exactly while `RUNNING` |
| `journal_entry_id` | `UUID` | yes | The interest's; set exactly when a whole unit was reached |

Privileges: `SELECT, INSERT`, `UPDATE` of what a run changes and the stamps. The posted amount is
`carried_in + total_accrued - carried_out`, never negative.

**As built (`V144`).** A run is about interest alone. Charges that fall due are ordinary movements
of type `FEE`, one journal for a batch of loans, so no run names them (ADR 0069 N7). `loan_balance`
gains two columns, both the write path's:

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `accrued_ahead` | Money | no | Interest that is on the loan and in no run yet; negative after an undone payout |
| `fees_charged_to` | `DATE` | yes | The last due date whose charges are on the loan |

For each version and branch, the days add up to what the loans hold: the sum of
`total_accrued` is the sum of the interest movements and of `interest_accrued`, less
`accrued_ahead`. `docs/operations/sql/loan-positions.sql` counts where it is not so, and a day that
was left out.

## Waivers (#614)

### `loan_adjustment`

STD, TENANT, DECISION.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_account_id` | `UUID` | no | FK |
| `kind` | `TEXT` | no | `PENALTY_WAIVER`, `FEE_WAIVER`, `INTEREST_WAIVER` |
| `amount` | Money | no | `> 0` |
| `request_reason` | `TEXT` | no | 1-500; reason |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` |
| `loan_movement_id` | `UUID` | yes | FK; set exactly when `APPROVED` |

One `PENDING` for each loan and kind. Privileges: `SELECT, INSERT`, `UPDATE` of the decision
columns, `loan_movement_id` and the reason.

**As built (`V145`).** `self_approved` says when a tenant that turned the switch
`require_maker_checker_for_loan_waivers` off let the requester approve; a `CHECK` holds it to the two
people. `chk_loan_movement_clears` now lets a `WAIVER` clear a loan, as a `REPAYMENT` does.
`loan_balance` gains `penalised_to` (`DATE`, null before the first look), the day up to which the
penalties of the loan are worked out. A penalty is an ordinary movement of type `PENALTY`, named after
the due date of its instalment and the day it was charged for.

## Changes to a loan (#615)

The migration widens `loan_application`'s `kind` and adds `changes_loan_id` (FK(loan_account), set
exactly when the kind is not `NEW`), with one open application for each loan it names.

### `loan_restructure`

APP, TENANT. A schedule that was replaced by a decision.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_account_id` | `UUID` | no | FK; the loan that was changed |
| `loan_application_id` | `UUID` | no | FK, unique: who asked, who decided and why |
| `kind` | `TEXT` | no | `RESCHEDULE`, `RESTRUCTURE` |
| `from_schedule_version`, `to_schedule_version` | `INTEGER` | no | The later one above the earlier; an undone schedule keeps its number, so not always the next |
| `days_past_due_before` | `INTEGER` | no | For E6B's classes |
| `capitalised_movement_id` | `UUID` | yes | FK(loan_movement); `RESTRUCTURE` only |
| `applied_on`, `applied_by` | `DATE`, `UUID` | no | |

A refinancing is seen on the new loan (`replaces_loan_id`) and its application. Privileges: `SELECT,
INSERT`. As built (`V146`): one application gives one new schedule, and `chk_loan_application_changes_loan`
and `uq_loan_application_open_change` hold the two rules above. The application role may not update
`kind` or `changes_loan_id`.

## Messages (#617)

Default templates in `en` and `sw` for: application received, decided, offer made, loan paid out,
instalment due soon, loan in arrears. None names an amount. No table. As built (`V147`): "decided"
is a refusal, because an approval makes the offer in the same act. The refusal's text holds
`{reason}` and the reminder's `{due_date}`, both worked out by `lending` when the message is sent
(`MessageWords`), so neither a dispatch nor a job holds them. A reminder is about the one
instalment named in its dedupe key: it is not sent once that is paid, its day is over or another
schedule has replaced it.

## Opening (#618)

### `loan_opening_line`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `opening_balance_batch_id` | `UUID` | no | FK |
| `member_id`, `branch_id`, `loan_product_id` | `UUID` | no | FK each |
| `legacy_number` | `TEXT` | no | 1-60; unique for the batch; becomes the loan's number |
| `disbursed_on` | `DATE` | no | Before the batch's date |
| `original_principal`, `principal` | Money | no | `> 0`, the second not above the first |
| `accrued_interest`, `fees_due`, `penalty_due` | Money | no | `>= 0` |
| `principal_overdue`, `interest_overdue` | Money | no | `>= 0`, not above the principal and the accrued interest |
| `annual_rate` | Percent | no | 0-200 |
| `instalments_left` | `SMALLINT` | no | `>= 0`; zero only for a loan past its last due date |
| `next_due_on` | `DATE` | yes | Set exactly when instalments are left |
| `past_due_since` | `DATE` | yes | Set exactly when something is overdue |
| `times_restructured` | `SMALLINT` | no | `>= 0` |
| `pledged_amount` | Money | no | `>= 0`; of the member's deposits |

Privileges: `SELECT, INSERT, DELETE`, `UPDATE` of the stamps. As built (`V148`): a loan has the id of
its line, so the line needs no reference to it. `uq_loan_account_number` leaves out cancelled loans:
a reversed batch cancels what it opened, and the corrected one brings the same numbers in again.

## Permissions

Block `47000000-…`, module `lending`, all `TENANT` scope, held by the administrators only (`V23`'s
rule). Each migration seeds its own with `kind`, `grant_scope` and view requirements.

| Id | Code | Kind, risk | Added by |
| --- | --- | --- | --- |
| `…001` | `loan_policy.view` | `VIEW`, `LOW` | #606 |
| `…002` | `loan_policy.propose` | `MUTATION`, `MEDIUM` | #606 |
| `…003` | `loan_policy.approve` | `MUTATION`, `HIGH` | #606 |
| `…004` | `loan_insider.view` | `VIEW`, `MEDIUM` | #606 |
| `…005` | `loan_insider.propose` | `MUTATION`, `MEDIUM`; requires `member.view` too | #606 |
| `…006` | `loan_insider.approve` | `MUTATION`, `HIGH` | #606 |
| `…007` | `core_capital.view` | `VIEW`, `LOW` | #606 |
| `…008` | `core_capital.propose` | `MUTATION`, `MEDIUM` | #606 |
| `…009` | `core_capital.approve` | `MUTATION`, `HIGH` | #606 |
| `…010` | `loan.view` | `VIEW`, `LOW` | #606 |
| `…011` | `loan_finances.view` | `VIEW`, `MEDIUM` | #606 |
| `…012` | `loan.appraise` | `MUTATION`, `MEDIUM`; requires `loan_finances.view` too | #606 |
| `…013` | `loan.recommend` | `MUTATION`, `MEDIUM` | #606 |
| `…014` | `loan.approve` | `MUTATION`, `HIGH` | #606 |
| `…015` | `loan.committee_approve` | `MUTATION`, `HIGH` | #606 |
| `…016` | `loan.board_approve` | `MUTATION`, `HIGH` | #606 |
| `…017` | `loan.disburse` | `MUTATION`, `HIGH` | #606 |
| `…018` | `loan_product.view` | `VIEW`, `LOW` | #605 |
| `…019` | `loan_product.propose` | `MUTATION`, `MEDIUM` | #605 |
| `…020` | `loan_product.approve` | `MUTATION`, `HIGH` | #605 |
| `…021` | `loan_application.capture` | `MUTATION`, `MEDIUM`; requires `loan.view` and `member.view` | #608 |
| `…022` | `loan.offset` | `MUTATION`, `HIGH`; requires `loan.view` | #611 |
| `…023` | `loan_waiver.request` | `MUTATION`, `MEDIUM`; requires `loan.view` | #614 |
| `…024` | `loan_waiver.approve` | `MUTATION`, `HIGH`; requires `loan.view` | #614 |

Every stage code requires `loan.view`. The person who captures an application also submits it,
withdraws it and records the acceptance. Reads of applications and loans are target-aware on their
branch (ADR 0030); products, policies, the register and core capital are the whole society's. A
stage of the scope `TENANT` asks for its permission tenant-wide, one of the scope `BRANCH` on the
application's branch.

## Changes outside `lending`

| Object | Change | Issue |
| --- | --- | --- |
| `AuthorityOperationClass` | `LOAN_APPROVE`; `LOAN_WAIVE` (code only) | #606; #614 |
| `AccountRole` | `INSURANCE_PAYABLE` (code only) | #605 |
| Posting rules | A fact stated as zero gives no line (code only) | #609 |
| `reference_sequence` | The counter `LOAN_APPLICATION`, which its first use creates (no rows) | #608 |
| `deposits`' base package | The port `SavingsCredits` and its event `LOAN_TO_SAVINGS` (code only) | #610 |
| `BylawParameterKey`, `RegulatoryParameterCatalog`, `TenantSettingCatalog` | The keys and switches of ADR 0069 (code only) | as listed there |
| `notification_template` | Default messages (rows) | #617 |

## Proofs

Read-only queries under `docs/operations/sql/`, each run by the daily sweep and tested with a
planted violation.

| Proof | Holds | Added by |
| --- | --- | --- |
| Positions | Each balance's principal, fees and penalties equal the sums of its movements | #609 |
| Principal | For each branch, the loans' principal equals the `LOAN_PRINCIPAL` account | #609 |
| Accrued interest | For each branch, the loans' accrued interest equals the `ACCRUED_INTEREST_RECEIVABLE` account but for what the last runs carry | #609, #612 |
| Fees | For each branch, fees and penalties due equal the fees receivable that `lending` posted | #609 |
| Schedules | The principal of the running schedule equals what was outstanding when it was made | #609 |
| Days | No calendar day between the first and the last run is missing | #612 |
| Pledges | No loan that is closed and no application that was withdrawn still holds a pledge; `loan-positions.sql` alone finds it, because `lending` reads no table of `deposits` | #613 |

## Personal data

| Table | What | On erasure |
| --- | --- | --- |
| `loan_application` | Finances, appraisal figures | The envelopes are removed |
| `loan_application`, `loan_decision`, `loan_adjustment` | Purpose and reasons | Overwritten with a fixed text |
| `loan_document` | The files | Purged from the document store |
| `loan_insider` | That a person is an insider and whose relative | When either member is erased, the relationship is overwritten with `OTHER` and a rejection's reason with a mark |

A member with a running loan cannot be erased, because they cannot leave. `lending` registers a
`MemberDataEraser` for each, a `TenantCiphertextSource` for the envelopes, and a `MemberHoldings`
for the access export.

## Quoted clauses

GN 675 of 2019 (Tanzania), read on 2026-12-30.

> 30.(2) The credit committee shall not approve a loan unless the loan is partially or fully
> secured.

> 35.(1) A SACCOS shall not grant a loan to a board or committee member or their related parties
> unless such a loan has been approved by the majority of the board members.

> 37.(1) A member may repay a loan prior to its maturity in whole or in part on any business day
> without being penalized. (2) Subject to subregulation (1), where the loan is paid in full prior to
> its maturity, the borrower shall not be required to pay interest for the remaining period to
> maturity.

> 39.(3) Where a member of a SACCOS defaults in the repayment of a loan or of an instalment of a
> loan, such member shall not be granted another loan until pays the existing loan.

> 41.(1) A SACCOS shall suspend the accrual of interest on delinquent loans and advances once a loan
> is delinquent for ninety days. (2) Any accrued but uncollected interest on loans referred to under
> subregulation (1) shall be reversed and placed in suspense.
