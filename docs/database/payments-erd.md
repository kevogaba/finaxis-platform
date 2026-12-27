# Payment Schema

This document is the database-design authority for epic #566 (E4 Payments, teller and check-off).
[ADR 0067](../adr/0067-payments-teller-and-check-off.md) records the decisions (D1-D15), workflows
(W1-W6), owner decisions (O1-O10) and design points (M1-M19) it implements. ADR 0067 is
**Accepted**, and every table below is built (`V113` to `V124`, and `V137`).

Each sub-issue transcribes its tables. If implementation proves a change is required, change this
document (and ADR 0067 where a decision moves) first, then write the forward-only migration.

## Conventions

| Shorthand | Meaning |
| --- | --- |
| **STD** | `id UUID PK DEFAULT uuidv7()`; `guid UUID NOT NULL DEFAULT uuidv7()` unique; `created_at TIMESTAMPTZ NOT NULL`; `created_by UUID` null; `updated_at TIMESTAMPTZ NOT NULL`; `updated_by UUID` null; `row_version BIGINT NOT NULL DEFAULT 0 CHECK (>= 0)` |
| **APP** | `id`, `guid`, `created_at`, `created_by` only (append-only) |
| **TENANT** | `organisation_id UUID NOT NULL` FK `organisation (id)`, and `UNIQUE (organisation_id, id)` |
| **FK(x)** | Composite `(organisation_id, x_id)` to the target's `(organisation_id, id)` |
| **DECISION** | `proposed_by UUID NOT NULL`, `proposed_at TIMESTAMPTZ NOT NULL`, `decided_by UUID`, `decided_at TIMESTAMPTZ`, `decision_reason TEXT`, `self_approved BOOLEAN NOT NULL DEFAULT FALSE`, with the checks below |
| Money | `NUMERIC(23, 6)`, the ledger's type |
| Envelope | `TEXT`, a `TenantDataCipher` envelope; its table registers a `TenantCiphertextSource` |

**DECISION's checks:** decided exactly when no longer `PENDING`; the decider of a rejection is not
the proposer; `self_approved` is true exactly when an approval's decider is the proposer, which the
service allows only while the tenant has the switch off (M18); a withdrawal is the proposer's; a
reason of 1-500 characters, not only spaces, exactly when `REJECTED`. "Decision columns" in a grant
means `status`, `decided_by`, `decided_at`, `decision_reason`, `self_approved`, `updated_at`,
`updated_by` and `row_version`; "stamps" means the last three.

Rules for every table:

- The application role gets what each table states, after a `REVOKE ALL`. Nothing grants `DELETE`,
  `TRUNCATE`, `REFERENCES` or `TRIGGER`. Each table is listed in `NarrowedTablePrivileges`,
  `ApplicationRolePrivilegesTests` and `SegregationRegistry`.
- Actor columns have no foreign key: the record outlives the actor (`V47`).
- No trigger (ADR 0024).
- No member name, number, phone, account, narrative or reason in an audit row, log, metric or job
  argument. Refusals never state an amount.
- A journal is named by id only. No table copies a journal line.
- A typed reason is personal data where it can name a person: exported with the member, and
  overwritten with a fixed text by erasure (ADR 0064 S18). "Reason" in a grant means that.
- Every migration is safe on a tenant in use: it adds tables and codes, and rewrites no row.

## Entity relationships

```mermaid
erDiagram
    branch ||--o{ settlement_account : "keeps"
    gl_account_mapping_set ||--o{ settlement_account : "posts through"
    file_profile ||--o{ settlement_account : "statement layout"
    branch ||--o{ till : "sits in"
    till ||--o{ till_session : "opened as"
    till ||--o{ till_movement : "moves"
    till_session ||--o{ till_movement : "during"
    till ||--o{ cash_transfer : "from or to"
    settlement_account ||--o{ cash_transfer : "from or to"
    till_session ||--o{ teller_approval : "asks"
    settlement_account ||--o{ statement_import : "statements"
    statement_import ||--o{ statement_line : "holds"
    member ||--o{ member_payout_account : "is paid at"
    payout_batch ||--o{ payout_instruction : "exports"
    settlement_account ||--o{ receipt : "receives"
    till_session ||--o{ receipt : "takes cash"
    receipt |o--o{ receipt : "split into"
    receipt ||--o{ receipt_allocation : "pays"
    receipt ||--o{ receipt_reversal : "asked to undo"
    receipt ||--o| suspense_item : "unidentified as"
    suspense_item ||--o{ suspense_resolution : "resolved by"
    receipt ||--o| cheque : "by cheque"
    payout_instruction ||--o| cheque : "by cheque"
    statement_line }o--o| receipt : "matches"
    statement_line }o--o| payout_instruction : "matches"
    statement_line ||--o| reconciliation_exception : "raises"
    employer ||--o{ checkoff_cycle : "monthly"
    checkoff_cycle ||--o{ checkoff_schedule_line : "expects"
    checkoff_cycle ||--o{ checkoff_remittance : "receives"
    checkoff_remittance ||--o{ checkoff_remittance_line : "holds"
    checkoff_remittance_line |o--o| receipt : "becomes"
```

## Profiles and settlement accounts (#568)

### `file_profile`

STD, TENANT. One file layout. It never changes; a new layout is a new row (M9).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `code` | `TEXT` | no | `^[A-Z][A-Z0-9_]{0,39}$`; unique per tenant |
| `name` | `TEXT` | no | 1-200, not only spaces |
| `kind` | `TEXT` | no | `STATEMENT`, `PAYOUT_BATCH`, `CHECKOFF_SCHEDULE`, `CHECKOFF_REMITTANCE` |
| `format` | `TEXT` | no | `CSV`, `CAMT_053`, `MT940`; the last two for `STATEMENT` only |
| `definition` | `JSONB` | no | An object, at most 16 KiB; its fields are [below](#profile-definitions), checked by the service |
| `status` | `TEXT` | no | `ACTIVE`, `RETIRED` |

The definition is empty exactly when the format is a published one. Privileges: `SELECT, INSERT`,
`UPDATE (status, stamps)`.

### `settlement_account`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `CLOSED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `code` | `TEXT` | no | `^[A-Z][A-Z0-9_]{0,39}$`; unique per tenant among rows not rejected or withdrawn, so a closed account keeps its code |
| `name` | `TEXT` | no | 1-200 |
| `kind` | `TEXT` | no | `BANK`, `MOBILE_MONEY_FLOAT`, `CHEQUE_CLEARING` |
| `branch_id` | `UUID` | no | FK(branch); the branch it posts in (M3) |
| `currency_code` | `CHAR(3)` | no | The functional currency |
| `mapping_set_id` | `UUID` | no | FK to `gl_account_mapping_set` (M2) |
| `gl_account_id` | `UUID` | no | FK(gl_account); the set's `SETTLEMENT` account, unique per tenant among `PENDING` and `APPROVED` rows |
| `provider_code` | `TEXT` | yes | The tenant's own label; no code reads it |
| `account_number_enc` | Envelope | yes | The society's own account number |
| `account_number_masked` | `TEXT` | yes | Set with it |
| `statement_profile_id` | `UUID` | yes | FK(file_profile), kind `STATEMENT` |
| `payout_profile_id` | `UUID` | yes | FK(file_profile), kind `PAYOUT_BATCH` |
| `statement_expected` | `BOOLEAN` | no | Whether a statement is due each business day (M14) |
| `float_minimum`, `float_maximum` | Money | yes | `>= 0`, the maximum not below the minimum |
| `closed_by`, `closed_at` | `UUID`, `TIMESTAMPTZ` | yes | Set exactly when `CLOSED` |

A change to an approved account is a new row that supersedes nothing: its profiles, float limits,
name and `statement_expected` are edited with an audit row and a configuration change, while its
kind, branch, currency, set and account never change. Privileges: `SELECT, INSERT`, `UPDATE`
on the decision and closing columns, `name`, the profile, float and `statement_expected` columns,
and `account_number_enc` (a key rotation seals it again).

`#568` also widens `chk_gl_account_designation`, each with a shape `CHECK` (postable, not contra,
not control, one live holder per tenant):

| Designation | Shape |
| --- | --- |
| `RECEIPTS_CLEARING`, `PAYOUTS_CLEARING` | `LIABILITY` or `ASSET`; no manual posting; `balance_watch = 'CLEARING'` |
| `CASH_OVER_SHORT` | `INCOME` or `EXPENSE`; no manual posting |

**As built (`V113`).** The checks of the approval are those of the proposal, run again: the branch
is `ACTIVE`, the mapping set is approved and maps `SETTLEMENT`, and each profile is `ACTIVE` and of
its kind. A profile an account that is `PENDING` or `APPROVED` uses is not retired. Closing takes
`settlement_account.approve`, is final, and frees the GL account but not the code. No check asks for
a zero balance yet: an account takes no money before #571.

## Tills and cash (#570, #574, #576)

### `till`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `branch_id` | `UUID` | no | FK(branch); never changes |
| `code` | `TEXT` | no | Unique per tenant; `^[A-Z][A-Z0-9_-]{0,19}$` |
| `name` | `TEXT` | no | 1-200 |
| `kind` | `TEXT` | no | `TILL`, `VAULT`; one active `VAULT` per branch and currency |
| `currency_code` | `CHAR(3)` | no | |
| `cash_limit` | Money | yes | `> 0`; required for `TILL` |
| `cash_balance` | Money | no | `>= 0`; written by the movement service only |
| `status` | `TEXT` | no | `ACTIVE`, `CLOSED`; closed only empty and with no open session |

Privileges: `SELECT, INSERT`, `UPDATE (name, cash_limit, cash_balance, status, stamps)`.

### `till_session`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `till_id` | `UUID` | no | FK(till) |
| `teller_user_id` | `UUID` | no | Who holds the cash |
| `business_date` | `DATE` | no | |
| `status` | `TEXT` | no | `OPEN`, `BALANCING`, `CLOSED` |
| `opening_balance` | Money | no | The till's balance when it opened |
| `expected_closing`, `counted_closing` | Money | yes | Set together from `BALANCING` on |
| `denomination_counts` | `JSONB` | yes | An array of value and count; its sum is `counted_closing` (service rule) |
| `variance` | Money | yes | Counted less expected |
| `variance_status` | `TEXT` | yes | `PENDING`, `APPROVED`; set exactly when the variance is not zero |
| `variance_decided_by`, `variance_decided_at` | | yes | Set exactly when `APPROVED` |
| `variance_self_approved` | `BOOLEAN` | no | True exactly when the approver is the teller |
| `variance_reason` | `TEXT` | yes | 1-500; required with a variance |
| `variance_journal_id` | `UUID` | yes | FK(journal_entry) |
| `reopened_by`, `reopened_at`, `reopen_reason` | | yes | The latest reopening, all or none |
| `closed_at` | `TIMESTAMPTZ` | yes | Set exactly when `CLOSED` |

| Constraint | Definition |
| --- | --- |
| `uq_till_session_teller_day` | `(organisation_id, teller_user_id, business_date)`: one session per teller per day |
| `uq_till_session_open_till` | `(organisation_id, till_id) WHERE status <> 'CLOSED'` |
| `chk_till_session_closed_settled` | `CLOSED` needs a count, and an approved variance when there is one |

A custodian who also works a till needs two people's worth of sessions, which the first constraint
refuses. That is intended: the vault and a till are never one person's on the same day.

Privileges: `SELECT, INSERT`, `UPDATE` on every column from `status` to `closed_at` except
`opening_balance`, and the stamps.

### `till_movement`

APP, TENANT. The `TELLER_CASH` sub-ledger (M10).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `till_id` | `UUID` | no | FK(till) |
| `till_session_id` | `UUID` | no | FK(till_session) |
| `movement_type` | `TEXT` | no | `RECEIPT`, `PAYOUT`, `TRANSFER_IN`, `TRANSFER_OUT`, `OVER`, `SHORT`, `OPENING`, `REVERSAL` |
| `amount` | Money | no | Signed, not zero, its sign fixed by the type; either for `REVERSAL` |
| `business_date` | `DATE` | no | |
| `source_reference` | `TEXT` | no | 1-200; unique with the till |
| `journal_entry_id` | `UUID` | no | FK(journal_entry), in the till's branch |

`OPENING` answers accounting's opening batch for `TELLER_CASH`, as shares do (ADR 0064 S7): #574
implements `OpeningSubledgerDetail` from the counted cash of each till: a session that is
`BALANCING`, expected nothing, counted something and whose till has no other movement. The batch
settles its variance and writes the movement; a reversal writes `REVERSAL` and the variance waits
again. Privileges: `SELECT,
INSERT`.

### `cash_transfer`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `SENT`, `RECEIVED`, `REJECTED`, `WITHDRAWN`,
`CANCELLED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `from_till_id`, `from_settlement_account_id` | `UUID` | yes | FK; exactly one |
| `to_till_id`, `to_settlement_account_id` | `UUID` | yes | FK; exactly one, and not the source |
| `amount` | Money | no | `> 0` |
| `request_reason` | `TEXT` | yes | 1-500 |
| `expected_on` | `DATE` | yes | Required when either end is a settlement account |
| `external_reference` | `TEXT` | yes | 1-100; what the statement will show |
| `sent_journal_id` | `UUID` | yes | FK(journal_entry); between tills it stays null |
| `received_by`, `received_at`, `received_journal_id` | | yes | Set exactly when `RECEIVED` |
| `cancelled_by`, `cancelled_at`, `cancel_reason` | | yes | Set exactly when `CANCELLED` |

Between tills: `APPROVED` then `RECEIVED`, posted once, on receipt. With a settlement account at
either end: `APPROVED`, `SENT` (into `TRANSIT`), `RECEIVED` (out of it). A transfer that was sent is
cancelled by reversing what was sent. Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns
and every column from `external_reference` down.

**As built (`V114`).** #570 moves cash between tills only; the ends at a settlement account are
columns that #576 uses, below. Three things differ from the design above. A
cancellation records who and when, not its reason alone. `uq_till_session_till (organisation_id,
till_id, id)` lets a movement's foreign key hold it to a session of its own till. A closed till holds
nothing (`chk_till_cash_balance`).

The rules no constraint states are the services': a till is held at receipt by a session of the
current business date; the source may be a session of an earlier date, so that a till left with cash
can still be emptied; the destination's limit is checked when a transfer is asked and approved, not
again on receipt. `cash_balance` is locked and written with its movement in the posting transaction
(`TillCash`), so the two never differ. A movement is reversed only through payments
(`JournalReversalOwner`).

**As built (#576, no migration).** A transfer with an account at either end is another resource,
`/api/v1/treasury-transfers`, on the same table. Sending and receiving take `cash_transfer.request`
at the branch of the end they are about, and a vault's cash moves only in the hands of the person
who holds it that day. Receiving into an account names the statement line that shows it, which
becomes `MATCHED`; receiving into a vault states the count. The account for money on its way is the
one the mapping sets of both ends give the role `TRANSIT`. Money past its day is a filter of the
list until
#579 opens exceptions for it.

## Statements (#571)

### `statement_import`

STD, TENANT. `UPLOADED`, `PARSED`, `REFUSED`, `MATCHED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `settlement_account_id` | `UUID` | no | FK(settlement_account) |
| `file_profile_id` | `UUID` | no | FK(file_profile); the one it was read with |
| `stored_object_id` | `UUID` | no | FK to `stored_object`; unique |
| `content_digest` | `BYTEA` | no | SHA-256 of the file; unique per account among rows not `REFUSED` |
| `period_from`, `period_to` | `DATE` | no | Inclusive; stated at upload, or read from the file |
| `closing_balance` | Money | yes | As the file states it |
| `line_count`, `new_line_count` | `INTEGER` | yes | Set when `PARSED` |
| `findings` | `JSONB` | yes | Line numbers and codes, at most 100; set exactly when `REFUSED` |

Privileges: `SELECT, INSERT`, `UPDATE (status, closing_balance, line_count, new_line_count,
findings, stamps)`.

### `statement_line`

APP, TENANT, plus the match columns.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `statement_import_id` | `UUID` | no | FK(statement_import) |
| `settlement_account_id` | `UUID` | no | FK(settlement_account) |
| `line_number` | `INTEGER` | no | `> 0`; unique per import |
| `booked_on`, `value_date` | `DATE` | no | |
| `direction` | `TEXT` | no | `IN`, `OUT` |
| `amount` | Money | no | `> 0` |
| `reference` | `TEXT` | yes | Normalised, 1-100 |
| `occurrence` | `INTEGER` | no | `>= 1`; which of the equal lines this is (M9) |
| `details_enc` | Envelope | yes | Narrative, counterparty and account reference |
| `payer_index` | `BYTEA` | yes | Blind index of the member-number column, 32 bytes |
| `match_status` | `TEXT` | no | `UNMATCHED`, `MATCHED`, `CREATED_RECEIPT`, `EXPLAINED`, `IGNORED` |
| `receipt_id`, `payout_instruction_id`, `cash_transfer_id` | `UUID` | yes | At most one; exactly one when `MATCHED` or `CREATED_RECEIPT`. #573 and #579 add the keys to tables created later |
| `matched_at` | `TIMESTAMPTZ` | yes | Set when not `UNMATCHED` |

`uq_statement_line_identity (organisation_id, settlement_account_id, booked_on, direction, amount,
reference, occurrence) NULLS NOT DISTINCT`. The epic made this table insert-only, but matching
writes its outcome. Privileges: `SELECT, INSERT`, `UPDATE (match_status, receipt_id,
payout_instruction_id, cash_transfer_id, matched_at, details_enc, payer_index)`: the last two for
erasure and key rotation.

**As built (`V115`).** The period is always stated at upload, and a transaction booked outside it
refuses the file. `uq_statement_import_account (organisation_id, settlement_account_id, id)` lets a
line's foreign key hold it to an import of its own account. `details_enc` and `payer_index` are
updatable for a key rotation and for erasure. A finding is `{line, code}`, `line` 0 for the file as a
whole. A `REFUSED` file is destroyed at once; a parsed one is kept, and nothing purges it yet: how
long to keep it is a go-live question for #584. The eraser of a member's lines comes with the match
that ties a line to a member (#573, #579).

## Payouts (#572)

### `member_payout_account`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `ENDED` (M4).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `channel` | `TEXT` | no | `BANK`, `MOBILE_MONEY` |
| `beneficiary_enc` | Envelope | no | Holder's name, bank and branch codes, account or phone number |
| `account_masked` | `TEXT` | no | The last characters only |
| `preferred` | `BOOLEAN` | no | One preferred `APPROVED` row per member |
| `ended_at` | `TIMESTAMPTZ` | yes | Set exactly when `ENDED` |

One `PENDING` and one `APPROVED` row per member and channel. A phone number is checked and stored as
E.164. Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns, `preferred`, `ended_at`, and
`beneficiary_enc` and `account_masked` for erasure and key rotation.

### `payout_batch`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `EXPORTED`, `SETTLED`, `REJECTED`, `WITHDRAWN`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `settlement_account_id` | `UUID` | no | FK(settlement_account) |
| `file_profile_id` | `UUID` | no | FK(file_profile), kind `PAYOUT_BATCH` |
| `payout_count` | `INTEGER` | no | 1 to 2,000 (1,000 until `V137`) |
| `total_amount` | Money | no | `> 0`; what the checker approves |
| `stored_object_id` | `UUID` | yes | FK to `stored_object`; set exactly from `EXPORTED` on |
| `exported_at` | `TIMESTAMPTZ` | yes | With it. The file is made once; downloading it again returns the same one, audited |

Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns, `stored_object_id`, `exported_at`.

### `payout_instruction`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `ISSUED`, `CONFIRMED`, `FAILED`, `CANCELLED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `source_module` | `TEXT` | no | Who owes it; `payments` for held money |
| `source_reference` | `TEXT` | no | 1-200; `uq_payout_instruction_source (organisation_id, source_module, source_reference)` |
| `member_id` | `UUID` | no | FK(member) |
| `branch_id` | `UUID` | no | FK(branch); where the product credited payouts clearing |
| `amount`, `currency_code` | | no | `> 0` |
| `channel` | `TEXT` | no | `CASH`, `BANK`, `MOBILE_MONEY`, `CHEQUE` |
| `member_payout_account_id` | `UUID` | yes | FK(member_payout_account); required for bank and mobile money from `APPROVED` on |
| `member_related_party_id` | `UUID` | yes | FK(member_related_party); the nominee of a dead member who is paid, by cash or cheque only (`V136`, #600) |
| `beneficiary_enc` | Envelope | yes | A copy made at approval; destroyed by erasure |
| `payout_batch_id` | `UUID` | yes | FK(payout_batch) |
| `till_session_id` | `UUID` | yes | FK(till_session); set exactly when issued in cash |
| `settlement_account_id` | `UUID` | yes | FK(settlement_account); set when issued any other way |
| `source_journal_id` | `UUID` | no | FK(journal_entry); the credit to payouts clearing |
| `issue_journal_id` | `UUID` | yes | FK(journal_entry); set from `ISSUED` on |
| `external_reference` | `TEXT` | yes | 1-100 |
| `failure_code` | `TEXT` | yes | A closed set; exactly when `FAILED` |

An instruction paid through a batch is approved with its batch, in one act. A failure reverses the
issue and tells the source once, so the money is owed again. Cash is `CONFIRMED` when it is paid.
Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns, `channel`,
`member_payout_account_id`, `beneficiary_enc`, `payout_batch_id`, `till_session_id`,
`settlement_account_id`, `issue_journal_id`, `external_reference`, `failure_code`.

**As built (`V116`).**

- `payout_number` (`P` and at least eight digits, from the counter `PAYOUT`, unique per tenant) is
  written in the file, so that the statement can bring it back.
- `self_approved` on the account and the batch marks an approval by the proposer (ADR 0066). A payout
  has no mark of its own: its batch holds it.
- Both `beneficiary_enc` columns are null once erasure destroyed them, which it may only do to an
  account no longer in use and to a payout that is `CONFIRMED` or `FAILED`.
- `uq_member_payout_account_member (organisation_id, member_id, id)` lets a payout's foreign key hold
  it to an account of its own member.
- A batch holds 1 to 1,000 payouts. It is `SETTLED` without a file only when every payout of it
  failed before the file was made.
- `failure_code` is one of `ACCOUNT_INVALID`, `NAME_MISMATCH`, `LIMIT_EXCEEDED`, `REJECTED`,
  `RETURNED`, `NOT_SENT`, `OTHER`. `decision_reason` is a cancellation's.
- An approval posts nothing: `IssuePayoutBatchJob` posts each payout in its own transaction, and the
  file is made when none is left `APPROVED`.
- `statement_line` gained `fk_statement_line_payout_instruction`.

**`teller_decides` (`V132`, #595).** `BOOLEAN NOT NULL`, false by default and never changed. True for
cash of a savings withdrawal: the teller pays it while it is `PENDING`, within their own limit, and
the payout's own approval is refused. It is approved and issued in that one act.

## Receipts (#573)

### `receipt`

STD, TENANT. `UNCLEARED`, `ALLOCATED`, `IN_SUSPENSE`, `SPLIT`, `BOUNCED`, `REVERSED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `receipt_number` | `TEXT` | no | Unique per tenant, from the counter `RECEIPT`; the slip's number |
| `channel` | `TEXT` | no | `CASH`, `BANK`, `MOBILE_MONEY`, `CHEQUE`, `CHECK_OFF`, `INTERNAL` |
| `branch_id` | `UUID` | no | FK(branch); where the money was received (M3) |
| `settlement_account_id` | `UUID` | yes | FK(settlement_account); exactly for `BANK`, `MOBILE_MONEY`, `CHEQUE` |
| `till_session_id` | `UUID` | yes | FK(till_session); exactly for `CASH` |
| `parent_receipt_id` | `UUID` | yes | FK(receipt); exactly for `CHECK_OFF` |
| `member_id` | `UUID` | yes | FK(member); null for an employer's payment and in suspense |
| `employer_id` | `UUID` | yes | FK(employer); exactly for the payment that is split |
| `amount`, `currency_code` | | no | `> 0` |
| `business_date` | `DATE` | no | The posting date |
| `value_date` | `DATE` | no | The channel's date; not after `business_date`, except for a cheque, which clears later (`V122`) |
| `external_reference` | `TEXT` | no | Normalised, 1-100; for `CASH` and `INTERNAL`, the caller's own |
| `payer_reference_enc` | Envelope | yes | What the payer typed, and who paid |
| `source` | `TEXT` | no | `CAPTURED`, `STATEMENT`, `REMITTANCE` |
| `status` | `TEXT` | no | |
| `split_by` | `TEXT` | yes | `EXPLICIT`, `PRIORITY`; set exactly when `ALLOCATED` was reached |
| `settlement_journal_id` | `UUID` | yes | FK(journal_entry); null exactly for `CHECK_OFF`, whose money is its parent's |
| `reversed_at` | `TIMESTAMPTZ` | yes | Set exactly when `REVERSED` |

| Constraint | Definition |
| --- | --- |
| `uq_receipt_settlement_reference` | `(organisation_id, settlement_account_id, external_reference) WHERE settlement_account_id IS NOT NULL AND status <> 'BOUNCED'`: a bounced cheque may be presented again |
| `uq_receipt_session_reference` | `(organisation_id, till_session_id, external_reference) WHERE till_session_id IS NOT NULL` |
| `uq_receipt_internal_reference` | `(organisation_id, external_reference) WHERE channel = 'INTERNAL'` |
| `uq_receipt_parent_reference` | `(organisation_id, parent_receipt_id, external_reference) WHERE parent_receipt_id IS NOT NULL` |

A charge that shares a payment's number is money **out**, so it never meets the first constraint. A
line of money in that creates a receipt (M8) brings its reference with it, except when it has none
or when a receipt that another line matched already has it: two lines of one account are two
payments, whatever they share. The receipt then takes a reference made of the import and the line
number, and the line keeps what the file said. A second import of the same file adds no line
(`uq_statement_line_identity`) and a line creates one receipt, so nothing is credited twice.

Indexes: `(organisation_id, member_id, business_date DESC, id DESC)`, `(organisation_id, branch_id,
business_date DESC, id DESC)` and the open ones `(organisation_id, status) WHERE status IN
('UNCLEARED', 'IN_SUSPENSE', 'SPLIT')`.

Privileges: `SELECT, INSERT`, `UPDATE (member_id, status, split_by, payer_reference_enc,
reversed_at, stamps)`: the amount, channel, account and reference are never rewritten. `V122` adds
`settlement_account_id` and `value_date`: a cheque that clears moves its receipt from the
cheque-clearing account to the bank account, on the day it cleared.

### `receipt_allocation`

APP, TENANT, plus its reversal.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `receipt_id` | `UUID` | no | FK(receipt) |
| `sequence` | `INTEGER` | no | `> 0`; unique per receipt |
| `obligation_type` | `TEXT` | no | `FEE`, `SHARES`, `DEPOSIT`, `LOAN`, `HELD` |
| `obligation_reference` | `TEXT` | no | 1-200; the provider's own, opaque here |
| `branch_id` | `UUID` | no | FK(branch); where the obligation posts |
| `amount` | Money | no | `> 0` |
| `journal_entry_id` | `UUID` | no | FK(journal_entry); the product's |
| `clearing_journal_id` | `UUID` | yes | FK(journal_entry); `CLEARING_MOVED`, when the branch differs |
| `reversal_journal_id`, `reversed_at` | | yes | All or none |

`HELD` is what the epic calls `REFUND_PAYABLE`. The sum of a receipt's allocations not reversed is
its amount exactly when it is `ALLOCATED` (service rule and proof). Privileges: `SELECT, INSERT`,
`UPDATE (reversal_journal_id, reversed_at)`.

### `receipt_reversal`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `receipt_id` | `UUID` | no | FK(receipt); one `PENDING` per receipt |
| `request_reason` | `TEXT` | no | 1-500 |
| `outcome` | `TEXT` | yes | `REVERSED`, or `TO_SUSPENSE` for a matched receipt (M7); exactly when `APPROVED` |

Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns, `outcome`, `request_reason`
(reason).

**As built (`V117`).**

- `receipt_number` is `R` and at least eight digits, from the counter `RECEIPT`.
- `chk_receipt_payer` lets a `REVERSED` receipt have no member, because one in suspense may be undone.
  `chk_receipt_split_by` holds `split_by` to `ALLOCATED`; a `REVERSED` receipt keeps what it had.
- `idx_receipt_business_date (organisation_id, business_date DESC, id DESC)` serves the list and the
  proof. `statement_line` gained `fk_statement_line_receipt`.
- `self_approved` on the reversal marks an approval by the person who asked (ADR 0066). A rejection
  is never theirs, and a withdrawal is always theirs, by constraint.
- What is held for a member is computed, never stored: their `HELD` parts in force, less the
  `INTERNAL` receipts and the payouts of held money that were not undone, for each branch. The
  member's row is held first, so two acts never spend the same money.
- Within a receipt the product takes its part before `CLEARING_MOVED` is posted. Locks: the member,
  the receipt, the request, the business date, then what each product locks.
- `TO_SUSPENSE` is what becomes of a receipt that a statement line names (#577): its parts are
  undone and its money goes to suspense, because it did arrive.

## Suspense (#577)

### `suspense_item`

STD, TENANT. `OPEN`, `IDENTIFIED`, `REFUNDED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `receipt_id` | `UUID` | no | FK(receipt); one `OPEN` item per receipt |
| `branch_id` | `UUID` | no | FK(branch) |
| `former_member_id` | `UUID` | yes | FK(member); whom the receipt named until its money was moved here |
| `amount`, `currency_code` | | no | `> 0` |
| `opened_on` | `DATE` | no | Business date |
| `resolve_by`, `escalate_on` | `DATE` | yes | From the pack's days when it opened; null when the pack has none |
| `escalated_on` | `DATE` | yes | Set by the daily run; escalation is a mark, not a state, so an escalated item is still open |
| `closed_on` | `DATE` | yes | Set exactly when not `OPEN` |
| `opening_journal_id`, `release_journal_id` | `UUID` | | FK(journal_entry); the second with `closed_on` |

Privileges: `SELECT, INSERT`, `UPDATE (status, escalated_on, closed_on, release_journal_id,
stamps)`.

### `suspense_resolution`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `suspense_item_id` | `UUID` | no | FK(suspense_item); one `PENDING` per item |
| `kind` | `TEXT` | no | `IDENTIFY`, `EMPLOYER` (`V123`), `REFUND` |
| `employer_id` | `UUID` | yes | FK(employer); exactly for `EMPLOYER` (`V123`) |
| `member_id` | `UUID` | yes | FK(member); exactly for `IDENTIFY` |
| `split` | `JSONB` | yes | An explicit split, at most 50 parts of type, reference and amount |
| `refund_reference` | `TEXT` | yes | 1-100; exactly for `REFUND`: how the bank or provider returned it |
| `request_reason` | `TEXT` | no | 1-500 |

A refund has no payout (M8). Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns and
`request_reason` (reason).

**As built (`V119`).**

- `suspense_item` has a fourth status, `REVERSED`: the receipt was recorded by mistake and was
  undone. A receipt whose money was sent back is `REVERSED`, and its item `REFUNDED`.
- `uq_suspense_item_open` allows one `OPEN` item for each receipt: money identified wrongly waits
  again, on an item of its own.
- The days are the pack's `reconciliation_resolve_days` and `reconciliation_escalate_days`, counted
  in business days of the branch from the day the item opened. With no value the item has no last
  day and is never escalated.
- An item past its day stays `OPEN`: `escalated_on` puts it on the list management reads. The job
  `suspense-daily` sets it once.
- The split of a resolution is checked against what the member owes when it is asked and again when
  it is approved. Locks: the member, the receipt, the item, the resolution, the business date.
- While a receipt waits in suspense it names no member, also when it named one before: the item
  keeps that one as `former_member_id`. Their access export and erasure cover what was paid and
  typed while the receipt named them, whoever it is given to next (`ReceiptNaming`).
- `self_approved` marks an approval by the person who asked (ADR 0066).
- The open items equal the `SUSPENSE` control account for each branch (`JooqSuspenseProof`). No
  opening detail exists for it, so an opening balance on that account is refused.

## Teller approvals (#578)

### `teller_approval`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `USED`, `REJECTED`, `WITHDRAWN`, `EXPIRED` (M11).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `till_session_id` | `UUID` | no | FK(till_session); it expires with the session |
| `operation` | `TEXT` | no | `RECEIPT`, `PAYOUT` |
| `member_id` | `UUID` | no | FK(member); for a payout, the member it is for |
| `payout_instruction_id` | `UUID` | yes | FK(payout_instruction); exactly for `PAYOUT` |
| `amount` | Money | no | `> 0` |
| `receipt_id` | `UUID` | yes | FK(receipt); set exactly when a `RECEIPT` is `USED` |

A request that `EXPIRED` before anyone decided it has no decision, so it is exempt from DECISION's
"decided exactly when no longer `PENDING`"; one that expired after approval keeps its own.
Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns and `receipt_id`.

**As built (`V120`).**

- `self_approved` marks an approval by the person who asked (ADR 0066), which only a tenant that
  switched the second person off allows. The limit is not asked again of that person: they are above
  it, or they would not have asked.
- `uq_teller_approval_live_payout` allows one `PENDING` or `APPROVED` request for each payout.
- The act that uses an approval marks it `USED` in its own transaction. Closing the session ends
  what was not used.
- Locks: the member, the session, the till, the payout, the business date, the approval. The
  approval is last because only the act itself uses it, after everything else about the act was
  found right.
- A payout paid in cash is `CONFIRMED` at once, and nothing undoes it.

## Exceptions (#579)

### `reconciliation_exception`

STD, TENANT. `OPEN`, `RESOLVED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `reason` | `TEXT` | no | `UNEXPLAINED_IN`, `UNEXPLAINED_OUT`, `AMOUNT_DIFFERS`, `NOT_ON_STATEMENT`, `TRANSFER_OVERDUE`, `BALANCE_DIFFERS` |
| `settlement_account_id` | `UUID` | no | FK(settlement_account) |
| `statement_line_id`, `receipt_id`, `payout_instruction_id`, `cash_transfer_id`, `statement_import_id` | `UUID` | yes | FK; the reason fixes which are set |
| `opened_on` | `DATE` | no | |
| `resolve_by`, `escalate_on`, `escalated_on` | `DATE` | yes | As for suspense |
| `resolved_by`, `resolved_at` | | yes | Set exactly when `RESOLVED` |
| `resolution` | `TEXT` | yes | `MATCHED`, `JOURNAL_POSTED`, `REVERSED`, `PROVIDER_CORRECTED`, `ACCEPTED`; with them |
| `resolution_journal_id` | `UUID` | yes | FK(journal_entry); exactly for `JOURNAL_POSTED` |
| `resolution_note` | `TEXT` | yes | 1-500; with them |
| `independence_waived` | `BOOLEAN` | no | The resolver was involved and the tenant's switch was off |

One `OPEN` exception for each reason and subject. Money in that nobody recorded becomes a receipt
(M8), so `UNEXPLAINED_IN` is only for a line that may be a payout sent back.
Privileges: `SELECT, INSERT`, `UPDATE` on `status`, `escalated_on`, the resolution columns,
`independence_waived` and the stamps.

**As built (`V121`).**

- An open exception is unique by line, by reason and record, and for a balance by account, however
  many statements say that it differs. One journal settles one exception.
- `resolved_by` and the note are null together on an exception that settled itself.
- `settlement_account.reconciled_from` (`DATE`, null until approved) is the business date the
  account came into use. Lines booked before it are `IGNORED`: their money is in the opening
  balance.
- `statement_line.payout_batch_id` names a payment file whose money the bank took as one amount. A
  record is shown by at most one line each way, so a payout can leave and come back.
- `EXPLAINED` is a line an ordinary journal records; `IGNORED` one a person decided needs nothing.
- Locks: the member, the business date, the line, then the payout's batch and the payout; for a
  settlement, the exception first and then the line.

## Cheques (#580)

### `cheque`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `direction` | `TEXT` | no | `IN`, `OUT` |
| `status` | `TEXT` | no | `IN`: `RECEIVED`, `CLEARED`, `BOUNCED`. `OUT`: `ISSUED`, `PRESENTED`, `CANCELLED` |
| `receipt_id` | `UUID` | yes | FK(receipt); exactly for `IN`; unique |
| `payout_instruction_id` | `UUID` | yes | FK(payout_instruction); exactly for `OUT`; one not cancelled |
| `settlement_account_id` | `UUID` | no | FK(settlement_account); the bank it is paid into or drawn on |
| `cheque_number` | `TEXT` | no | 1-20 |
| `bank_code`, `drawer_enc` | | yes | `IN` only: the drawer's bank, and an envelope of name and account |
| `cheque_date` | `DATE` | no | |
| `settled_on` | `DATE` | yes | Set exactly when cleared, bounced, presented or cancelled |
| `settled_journal_id` | `UUID` | yes | FK(journal_entry); not set by `PRESENTED`, which posts nothing |
| `bounce_reason` | `TEXT` | yes | A closed code; exactly for `BOUNCED` |
| `bounce_fee` | Money | yes | The by-law's fee on the day it bounced |
| `bounce_fee_paid` | Money | no | Between 0 and `bounce_fee` |

An issued number is unique per account; a received one per bank code, drawer index and number is
not, since a cheque may be presented again after it bounces. Privileges: `SELECT, INSERT`, `UPDATE`
on `status`, the settled and bounce columns, `drawer_enc` (erasure) and the stamps.

**As built (`V122`).**

- `uq_cheque_receipt`, `uq_cheque_payout_instruction` (one not `CANCELLED`) and
  `uq_cheque_issued_number` (a leaf of the society's book is used once, cancelled or
  not, whatever leading zeros it is written with).
- `bounce_reason` is `INSUFFICIENT_FUNDS`, `ACCOUNT_CLOSED`, `PAYMENT_STOPPED`, `NOT_IN_ORDER`,
  `RECORDED_IN_ERROR` or `OTHER`.
- The receipt's reference is `CHEQUE:<bank code>:<number>:<member id>`; the fee is the obligation
  `cheque:<id>`, whose event is `CHEQUE_BOUNCE_FEE`.
- The drawer is found for erasure through the receipt's member. While the receipt's money waits
  in suspense, or was sent back from there, that is the member it named last.
- No permission: the codes of receipts and payouts are reused (ADR 0067 M12, M17).
- Locks: the member, the cheque, then its receipt or payout, then the business date and the posting.

## Check-off (#575, #581)

### `checkoff_cycle`

STD, TENANT. `OPEN`, `BUILDING`, `SCHEDULED`, `REMITTED`, `RECONCILED`, `CLOSED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `employer_id` | `UUID` | no | FK(employer) |
| `period` | `DATE` | no | The first day of the month; unique per employer |
| `currency_code` | `CHAR(3)` | no | The tenant's functional currency |
| `schedule_run` | `INTEGER` | no | How often a schedule was asked for; only this run's lines count |
| `schedule_profile_id`, `schedule_as_of`, `schedule_requested_by` | | yes | What was asked for; set exactly when `schedule_run > 0` |
| `schedule_failure_code` | `TEXT` | yes | `NOTHING_EXPECTED`, `NOT_ENCODABLE`, `TOO_MANY_MEMBERS`; the cycle is then `OPEN` again |
| `schedule_object_id` | `UUID` | yes | FK(stored_object); set from `SCHEDULED` on |
| `schedule_digest` | `BYTEA` | yes | SHA-256 of its lines; the same inputs give the same one |
| `line_count`, `excluded_count`, `expected_amount`, `scheduled_at` | | yes | With it: the people in the file and out of it |
| `closed_at` | `TIMESTAMPTZ` | yes | Set exactly when `CLOSED` |

Privileges: `SELECT, INSERT`, `UPDATE` on `status`, the schedule columns, `closed_at`, stamps. The
file is destroyed when a schedule replaces it and when the cycle closes (#581).

### `checkoff_schedule_line`

APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `checkoff_cycle_id` | `UUID` | no | FK(checkoff_cycle) |
| `schedule_run` | `INTEGER` | no | The request it was built for |
| `member_id` | `UUID` | no | FK(member) |
| `obligation_type`, `obligation_reference` | `TEXT` | yes | Null on an excluded line; unique with the cycle, run and member |
| `expected_amount` | Money | no | `> 0`, or 0 on an excluded line |
| `overdue_amount` | Money | no | The part of it that is overdue |
| `excluded_reason` | `TEXT` | yes | `LEFT_EMPLOYER`, `NOT_ACTIVE`, `NO_PAYROLL_NUMBER`; then the amounts are 0 |

Privileges: `SELECT, INSERT`. A schedule is never changed: one asked for again, until the employer
answered it, is a new run with its own lines, and those of the run before are kept but not read.

### `checkoff_remittance`

STD, TENANT, DECISION. `UPLOADED`, `REFUSED`, `READ`, `PENDING`, `APPROVED`, `CREDITED`,
`REJECTED`, `WITHDRAWN`. At most one of a cycle is `UPLOADED`, `READ`, `PENDING` or `APPROVED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `checkoff_cycle_id` | `UUID` | no | FK(checkoff_cycle) |
| `file_profile_id` | `UUID` | no | FK(file_profile), kind `CHECKOFF_REMITTANCE` |
| `stored_object_id`, `content_digest` | | no | As a statement's; the digest unique per cycle among live rows |
| `receipt_id` | `UUID` | yes | FK(receipt); the employer's payment, one live remittance each |
| `line_count`, `file_amount` | | yes | What the file says |
| `unpaid_count`, `unpaid_amount` | | yes | Who is left out; both 0 on an exact match; set with `receipt_id` |
| `credited_at` | `TIMESTAMPTZ` | yes | Exactly when `CREDITED` |
| `findings` | `JSONB` | yes | Line numbers and codes; exactly when `REFUSED` |

It is approved only when the file's amount less the unpaid equals the receipt's.

Only a shortfall is a request and a decision, so DECISION's checks hold here in this form:

| `status` | `proposed_by`, `proposed_at` | `decided_by`, `decided_at` |
| --- | --- | --- |
| `UPLOADED`, `REFUSED`, `READ` | Null | Null |
| `PENDING` | Who marked the unpaid | Null |
| `REJECTED` | Set | Set |
| `WITHDRAWN` | Set when a payment was named | Set |
| `APPROVED`, `CREDITED`, `unpaid_count > 0` | Set | Set |
| `APPROVED`, `CREDITED`, `unpaid_count = 0` | Null | Null |

An exact match goes from `READ` to `APPROVED` with no decision. Both `proposed_` columns are
therefore nullable, `created_by` names who uploaded the file, and the rules on the second person,
the withdrawal, the reason and `self_approved` are the shared ones. Privileges: `SELECT, INSERT`,
`UPDATE` on `proposed_by`, `proposed_at`, the decision columns, `receipt_id`, the counts, amounts,
`findings` and `credited_at`. The file is destroyed once it is refused, rejected or withdrawn, and
those of a closed cycle with it.

### `checkoff_remittance_line`

APP, TENANT, plus its outcome.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `checkoff_remittance_id` | `UUID` | no | FK(checkoff_remittance) |
| `line_number` | `INTEGER` | yes | `> 0`; unique per remittance; null for somebody the file omits |
| `payroll_number_enc` | Envelope | yes | Only on an `UNKNOWN` line, to ask the employer about it |
| `member_id` | `UUID` | yes | FK(member); null for `UNKNOWN` |
| `amount` | Money | no | `>= 0` |
| `expected_amount` | Money | no | The member's schedule total, less what earlier files of the month credited |
| `variance_kind` | `TEXT` | no | `NONE`, `SHORT`, `EXCESS`, `STOPPED`, `LEFT_EMPLOYMENT`, `UNKNOWN` |
| `unpaid_amount` | Money | no | The part the payment does not cover, marked by staff (O2); up to `amount` |
| `receipt_id` | `UUID` | yes | FK(receipt); set once credited; unique |

A member on the schedule and missing from the file gets a `STOPPED` line of 0. The epic made this
table insert-only, but marking and crediting write to it. Privileges: `SELECT, INSERT`, `UPDATE
(variance_kind, unpaid_amount, receipt_id, payroll_number_enc)`: the last for key rotation.

**As built (`V123`).**

- A number is matched when the file is read, so no index of it is kept, and it is stored only while
  it belongs to nobody. The number of a member stays on their employment.
- A member named twice in a file has one line with the sum. Part of a line may stay unpaid.
- A line whose member's money a product refuses is held for the member. A member who left the
  society meanwhile has a receipt that waits in suspense.
- What stays unpaid is still owed, so the next schedule asks for it as overdue.
- `V123` also lets a suspense resolution name an employer (`EMPLOYER`, `employer_id`), and the
  application role write `receipt.employer_id`: a transfer nobody could tell apart is then the
  employer's payment.
- Locks: the member, the line, the business date and the posting; to finish, the cycle, then the
  remittance.

## End of day (#582)

### `day_end_carry_forward`

APP, TENANT. In `payments`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `business_date` | `DATE` | no | The day it lets close; one per day and subject |
| `settlement_account_id`, `suspense_item_id`, `reconciliation_exception_id` | `UUID` | yes | FK; exactly one |
| `reason` | `TEXT` | no | 1-500 |

It is for one day, so what stays open is explained again the next day. Privileges: `SELECT, INSERT`.

### `business_date_override`

STD, TENANT, DECISION. In `lifecycle`. `PENDING`, `APPROVED`, `USED`, `REJECTED`, `WITHDRAWN`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `business_date` | `DATE` | no | One `PENDING` per day |
| `failed_checks` | `JSONB` | no | The codes that failed when it was asked; non-empty |
| `request_reason` | `TEXT` | no | 1-500 |
| `used_at` | `TIMESTAMPTZ` | yes | Exactly when `USED` |

Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns and `used_at`.

**As built (`V124`).**

- `failed_checks` holds 1 to 50 codes. `USED` has a `used_at` and keeps its decision; it covers its
  day again after a reopening.
- A self-authorised row says so (`self_approved`); the second person is the service's rule, behind
  the switch `require_maker_checker_for_end_of_day_overrides`.
- `business_date_history.business_date_override_id` names the override a day ended under.
- Nothing about a carry-forward changes, and a day has one for each subject.

## Permissions

Block `45000000-…`, module `payments`, all `TENANT` scope, held by the administrators only (`V23`'s
rule). Each migration seeds its own with `kind`, `grant_scope` and view requirements.

| Id | Code | Kind, risk | Added by |
| --- | --- | --- | --- |
| `…001` | `settlement_account.view` | `VIEW`, `LOW` | #568 |
| `…002` | `settlement_account.propose` | `MUTATION`, `MEDIUM` | #568 |
| `…003` | `settlement_account.approve` | `MUTATION`, `HIGH` | #568 |
| `…004` | `file_profile.manage` | `MUTATION`, `MEDIUM`; requires `settlement_account.view` | #568 |
| `…005` | `till.view` | `VIEW`, `LOW` | #570 |
| `…006` | `till.manage` | `MUTATION`, `MEDIUM` | #570 |
| `…007` | `till_session.operate` | `MUTATION`, `MEDIUM` | #570 |
| `…008` | `till_session.supervise` | `MUTATION`, `HIGH` | #570 |
| `…009` | `cash_transfer.request` | `MUTATION`, `MEDIUM`; requires `till.view` | #570 |
| `…010` | `cash_transfer.approve` | `MUTATION`, `HIGH`; requires `till.view` | #570 |
| `…011` | `statement.view` | `VIEW`, `MEDIUM` | #571 |
| `…012` | `statement.import` | `MUTATION`, `MEDIUM` | #571 |
| `…013` | `payout.view` | `VIEW`, `LOW` | #572 |
| `…014` | `payout.prepare` | `MUTATION`, `MEDIUM` | #572 |
| `…015` | `payout.approve` | `MUTATION`, `HIGH` | #572 |
| `…016` | `member_payout_account.propose` | `MUTATION`, `MEDIUM`; requires `payout.view`, `member.view` | #572 |
| `…017` | `member_payout_account.approve` | `MUTATION`, `HIGH`; requires the same | #572 |
| `…018` | `receipt.view` | `VIEW`, `LOW` | #573 |
| `…019` | `receipt.record` | `MUTATION`, `MEDIUM`; requires `receipt.view`, `member.view` | #573 |
| `…020` | `receipt.request_reversal` | `MUTATION`, `MEDIUM` | #573 |
| `…021` | `receipt.approve_reversal` | `MUTATION`, `HIGH` | #573 |
| `…022` | `checkoff.view` | `VIEW`, `LOW` | #575 |
| `…023` | `checkoff.prepare` | `MUTATION`, `MEDIUM` | #575 |
| `…024` | `suspense.resolve` | `MUTATION`, `MEDIUM`; requires `receipt.view` | #577 |
| `…025` | `suspense.approve` | `MUTATION`, `HIGH`; requires `receipt.view` | #577 |
| `…026` | `teller_transaction.approve` | `MUTATION`, `HIGH`; requires `till.view` | #578 |
| `…027` | `reconciliation_exception.resolve` | `MUTATION`, `HIGH`; requires `statement.view` | #579 |
| `…028` | `checkoff.approve` | `MUTATION`, `HIGH` | #581 |
| `…029` | `day_end.carry_forward` | `MUTATION`, `MEDIUM`; requires `statement.view` | #582 |

`business_date.override` (`MUTATION`, `HIGH`, module `settings`, `…073`) joins the foundation block
with
#582. Reads of a till, receipt or payout are target-aware on its branch (ADR 0030); settlement
accounts, statements and check-off are the whole society's. A cash receipt also needs
`till_session.operate` and an open session of the caller's own.

## As built (#569)

No migration. The two by-law keys below are rows of `bylaw_parameter` (`V77`), whose key is held to
a pattern only. A plan is worked out and applied in one transaction, so nothing of it is stored until
`receipt_allocation` (#573).

## Settings, by-laws, pack keys and limits

| Kind | Key | Value | Added by |
| --- | --- | --- | --- |
| Setting | `payments_mapping_set_id` | An approved mapping set (M2) | #570 |
| Setting | `payments_through_receipts` | Off until turned on, and then never off (M16) | #583 |
| Setting | The eleven switches of ADR 0067 M18 | On by default | Each act's sub-issue |
| By-law, optional | `payment_allocation_priority` | A list, each of `FEE`, `LOAN`, `SHARES`, `DEPOSIT` once | #569 |
| By-law, optional | `excess_money_route` | `SAVINGS`, `PAYABLE` | #569 |
| By-law, optional | `cheque_bounce_fee` | Money, `>= 0` | #580 |
| Pack | `reconciliation_resolve_days` | Whole, 1-30 | #577 |
| Pack | `reconciliation_escalate_days` | Whole, 1-60, not below the first | #577 |
| Authority | `CASH_TRANSFER` | The amount transferred | #570 |
| Authority | `TELLER_RECEIPT`, `TELLER_PAYOUT` | The amount received or paid | #578 |

A pack key is a catalogue entry with its samples and a row in `regulatory-erd.md`, in the same
change. No migration publishes a value: a platform pair does.

## Profile definitions

`file_profile.definition` for `CSV`. A field no layout needs is left out.

| Field | Meaning |
| --- | --- |
| `delimiter`, `encoding`, `quote` | `,` `;` or tab; `UTF-8` or `WINDOWS-1252`; a double quote |
| `skip_lines`, `footer_lines` | Lines before the header and after the data |
| `columns` | For each meaning below, the header's exact text, or its position when there is none |
| `date_format` | One explicit pattern; only the date is kept |
| `decimal_separator`, `group_separator` | |
| `direction` | `TWO_COLUMNS` (in and out), `SIGNED`, or `CODE` with the codes of each side |
| `accepted_statuses` | Lines with another status are skipped, and counted |

| File | Meanings a column may have |
| --- | --- |
| Statement | booked date\*, value date, reference\*, amount\* (or in and out), direction, balance, status, details, counterparty, member number |
| Payout batch (written) | sequence, beneficiary name, account or phone\*, bank code, branch code, amount\*, reference\*, purpose, and fixed text |
| Deduction schedule (written) | payroll number\*, member name, amount\*, employer code, period, and fixed text |
| Remittance | payroll number\*, amount\*, member name, reason |

\* Required. A text a spreadsheet could run as a formula is written with a leading apostrophe.

### Shapes the survey found

Shapes to start a profile from, not rows to seed: a profile belongs to a tenant, and no file names a
provider. Each must be checked with a real file (ADR 0067, "File formats").

| Shape | Direction | Reference | Notes |
| --- | --- | --- | --- |
| Mobile-money statement | `TWO_COLUMNS` | The receipt number, shared by a payment and its charge | Grouped thousands; skip lines not completed; the payer types the account number, so map it to the member number |
| Government-gateway statement | `SIGNED` | The transaction receipt | The control number is the payer's reference |
| Bank statement | `TWO_COLUMNS` or `CODE` | Often blank or repeated | `occurrence` tells equal lines apart |
| Mobile-money bulk payment | Written | The payout's own | A provider may cap records and the amount of each: the operator splits the batch |
| `camt.053` | `CdtDbtInd` | `AcctSvcrRef`, else `EndToEndId` | One line for each entry; a batched entry is one line |
| MT940 | The mark of field `:61:` | The bank reference, else the customer's | Field `:86:` is the details |

## Proofs

Read-only queries under `docs/operations/sql/`, each run by the daily sweep and tested with a
planted violation. The two clearing proofs and "Receipt whole" are one file,
`payments-clearing.sql`, which the sweep counts through accounting's port `ModuleLedgerProof`.

| Proof | Holds | Added by |
| --- | --- | --- |
| Receipts clearing | For each receipt and branch, the clearing lines sum to zero, or to its amount while `UNCLEARED` or for what a `SPLIT` one has not credited; the account's balance is the sum of those | #573 |
| Receipt whole | An `ALLOCATED` receipt's live allocations sum to its amount; a remittance's receipts to its payment | #573, #581 |
| Teller cash | For each branch the tills' balances equal `TELLER_CASH`, and each balance its movements | #574 |
| Suspense | Open items equal `SUSPENSE` | #577 |
| Payouts clearing | For each branch, the account's balance is what is raised and not yet issued | #573 |
| Transit | `TRANSIT` equals the transfers sent and not received | #576 |

## SASRA Appendix 8

Clause 7.a's financial transaction log is not a table: it is a read over what already exists, one
row for each receipt, payout and cash transfer.

| Appendix 8 field | Receipt | Payout |
| --- | --- | --- |
| UserID | `created_by` | `proposed_by` |
| ProductIDName | The allocations' `obligation_type` and the provider's name for it | `source_module` |
| BranchID | `branch_id` | `branch_id` |
| AccountID | `settlement_account_id` or the session's till; each `obligation_reference` | The same, and the masked beneficiary |
| CustomerID | `member_id` | `member_id` |
| TransactionID | `receipt_number` and `settlement_journal_id` | `id` and `issue_journal_id` |
| TransactionDescription | `channel`, `external_reference` | `channel`, `source_reference` |
| TransactionDateTime | `created_at`, with `business_date` and `value_date` | `decided_at`, with the journal's date |
| TransactionType | Credit; Transfer for `INTERNAL` | Debit |
| TransactionAmount | `amount`, `currency_code` | `amount`, `currency_code` |
| AuthorizedBy | The `teller_approval`'s decider; a reversal's; else the user | `decided_by` |

## Personal data

| Table | What | On erasure |
| --- | --- | --- |
| `member_payout_account` | Name, bank, account, phone | Overwritten; the row stays, `ENDED` |
| `payout_instruction` | A copy of it | Overwritten once `CONFIRMED` or `FAILED`; a cancelled one holds no copy |
| `receipt` | What the payer typed | Overwritten |
| `cheque` | The drawer | Overwritten |
| `statement_line` | Narrative and counterparty | Overwritten on lines matched to the member |
| `checkoff_remittance_line` | A payroll number nobody has | It names no member, so there is nothing of a member's to erase |
| The reasons marked above | Free text | Overwritten with a fixed text |
| Stored files | Whole statements and lists | Not one member's to erase: destroyed when refused; how long a read one is kept is settled at the gate (#584) |

Each envelope is a `TenantCiphertextSource`. `payments` registers a `MemberDataEraser` for each of
them and for the reasons, and a `MemberHoldings` where the access export states something.
