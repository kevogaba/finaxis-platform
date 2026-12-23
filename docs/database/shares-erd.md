# Share Schema

This document is the database-design authority for epic #551 (E3 Shares and shareholding).
[ADR 0064](../adr/0064-member-share-capital-and-dividends.md) records the decisions (D1-D13),
workflows (W1-W6) and design points (S1-S14) it implements. ADR 0064 is **Accepted**. Only
"Products (#553)" is built.

Each sub-issue transcribes its tables. If implementation proves a change is required, change this
document (and ADR 0064 where a decision moves) first, then write the forward-only migration.

## Conventions

| Shorthand | Meaning |
| --- | --- |
| **STD** | `id UUID PK DEFAULT uuidv7()`; `guid UUID NOT NULL DEFAULT uuidv7()` unique; `created_at TIMESTAMPTZ NOT NULL`; `created_by UUID` null; `updated_at TIMESTAMPTZ NOT NULL`; `updated_by UUID` null; `row_version BIGINT NOT NULL DEFAULT 0 CHECK (>= 0)` |
| **APP** | `id`, `guid`, `created_at`, `created_by` only (append-only) |
| **TENANT** | `organisation_id UUID NOT NULL` FK `organisation (id)`, and `UNIQUE (organisation_id, id)` |
| **FK(x)** | Composite `(organisation_id, x_id)` to the target's `(organisation_id, id)` |
| **DECISION** | `proposed_by UUID NOT NULL`, `proposed_at TIMESTAMPTZ NOT NULL`, `decided_by UUID`, `decided_at TIMESTAMPTZ`, `decision_reason TEXT`, with the four `CHECK`s below |
| Money | `NUMERIC(23, 6)`, the ledger's type |

**DECISION's checks:** decided exactly when not `PENDING`; the decider of an approval or rejection
is not the proposer; a withdrawal is the proposer's; a reason of 1-500 characters, not only spaces,
exactly when `REJECTED`.

Rules for every table:

- The application role gets what each table states, after a `REVOKE ALL`. Nothing grants `DELETE`,
  `TRUNCATE`, `REFERENCES` or `TRIGGER`, except `DELETE` on `share_opening_line`. Each table is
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
    share_account ||--o{ share_transfer : "from or to"
    share_account ||--o{ share_offset : "set off from"
    opening_balance_batch ||--o{ share_opening_line : "detailed by"
    share_account ||--o{ share_opening_line : "opens"
    surplus_appropriation ||--o{ dividend_declaration : "funds"
    dividend_declaration ||--o{ dividend_allocation : "allocates"
    share_account ||--o{ dividend_allocation : "earns"
```

## Products (#553)

### `share_product`

STD, TENANT. What never changes about a product. It has no status: a product can be used while one
of its versions is in force (ADR 0064 S11).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `code` | `TEXT` | no | `^[A-Z][A-Z0-9_-]{0,39}$`; `uq_share_product_code (organisation_id, code)` |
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
decision_reason, updated_at, updated_by, row_version)`. The terms cannot be rewritten.

### As built (#553)

`V80__share_products.sql` transcribes both tables, with `share_product.view` (`VIEW`, `LOW`,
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

The product's `FOR UPDATE` lock serialises proposals. An approval locks the pending version, the
approved one, then the business date.

## Accounts and movements (#554)

### `share_account`

STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `share_product_id` | `UUID` | no | FK(share_product); `uq_share_account_member_product (organisation_id, member_id, share_product_id)` |
| `branch_id` | `UUID` | no | FK(branch); the member's home branch when the account opened |
| `account_number` | `TEXT` | no | 1-40, unique per tenant; the register's share number |
| `status` | `TEXT` | no | `OPEN`, `FROZEN`, `CLOSED` |
| `opened_on` | `DATE` | no | Business date |
| `closed_on` | `DATE` | yes | Set exactly when `CLOSED`, `>= opened_on` |
| `buildup_starts_on` | `DATE` | yes | Admission date; set for `COMPULSORY` products (S8) |
| `dividend_payout_route` | `TEXT` | yes | `SAVINGS`, `CASH`, `REINVEST`, `PAYABLE`; null means the by-law default (S9) |

Privileges: `SELECT, INSERT`, `UPDATE (status, closed_on, dividend_payout_route, updated_at,
updated_by, row_version)`.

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
| `journal_entry_id` | `UUID` | no | FK(journal_entry) |
| `reverses_movement_id` | `UUID` | yes | FK(share_movement); set exactly for `REVERSAL`; unique |
| `reason` | `TEXT` | yes | 1-500; required for `REVERSAL` |

The account is part of the source's uniqueness because a transfer's two legs share one reference.
Index `(organisation_id, share_account_id, value_date, id)` serves statements and the weighted
average. Privileges: `SELECT, INSERT`.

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

`to_member_id` replaces the epic's required `to_account_id`: an approved applicant has no account
until approval opens one. Privileges: `SELECT, INSERT`, `UPDATE (status, to_account_id, decided_by,
decided_at, decision_reason, updated_at, updated_by, row_version)`.

## Offsets (#558)

### `share_offset`

STD, TENANT, DECISION. `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `share_account_id` | `UUID` | no | FK(share_account) |
| `offset_kind` | `TEXT` | no | `DEFAULT_SEIZURE`, `EXIT_NETTING` |
| `loan_reference` | `TEXT` | no | 1-100; an opaque id, the debt set off |
| `amount` | Money | no | `> 0` |
| `notice_given_on` | `DATE` | no | The notice of set-off (S5) |
| `approving_officers` | `JSONB` | no | A non-empty array of actor ids from the loan decision (SASRA 2.d) |
| `request_reason` | `TEXT` | no | 1-500 |

Privileges: `SELECT, INSERT`, `UPDATE` on the decision columns, `status`, `updated_at`,
`updated_by` and `row_version`.

## Opening detail (#557)

### `share_opening_line`

STD, TENANT. The per-member detail of a draft opening batch (S7).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `opening_balance_batch_id` | `UUID` | no | FK(opening_balance_batch) |
| `share_account_id` | `UUID` | no | FK(share_account); unique per batch |
| `amount` | Money | no | `> 0`, the paid amount |

Privileges: `SELECT, INSERT, DELETE`, and `UPDATE (updated_at, updated_by, row_version)`. Rows may
be deleted only while the batch is a draft (service rule). The `OPENING` movements are the lasting
record.

## Dividends (#559, #562, #564)

### `dividend_declaration`

STD, TENANT. #559. `DRAFT`, `PENDING_APPROVAL`, `APPROVED`, `POSTED`, `CANCELLED`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `appropriation_id` | `UUID` | no | FK(surplus_appropriation); one declaration per appropriation that is not `CANCELLED` |
| `total_declared` | Money | no | `> 0`, not above the appropriation's dividend total (service rule) |
| `basis` | `TEXT` | no | `YEAR_END_BALANCE`, `WEIGHTED_AVERAGE` |
| `rate` | `NUMERIC(20, 10)` | yes | Total divided by the basis; set by the computation |
| `computation_run` | `INTEGER` | no | `>= 0`; the run whose allocations count |
| `withholding_tax_percent` | `NUMERIC(7, 4)` | yes | Read from the pack at approval |
| `pack_version_id` | `UUID` | yes | The pack version the gates and rate came from |
| `bylaw_version_id` | `UUID` | no | The by-laws the basis came from |
| `regulator_approval_reference` | `TEXT` | yes | 1-200; required where the pack says so |
| `capital_evidence_document_id` | `UUID` | yes | The attested document; required at approval |
| `submitted_by`, `submitted_at` | `UUID`, `TIMESTAMPTZ` | yes | Both or neither |
| `approved_by`, `approved_at` | `UUID`, `TIMESTAMPTZ` | yes | Not the creator or submitter |

The epic's `fiscal_year_id` is dropped: the appropriation names the closed year, including one that
closed before go-live and has no fiscal year here. Privileges: `SELECT, INSERT`, and `UPDATE` on
everything except `organisation_id`, `appropriation_id` and the creation columns.

### `dividend_allocation`

STD, TENANT. #559. A recomputation inserts a new run; earlier runs stay.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `dividend_declaration_id` | `UUID` | no | FK(dividend_declaration) |
| `share_account_id` | `UUID` | no | FK(share_account); unique per declaration and run |
| `computation_run` | `INTEGER` | no | `> 0` |
| `basis_amount` | Money | no | `>= 0` |
| `gross` | Money | no | `>= 0` |
| `withholding_tax`, `dues_deducted`, `net` | Money | yes | All or none; each `>= 0`; they sum to `gross` |
| `payout_route` | `TEXT` | yes | The route taken |
| `status` | `TEXT` | no | `COMPUTED`, `POSTED`, `ROUTED` |
| `journal_entry_id` | `UUID` | yes | FK(journal_entry); set from `POSTED` on |

Privileges: `SELECT, INSERT`, `UPDATE (withholding_tax, dues_deducted, net, payout_route, status,
journal_entry_id, updated_at, updated_by, row_version)`. The basis and gross cannot be rewritten
(S9).

## Changes outside `shares`

| Object | Change | Issue |
| --- | --- | --- |
| `chk_surplus_appropriation_line_kind` | Admit `DIVIDEND` | #559 |
| `BylawParameterKey` | `minimum_share_capital`, then `dividend_basis`, `dividend_default_payout_route` (code only) | #553, #559, #564 |
| `RegulatoryParameterCatalog` | The keys of ADR 0064 "Pack keys" (code only) | as listed there |
| `AccountRole` | `DIVIDEND_RESERVE`, `MEMBER_PAYABLE` (code only) | #553 |

## Proofs

`docs/operations/sql/` gains the query for the sweep's new step (#557). For each tenant:

1. every `share_balance.paid_amount` equals the sum of its movements;
2. every `share_capital_total.paid_amount` equals the sum of its balances;
3. per currency, that total equals the `SHARE_CAPITAL` control balance, with its sign turned.

## Quoted clauses

Read on 2026-12-23. The regulations of the E0 seed keep their own citations in
[the regulatory schema](regulatory-erd.md).

| Text | Copy read |
| --- | --- |
| Tanzania, Cooperative Societies Act, 2013 (No. 6 of 2013) | `https://faolex.fao.org/docs/pdf/tan168824.pdf` (Act Supplement No. 1, 3 January 2014) |
| Tanzania, GN 675 of 2019 | `https://www.bot.go.tz/Publications/Acts,%20Regulations,%20Circulars,%20Guidelines/Regulations/en/2020031803513151.pdf` |
| Tanzania, Income Tax Act, Cap. 332 R.E. 2023 | `https://www.tra.go.tz/images/uploads/acts/The_Income_Tax_Act.pdf` |
| Kenya, Co-operative Societies Act, Cap. 490 | `https://pckamunya.co.ke/wp-content/uploads/2018/07/Co-operative-Societies-Act.pdf` (a copy of the 2012 revised edition) |
| Kenya, Co-operative Societies Rules, 2004 | `https://www.findevgateway.org/sites/default/files/publications/files/mfg-en-paper-kenya-the-co-operative-societies-rules-2004-2004.pdf` |
| Kenya, LN 95 of 2010 | `https://www.sasra.go.ke/download/sacco-society-regulations/` (SASRA's copy, as made) |
| Kenya, LN 82 of 2020 | the Tufts University copy cited in [the regulatory schema](regulatory-erd.md) |
| Kenya, Income Tax Act, Cap. 470, as at 1 July 2026 | `https://www.kra.go.ke/images/publications/Income-Tax-Act-2026.pdf` |

The Kenyan Act and Rules are copies of older editions; a current consolidation was not reachable.

**Tanzania**

- Act s.45(1): "No member other than a registered society shall hold more than one fifth of the
  share capital of any cooperative society."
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
