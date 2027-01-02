# Credit Risk Schema

This document is the database-design authority for epic #621 (E6B Credit risk). [ADR
0070](../adr/0070-credit-risk.md) records the decisions (D1-D13), the owner decisions (O1-O6) and
the design points (N1-N14) it implements. Built so far: the two control
classes and the permission `…001`, by `V149__credit_risk_vocabulary.sql` (#623); the guarantees,
what they hold and the permissions `…002` to `…004`, by `V150__guarantees.sql` (#625).

Each sub-issue transcribes its tables. If implementation proves a change is required, change this
document (and ADR 0070 where a decision moves) first, then write the forward-only migration.

## Conventions

The shorthands **STD**, **APP**, **TENANT**, **FK(x)**, **DECISION**, Money, Percent and Envelope,
and the rules for every table, are those of [the lending schema](lending-erd.md#conventions). Here:

- Nothing grants `DELETE`, except on `credit_risk_opening_line`.
- **DECISION** holds no CHECK that the two people differ: `self_approved` is true exactly when they
  do not, which the service allows only while the switch of the act is off (N11).
- A class is one of `PERFORMING`, `WATCH`, `SUBSTANDARD`, `DOUBTFUL`, `LOSS`, in this order.
- No row copies a loan's balance but a provision line and a write-off, which are evidence of one
  day.

## Entity relationships

```mermaid
erDiagram
    member ||--o{ guarantee : "guarantees"
    loan_application |o--o{ guarantee : "secured by"
    loan_account |o--o{ guarantee : "secured by"
    guarantee |o--o| guarantee : "replaces"
    guarantee ||--o{ guarantee_lien : "held on"
    guarantee_lien }o--|| deposit_account : "money of"
    guarantee ||--o{ guarantee_movement : "moves"
    guarantee ||--o{ guarantee_notice : "told by"
    collateral_rule }o--|| organisation : "set by"
    member |o--o{ collateral_item : "owns"
    collateral_item ||--o{ collateral_valuation : "valued"
    collateral_item ||--o{ collateral_charge : "charged"
    collateral_item ||--o{ collateral_insurance : "insured"
    collateral_item ||--o{ collateral_document : "evidenced by"
    collateral_item ||--o{ loan_collateral : "secures"
    collateral_item ||--o{ collateral_discharge : "given back by"
    loan_application |o--o{ loan_collateral : "secured by"
    loan_account ||--|| loan_classification : "class"
    loan_account ||--o{ loan_classification_change : "moved"
    loan_account ||--o{ classification_exception : "overridden by"
    classification_run }o--o| journal_entry : "posted as"
    limit_breach }o--|| organisation : "of"
    loan_account ||--o{ arrears_case : "followed by"
    arrears_case ||--o{ collection_action : "actions"
    loan_account ||--o{ recovery : "recovered by"
    recovery ||--o{ recovery_line : "from"
    recovery_line }o--o| guarantee : "called"
    provision_run ||--o{ provision_line : "lines"
    provision_line }o--|| loan_account : "provides for"
    ecl_matrix ||--o{ ecl_rate : "rates"
    provision_run }o--o| ecl_matrix : "under"
    loan_account ||--o{ write_off : "written off by"
    write_off ||--o{ write_off_decision : "decided by"
    write_off ||--o{ write_off_recovery : "recovered"
    opening_balance_batch ||--o{ credit_risk_opening_line : "detailed by"
```

## Guarantees (#625)

### `guarantee`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `guarantor_member_id` | `UUID` | no | FK(member); never the borrower (service rule) |
| `loan_application_id` | `UUID` | yes | FK; null for a guarantee loaded from the old books |
| `loan_account_id` | `UUID` | yes | FK; set when the loan is opened |
| `borrower_member_id` | `UUID` | no | FK(member); `<> guarantor_member_id` |
| `branch_id` | `UUID` | no | FK(branch); the branch of the loan, where reads and acts are checked |
| `currency_code` | `CHAR(3)` | no | |
| `amount` | Money | no | `> 0`; what the guarantor agreed to. Never changed |
| `release_rule` | `TEXT` | no | `PRO_RATA`, `ON_PAYOFF`; copied from the product version |
| `status` | `TEXT` | no | `REQUESTED`, `ACTIVE`, `RELEASED`, `CANCELLED` |
| `member_acknowledgement_id` | `UUID` | yes | FK; the consent, which names this row as its subject. Null only for an imported one |
| `secured_principal` | Money | yes | `> 0`, set exactly from `ACTIVE`: the principal owed when it became active, in whose proportion it falls |
| `exposure` | Money | no | `>= 0`, `<= amount`; the sum of the movements; above zero only when `ACTIVE` |
| `shortfall` | Money | no | `>= 0`, `<= exposure`; what of the exposure no lien holds, after an undone repayment (N3) |
| `replaces_guarantee_id` | `UUID` | yes | FK(guarantee); one live row for each |
| `activated_on`, `ended_on` | `DATE` | yes | Set exactly from `ACTIVE`, and for `RELEASED` |
| `proposed_by`, `proposed_at`, `approved_by`, `approved_at`, `self_approved` | | yes | A substitution's or an import's decision: the last three together, and only with the first two |

At least one of the application and the loan is set. One row that is `REQUESTED` or `ACTIVE` for
each guarantor and application, and for each guarantor and loan. Indexes on the
guarantor, on the application and on the loan, whatever the status. Privileges: `SELECT, INSERT`,
`UPDATE` of everything from `loan_account_id` on that an act changes, never the two members, the
application, the amount or the rule.

### `guarantee_lien`

STD, TENANT. One hold of #590 that a guarantee has on one account of the guarantor.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `guarantee_id`, `deposit_account_id` | `UUID` | no | FK each; unique together |
| `hold_reference` | `TEXT` | no | `<guarantee id>:<account id>`; the pledge's reference, unique for the tenant |
| `amount` | Money | no | `>= 0`; what it holds now |

Privileges: `SELECT, INSERT`, `UPDATE (amount)` and the stamps. `creditrisk` reads no table of
`deposits`: the key alone ties them.

### `guarantee_movement`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `guarantee_id` | `UUID` | no | FK |
| `movement_type` | `TEXT` | no | `PLACED`, `REDUCED`, `RESTORED`, `CALLED`, `RELEASED` |
| `amount` | Money | no | Signed, not zero: above zero for `PLACED` and `RESTORED`, below for the others |
| `exposure_after` | Money | no | `>= 0` |
| `loan_movement_id` | `UUID` | yes | FK; what caused it. Null for a substitution or an application given up |
| `value_date` | `DATE` | no | |

Index `(organisation_id, guarantee_id, id)`. Privileges: `SELECT, INSERT`.

`loan_product_version` gains `guarantee_release_rule` (`TEXT NOT NULL DEFAULT 'PRO_RATA'`, the two
values above). The default states what versions approved before it mean.

## Collateral (#626)

### `collateral_rule`

STD, TENANT, DECISION. What part of a value counts for one type. `collateral_type`,
`counted_percent` (Percent), `status` (`PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`,
`SUPERSEDED`), `effective_from` and `effective_to`, with the exclusion and the one `PENDING` of
`approval_policy` by type. Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns and
`effective_to`.

### `collateral_item`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `item_number` | `TEXT` | no | 1-30, unique for the tenant; from the counter `COLLATERAL` |
| `branch_id` | `UUID` | no | FK; where it is kept, and whose people see it |
| `member_id` | `UUID` | yes | FK; its owner, when a member |
| `collateral_type` | `TEXT` | no | `LAND`, `BUILDING`, `VEHICLE`, `EQUIPMENT`, `LIVESTOCK`, `HOUSEHOLD`, `SECURITIES`, `OTHER` |
| `currency_code` | `CHAR(3)` | no | |
| `details_enc` | Envelope | no | Description, registration number, place, and the owner's name when not a member |
| `registration_index` | `BYTEA` | yes | 32 bytes, the blind index of the registration number; unique among items that are not `DISCHARGED`, so nothing is pledged twice |
| `status` | `TEXT` | no | `REGISTERED`, `DISCHARGED` |
| `discharged_on` | `DATE` | yes | Set exactly when `DISCHARGED` |

Privileges: `SELECT, INSERT`, `UPDATE (details_enc, registration_index, status, discharged_on)` and
the stamps.

### `collateral_valuation`, `collateral_charge`, `collateral_insurance`

APP, TENANT, FK(collateral_item) each. Privileges: `SELECT, INSERT`. The latest by date, then by id,
counts.

| Table | Columns |
| --- | --- |
| `collateral_valuation` | `value` Money `> 0`; `valued_on` `DATE`; `valuer` `TEXT` 1-200; `valuer_reference` `TEXT` null, 1-100; `independent` `BOOLEAN` |
| `collateral_charge` | `event` `REGISTERED` or `LIFTED`; `registry` `TEXT` 1-200; `registry_reference` `TEXT` 1-100; `registered_on` `DATE` |
| `collateral_insurance` | `insurer` `TEXT` 1-200; `policy_reference` `TEXT` 1-100; `insured_amount` Money `> 0`; `covers_from`, `covers_to` `DATE`, ordered |

### `collateral_document`

STD, TENANT. `collateral_item_id`, `document_type` (`TITLE`, `OWNER_AUTHORISATION`, `VALUATION`,
`CHARGE`, `INSURANCE`, `RELEASE`, `OTHER`), `stored_object_id` (FK, unique), `status` (`CURRENT`,
`REMOVED`). Privileges: `SELECT, INSERT`, `UPDATE (status)` and the stamps.

### `loan_collateral`

STD, TENANT. Which loan an item secures.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `collateral_item_id` | `UUID` | no | FK |
| `loan_application_id`, `loan_account_id` | `UUID` | yes | FK each; at least one |
| `amount` | Money | no | `> 0`; the part of the item's counted value given to this loan |
| `status` | `TEXT` | no | `PLEDGED`, `RELEASED` |
| `released_on` | `DATE` | yes | Set exactly when `RELEASED` |

One `PLEDGED` for each item and application, and for each item and loan. The sum for an item stays
within its counted value (service, under the item's lock). Privileges: `SELECT, INSERT`, `UPDATE
(loan_account_id, status, released_on)` and the stamps.

### `collateral_discharge`

STD, TENANT, DECISION. `collateral_item_id`; `loan_collateral_id` null (the one loan it is taken
off; null gives the whole item back); `request_reason` 1-500, reason; `status` `PENDING`,
`APPROVED`, `REJECTED`, `WITHDRAWN`. One `PENDING` for each item. Privileges: `SELECT, INSERT`,
`UPDATE` of the decision columns and the reason.

## Classes (#628) and interest in suspense (#629)

### `loan_classification`

The position. Key `(loan_account_id)`, so no `id`; it has `guid`, the audit columns, `row_version`
and `organisation_id`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id`, `branch_id` | `UUID` | no | FK each; copied, for the worst class of a borrower and for lists |
| `class` | `TEXT` | no | The result |
| `class_by_days` | `TEXT` | no | Of its own days past due, before anything else |
| `cause` | `TEXT` | no | `DAYS`, `RESTRUCTURE`, `BORROWER`, `EXCEPTION`, `OPENING`; which one decided `class` |
| `classified_on` | `DATE` | no | The last day a run looked at it |
| `class_since` | `DATE` | no | |
| `on_time_since` | `DATE` | yes | The day after it was last late; null while it is late |
| `restructured_on` | `DATE` | yes | Set while the restructure holds its class |
| `class_at_restructure` | `TEXT` | yes | Set exactly with the last |
| `times_restructured` | `SMALLINT` | no | `>= 0` |
| `interest_suspended_since` | `DATE` | yes | |
| `interest_in_suspense` | Money | no | `>= 0`; above zero only with the last. What the ledger holds for this loan |
| `interest_capitalised` | Money | no | `>= 0`; suspended interest that a restructure added to the principal and that is still no income (N6) |
| `pack_version_id` | `UUID` | no | FK(regulatory_pack_version): whose bands |

Index `(organisation_id, class)`, `(organisation_id, member_id)`. Privileges: `SELECT, INSERT,
UPDATE`.

### `loan_classification_change`

APP, TENANT. `loan_account_id`, `changed_on`, `from_class` null for the first, `to_class`, `cause`,
`days_past_due`, `classification_exception_id` null. Unique for the loan and day. Privileges:
`SELECT, INSERT`.

### `classification_run`

STD, TENANT. One day of one branch, `uq_classification_run (organisation_id, branch_id, run_on)`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `branch_id`, `run_on` | `UUID`, `DATE` | no | |
| `status` | `TEXT` | no | `RUNNING`, `DONE`; one `RUNNING` for a branch |
| `last_loan_id` | `UUID` | yes | How far the batches are |
| `loans`, `changed` | `INTEGER` | no | `>= 0` |
| `suspense_change` | Money | no | What the day moved into suspense, signed, in whole minor units |
| `journal_entry_id` | `UUID` | yes | FK; set exactly when `DONE` and the last is not zero |

Suspense is kept for each loan in whole minor units, rounded down, so the sum posts exactly. The
last three columns are #629's use; #628 writes them as zero and null. Privileges: `SELECT, INSERT`,
`UPDATE` of what a run changes and the stamps.

### `classification_exception`

STD, TENANT, DECISION. `loan_account_id`, `class`, `request_reason` 1-500 (reason), `starts_on`,
`ends_on` (later, at most 90 days), `ended_early_on` null, `status` `PENDING`, `APPROVED`,
`REJECTED`, `WITHDRAWN`. An exclusion keeps the `APPROVED` ones of a loan apart; one `PENDING` for
each loan. Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns, `ended_early_on` and the
reason.

The migration also widens `chk_regulatory_parameter_value_type` for `BAND_TABLE`.

## Limits (#624, #635)

### `limit_breach`

STD, TENANT. Opened and closed by the daily step alone.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `limit_type` | `TEXT` | no | `INSIDERS`, `SINGLE_BORROWER`, `SECTOR`, `PRODUCT`, `EMPLOYER` |
| `subject_member_id`, `subject_product_id`, `subject_employer_id` | `UUID` | yes | FK each; at most one, as the type says |
| `subject_code` | `TEXT` | yes | The sector; set exactly for `SECTOR` |
| `limit_percent`, `actual_percent` | `NUMERIC(12, 6)` | no | `>= 0`; the second as it was last seen |
| `opened_on`, `seen_on` | `DATE` | no | Ordered |
| `closed_on` | `DATE` | yes | |

One open row for each type and subject (`NULLS NOT DISTINCT`). Privileges: `SELECT, INSERT`, `UPDATE
(actual_percent, limit_percent, seen_on, closed_on)` and the stamps.

## Arrears and notices (#630)

### `arrears_case`

STD, TENANT. `loan_account_id`, `member_id`, `branch_id` (FK each), `opened_on`, `closed_on` null,
`officer_id` null (a person of the society), `notice_given_on` null (the written notice before
recovery). One open for each loan. Privileges: `SELECT, INSERT`, `UPDATE (officer_id, closed_on,
notice_given_on)` and the stamps.

### `collection_action`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `arrears_case_id` | `UUID` | no | FK |
| `action_type` | `TEXT` | no | `CALL`, `MESSAGE`, `VISIT`, `LETTER`, `NOTICE`, `PROMISE`, `NOTE` |
| `acted_on` | `DATE` | no | |
| `promised_on`, `promised_amount` | `DATE`, Money | yes | Both exactly for a `PROMISE` |
| `details_enc` | Envelope | yes | What was said |
| `stored_object_id` | `UUID` | yes | FK; the letter |

Privileges: `SELECT, INSERT` and `UPDATE (details_enc)`, which erasure and a change of key need; so
it has the stamps of STD too.

### `guarantee_notice`

APP, TENANT. What a guarantor was told: `guarantee_id`, `notice_type` (`DEFAULT`, `STATEMENT`,
`RECOVERY`), `period_key` (`TEXT`, 1-40: the case or the month), `sent_on`. Unique for the three
first, so a message is asked for once. Privileges: `SELECT, INSERT`.

The migration adds the default templates of four events, SMS and e-mail, in `en` and `sw`, without
an amount: a guaranteed loan is late, the yearly word on it, a recovery from a guarantor, and the
notice before recovery to the borrower.

## Recovery (#631)

### `recovery`

STD, TENANT, DECISION. One act on one loan.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_account_id`, `branch_id` | `UUID` | no | FK each |
| `kind` | `TEXT` | no | `GUARANTORS`, `COLLATERAL_SALE` |
| `amount` | Money | no | `> 0`; what was asked for |
| `recovery_order` | `TEXT` | yes | `PROPORTIONAL`, `IN_SEQUENCE`; exactly for `GUARANTORS`: the by-law when it was asked |
| `collateral_item_id`, `sold_on` | `UUID`, `DATE` | yes | Exactly for `COLLATERAL_SALE` |
| `request_reason` | `TEXT` | no | 1-500; reason |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` |

One `PENDING` for each loan. The borrower's own deposits and shares go through `deposit_offset` and
`share_offset`, which need no row here. Privileges: `SELECT, INSERT`, `UPDATE` of the decision
columns and the reason.

### `recovery_line`

APP, TENANT. What one account of one guarantor paid, and so the guarantor's claim on the borrower.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `recovery_id`, `guarantee_id` | `UUID` | no | FK each |
| `deposit_account_id` | `UUID` | no | FK; unique for the recovery |
| `amount` | Money | no | `> 0` |
| `journal_entry_id` | `UUID` | no | FK(journal_entry) |

Written when the recovery is approved. Privileges: `SELECT, INSERT`.

`loan_movement.paid_from` admits `GUARANTOR`, and `deposit_movement`'s offset a lien of the kind
`GUARANTEE_LIEN`. Both are decided again with #631, which reads what those two CHECKs say then.

## Provisions (#632) and expected loss (#633)

### `provision_run`

STD, TENANT, DECISION. `proposed_by` is null when the system computed it. Its CHECK on the decision
counts `COMPUTING` as undecided, as `PENDING` is: both hold no decision, and so does `SUPERSEDED`
when the run was superseded before anybody decided on it.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `run_on` | `DATE` | no | The day it provides for |
| `currency_code` | `CHAR(3)` | no | |
| `status` | `TEXT` | no | `COMPUTING`, `PENDING`, `APPROVED`, `REJECTED`, `SUPERSEDED`; one that is `COMPUTING` or `PENDING` |
| `basis` | `TEXT` | no | `PRUDENTIAL`, `EXPECTED_LOSS`: what the ledger holds |
| `rates_missing` | `BOOLEAN` | no | The pack wants the expected loss and no matrix is approved (O6) |
| `ecl_matrix_id` | `UUID` | yes | FK; set exactly when a matrix was used |
| `pack_version_id` | `UUID` | no | FK |
| `last_loan_id`, `loans` | `UUID`, `INTEGER` | yes, no | How far the batches are |
| `exposure`, `prudential`, `expected_loss` | Money | no | `>= 0`; the sums of its lines |
| `accrued_interest`, `month_interest` | Money | no | `>= 0`; for the share of accrued income (LN 95 reg 42) |

One `APPROVED` for each day, and none before the last approved one. Privileges: `SELECT, INSERT`,
`UPDATE` of the decision columns and of what the computation fills in, which the service writes only
while it is `COMPUTING`.

### `provision_line`

APP, TENANT. `provision_run_id` and `loan_account_id` (unique together), `branch_id`, `class`,
`restructured`, `days_past_due`, `exposure` (what is owed less suspense), `security_deducted`,
`prudential_percent`, `prudential`, `stage` (1-3), `expected_loss_percent`, `expected_loss`. The
last three are all null or none is. Every amount is `>= 0`. Privileges: `SELECT, INSERT`.

### `provision_journal`

APP, TENANT. What approving a run posted: `provision_run_id`, `branch_id`, `journal_entry_id`,
`allowance_change` and `reserve_change` (Money, signed, not both zero). Unique for the run and
branch. Privileges: `SELECT, INSERT`.

### `loan_allowance`

What the allowance holds for each loan. Key `(loan_account_id)`, with `guid`, the audit columns,
`row_version` and `organisation_id`: `branch_id`, `allowance` (Money, `>= 0`) and `provision_run_id`
(null before the first). An approved run sets it, a write-off uses it, and the proof adds it up.

What recoveries returned to the allowance is on no loan: it is the sum of `write_off_recovery` since
the last approved run, which that run absorbs. Privileges: `SELECT, INSERT, UPDATE`.

### `ecl_matrix`

STD, TENANT, DECISION. `version_number` (unique), `status` (`PENDING`, `APPROVED`, `REJECTED`,
`WITHDRAWN`, `SUPERSEDED`), `effective_from`, `effective_to`, `method` (`TEXT`, 1-2000: how the
rates were found, for the auditor). The exclusion and one `PENDING`, as `approval_policy`.
Privileges: `SELECT, INSERT`, `UPDATE` of the decision columns and `effective_to`.

### `ecl_rate`

APP, TENANT. `ecl_matrix_id`, `loan_product_id` null for every other product, `stage` (1-3),
`rate_percent` (Percent). Unique (`NULLS NOT DISTINCT`) for the first three. Privileges: `SELECT,
INSERT`.

#633 also widens `chk_gl_account_designation` for `LOAN_LOSS_RESERVE` (postable, non-contra,
non-control, non-manual `EQUITY`).

## Write-off (#634)

### `write_off`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `loan_account_id`, `branch_id` | `UUID` | no | FK each |
| `proposed_by`, `proposed_at` | `UUID`, `TIMESTAMPTZ` | yes, no | The first null when the system proposed it |
| `reason_code` | `TEXT` | no | `LONG_OVERDUE`, `UNCOLLECTIBLE`, `BORROWER_DECEASED`, `INSOLVENT`, `OTHER` |
| `request_reason` | `TEXT` | yes | 1-500; reason; set for a person's |
| `authority_reference` | `TEXT` | yes | 1-200; the regulator's approval for an insider's |
| `quorum` | `SMALLINT` | no | 1-15; copied from the policy's board stage, with its `rejection_rule` |
| `rejection_rule` | `TEXT` | no | |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`; one `PENDING` and one `APPROVED` for each loan |
| `self_approved` | `BOOLEAN` | no | The proposer was among those who approved |
| `written_off_on` | `DATE` | yes | With the next five, set exactly when `APPROVED` |
| `principal`, `interest`, `fees`, `penalty` | Money | yes | `>= 0`, not all zero |
| `journal_entry_id` | `UUID` | yes | FK |
| `recovered` | Money | no | `>= 0`, not above the four; the memorandum balance is the difference |

Privileges: `SELECT, INSERT`, `UPDATE` of the status, the result, `authority_reference`,
`self_approved`, `recovered`, the reason and the stamps.

### `write_off_decision`

APP, TENANT. `write_off_id`, `decided_by`, `decision` (`APPROVE`, `REJECT`), `reason` null (1-500,
set for a rejection). One for each person. Privileges: `SELECT, INSERT`, `UPDATE (reason)` for
erasure.

### `write_off_recovery`

APP, TENANT. `write_off_id`, `source_reference` (unique for the tenant), `amount` (Money, not zero;
below zero for an undone receipt), `to_allowance` (`BOOLEAN`), `received_on`, `journal_entry_id`,
`reverses_recovery_id` null (unique). Privileges: `SELECT, INSERT`.

`loan_account.status` admits `WRITTEN_OFF`, which has no `closed_on` until the memorandum is
recovered whole, and `loan_movement.movement_type` admits `WRITE_OFF`, with no part above zero.

## Opening (#636)

### `credit_risk_opening_line`

STD, TENANT. `opening_balance_batch_id` (FK) and `legacy_number` (the loan's in the same batch,
unique together), `class`, `times_restructured`, `class_at_restructure` and `restructured_on` (both
or neither), `on_time_since`, `interest_in_suspense`, `allowance` (Money, `>= 0`), and for a loan
that was written off before: `written_off_on`, `written_off_principal`, `written_off_interest`,
`written_off_charges`, `written_off_recovered` (all or none; then the two amounts before are zero),
with `member_id`, `branch_id` and `loan_product_id`, because `loan_opening_line` states running
loans only. Privileges: `SELECT, INSERT, DELETE`, `UPDATE` of the stamps.

## Permissions

Block `48000000-…`, module `creditrisk`, all `TENANT` scope, held by the administrators only
(`V23`'s rule). Each migration seeds its own with `kind`, `grant_scope` and view requirements.

| Id | Code | Kind, risk | Added by |
| --- | --- | --- | --- |
| `…001` | `credit_risk.view` | `VIEW`, `LOW`; classes, provisions, write-offs and the approvals list | #623 |
| `…002` | `guarantee.view` | `VIEW`, `MEDIUM` | #625 |
| `…003` | `guarantee.capture` | `MUTATION`, `MEDIUM`; requires `loan.view` and `member.view` too | #625 |
| `…004` | `guarantee.approve` | `MUTATION`, `HIGH`; substitutions and imports | #625 |
| `…005` | `collateral.view` | `VIEW`, `MEDIUM` | #626 |
| `…006` | `collateral.manage` | `MUTATION`, `MEDIUM` | #626 |
| `…007` | `collateral.approve` | `MUTATION`, `HIGH`; rules and discharges | #626 |
| `…008` | `loan_class.propose_exception` | `MUTATION`, `MEDIUM` | #628 |
| `…009` | `loan_class.approve_exception` | `MUTATION`, `HIGH` | #628 |
| `…010` | `limit_breach.view` | `VIEW`, `LOW` | #624 |
| `…011` | `collection.view` | `VIEW`, `MEDIUM` | #630 |
| `…012` | `collection.manage` | `MUTATION`, `MEDIUM` | #630 |
| `…013` | `recovery.request` | `MUTATION`, `HIGH`; requires `collection.view` and `guarantee.view` | #631 |
| `…014` | `recovery.approve` | `MUTATION`, `HIGH`; requires the same | #631 |
| `…015` | `provision.prepare` | `MUTATION`, `MEDIUM` | #632 |
| `…016` | `provision.approve` | `MUTATION`, `HIGH` | #632 |
| `…017` | `ecl_matrix.propose` | `MUTATION`, `MEDIUM` | #633 |
| `…018` | `ecl_matrix.approve` | `MUTATION`, `HIGH` | #633 |
| `…019` | `write_off.propose` | `MUTATION`, `HIGH` | #634 |
| `…020` | `write_off.decide` | `MUTATION`, `HIGH` | #634 |

A mutation without a stated view requires `credit_risk.view`, and those of guarantees, collateral
and collections their own view. Reads that name a loan are target-aware on its branch (ADR 0030).

## Changes outside `creditrisk`

| Object | Change | Issue |
| --- | --- | --- |
| `chk_gl_account_control_kind` | `LOAN_LOSS_PROVISION`, `INTEREST_IN_SUSPENSE` | #623 |
| `AccountRole` | `LOSS_ALLOWANCE` and `INTEREST_IN_SUSPENSE` admit control accounts (code only) | #623 |
| `LoanSecurity`, `LoanInterests` (`lending`) | The steps of a loan, and who has an interest (code only) | #625 |
| `loan_product_version` | `guarantee_release_rule` | #625 |
| `chk_regulatory_parameter_value_type` | `BAND_TABLE` | #628 |
| `lending`'s restructure rules | The pack's number and the board (code only) | #628 |
| `accounting` | A read port for total assets; an entry for the reserve (code only) | #624; #633 |
| `deposits`: `DepositOffsets` | A guarantor's account and lien (code, and a CHECK if one is in the way) | #631 |
| `loan_movement`, `loan_account` | `GUARANTOR`; `WRITE_OFF`, `WRITTEN_OFF` | #631; #634 |
| `chk_gl_account_designation` | `LOAN_LOSS_RESERVE` | #633 |
| `ObligationType` | `WRITTEN_OFF_LOAN`, and the CHECKs of `payments` that list the types | #634 |
| `notification_template` | Default messages (rows) | #630 |

Every CHECK is widened `NOT VALID` and then validated where the table is a hot one.

## Proofs

Read-only queries under `docs/operations/sql/`, each run by the daily sweep and tested with a
planted violation.

| Proof | Holds | Added by |
| --- | --- | --- |
| Exposure | Each guarantee's exposure is the sum of its movements, and its liens and shortfall add up to it | #627 |
| Liens | No ended guarantee has a lien above zero | #627 |
| Classes | Every running loan has a class of the last day, and no day between runs is missing | #628 |
| Suspense | For each branch, the loans' `interest_in_suspense` equals the control account | #629 |
| Allowance | For each branch, `loan_allowance` and the recoveries not absorbed equal the control account | #632, #634 |
| Memorandum | Each write-off's `recovered` is the sum of its recoveries | #634 |

## Personal data

| Table | What | On erasure |
| --- | --- | --- |
| `collateral_item` | Details and the blind index | Removed: details become a fixed envelope, the index null |
| `collateral_document`, `collection_action` | Files | Purged from the document store |
| `collection_action` | Notes | Removed |
| Every `request_reason` and `decision_reason` | Reasons | Overwritten with a fixed text |
| `guarantee`, `recovery_line` | That a person guaranteed a loan, and what they paid | Kept: amounts and ids. Shown in the access export of both members, each without the other's name |

`creditrisk` registers a `MemberDataEraser`, a `TenantCiphertextSource` for `collateral_item` and
for `collection_action`, and a `MemberHoldings`.
