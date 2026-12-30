# ADR 0068: Member Deposits And Savings

## Status

**Accepted** (2026-12-30, #586, epic #585): the owner merged it. Decisions D1-D13, workflows W1-W8
and the epic's seven open decisions (option A each) were signed off by the owner on 2026-12-17. They
are recorded here unchanged, except where a design point below amends one and says so. The [owner
decisions](#owner-decisions) O1-O8 were made on 2026-12-27.

It is built by #587 to #602. The column-level design is [the deposit
schema](../database/deposits-erd.md), which every E5 migration implements.

Date: 2026-12-27

Builds on: ADR 0018 (atomic financial writes), ADR 0030 (gated reads, mutation implies view),
ADR 0059 (year-end close), ADR 0060 (regulatory packs), ADR 0061 (account roles, openings), ADR 0062
(member register and by-laws), ADR 0063 (jobs), ADR 0064 (shares, whose write path this copies),
ADR 0066 (a switch for every maker-checker decision), ADR 0067 (payments).

## Context

A SACCO owes its members two kinds of money. **BOSA deposits** are built up monthly, back loans and
guarantees, and leave only when the member does. **FOSA savings** may be withdrawn. Both are
liabilities, both earn interest, and mistaking one for the other either pays out money that backs a
loan or locks money a member may take. E5 keeps them on one engine and in two ledgers.

## Decisions from the epic

| # | Decision | Amended by |
| --- | --- | --- |
| D1 | One module `deposits`, two families. `deposit_family` (`BOSA`, `FOSA`) is set on the product at creation and never changes. | |
| D2 | Each family has its own control account: BOSA the new class `MEMBER_DEPOSITS`, FOSA `SAVINGS_DEPOSITS`. | N2 |
| D3 | Only `FamilyPolicy` branches on the family, held by an ArchUnit rule. | |
| D4 | Separate routes and permissions for each family. | |
| D5 | Every movement is a ledger posting, in one transaction, with a unique source reference. | |
| D6 | FOSA to BOSA is a contribution. BOSA to FOSA happens only at exit. One journal. | N8 |
| D7 | Holds make money unavailable, and a pledge is used once. | N9 |
| D8 | One interest engine: FOSA accrues daily; BOSA earns a yearly rebate from the appropriation. | N6, O2 |
| D9 | Accruals post to the ledger, one journal per tenant and day, as an end-of-day step. | N5 |
| D10 | Fixed deposits are terms on an account, with a maturity job. | N7, O6 |
| D11 | Dormancy and unclaimed assets follow the pack. | N10, O7 |
| D12 | Products ask through ports and never read the tables. | |
| D13 | Module `deposits`, BIAN Savings Account and Term Deposit (adapted), permission block `46000000-`. | N12 |

The seven open decisions, all option A: separate routes and permissions; one accrual journal per
tenant and day; the rebate's payout is the member's choice within the by-laws; FOSA to BOSA is
allowed; no Tanzanian unclaimed rule until a law is found; the day count is set per product,
actual/365 by default; a child's account belongs to a guardian member.

## Owner decisions

Decided by the owner on 2026-12-27.

| # | Question | Decision |
| --- | --- | --- |
| O1 | How is E5 delivered? | Stacked pull requests, one branch for each sub-issue, on top of E4. |
| O2 | How is yearly BOSA interest booked? | Each SACCO chooses: as an expense of the year, or out of the surplus (N6). It widens D8. |
| O3 | What does a member who leaves before the yearly rate is set earn? | Interest to the exit date at an approved interim rate, paid with the refund (N6). |
| O4 | How is the monthly BOSA contribution set? | The amount each member agreed to, never below the by-law minimum (N4). |
| O5 | May a SACCO take deposits before it switches to receipts? | No. Deposits move only through receipts and payouts (N3). |
| O6 | What does ending a fixed deposit early cost? | A share of the interest earned, set by the product. Never the principal (N7). |
| O7 | Unclaimed savings in Tanzania? | The 2014 rule is built **and turned on**: its values ship with #599 (N10). It replaces the epic's "no rule until a law is found". |
| O8 | When does a cash savings withdrawal at the counter need a second person? | Only above the teller's own limit; for a teller with no limit set, every time (N8). |

O7 was decided knowing that nobody has confirmed that GN 496 of 2014 still applies. It stays a
go-live condition of #602 that a lawyer confirms it.

## Market facts

What was read for this record on 2026-12-27. **A figure becomes a pack value only when a platform
pair publishes it with its citation, and no code states one.** The one exception is O7: #599's
migration publishes the Tanzanian unclaimed values. The status says how each was read:

- *Text*: the regulation itself, from the copy named.
- *Summary*: a reading tool's account of a copy of the regulation, not compared word for word. It is
  read against the text before it is published.
- *Secondary*: someone else's summary.

| Fact | Source | Status |
| --- | --- | --- |
| **Tanzania.** Category A may accept savings; accepting deposits needs category B; nobody operates current accounts | GN 675 of 2019 reg 13 | Text |
| "Deposits" are money "for a stipulated term", so a category A licence covers no fixed or call deposit | GN 496 of 2014, definitions | Text; the reading is ours |
| The current rate and yearly yield are disclosed; a worse term needs advance written notice | GN 675 regs 73-75 | Text |
| Withdrawals above an amount in the by-laws need 14 days' written notice | GN 496 reg 61(3) | Text |
| Dormant after one year without a transaction; abandoned after five years without contact; 90 days' notice; then to the reserve fund with the general meeting's approval; restored if the member returns | GN 496 reg 62 | Text |
| Whether GN 496 still applies beside GN 675 | None found | **Open** (ADR 0064) |
| 10% is withheld from interest | Revenue authority's rate table 2025/26 | Secondary; nothing on SACCOS found |
| **Kenya, deposit-taking.** Non-withdrawable deposits are refunded only on leaving, once debts and guarantees are cleared, within 60 days of notice | LN 95 of 2010 reg 22 | Summary |
| A term deposit has a certificate stating its terms | LN 95 reg 25 | Summary |
| Dormant after six months, abandoned after five years, with 90 days' notice | LN 95 reg 27 | Summary |
| **Kenya, non-deposit-taking.** The society may not carry on deposit-taking business, so it offers no withdrawable savings | LN 82 of 2020 reg 16(a) | Summary; the reading is ours |
| Refund on leaving within 60 days of written notice; the balance never becomes shares | LN 82 reg 23 | Summary |
| Dormant after 12 months; the Unclaimed Financial Assets Act applies | LN 82 reg 27 | Summary |
| Interest runs pro rata until the deposit is refunded; it is not paid from borrowings | LN 82 regs 72(2), 51(3) | Summary |
| **Kenya, all.** 14 days' notice before a set-off | Co-operative Societies Rules 2004 r.30 | Text (ADR 0064) |
| Savings and matured time deposits are unclaimed after five years; a renewing time deposit seven years after its first term. Notice to the owner 60 days to a year before the report, which is due on 1 November for the year to 30 June | Unclaimed Financial Assets Act 2011 ss.6, 19, 20, 22 | Summary |
| 15% is withheld from bank interest of residents; for individuals it is final where it qualifies | Revenue authority's published rates; Income Tax Act s.2 | Secondary; **nothing on SACCO deposit interest found** |

A lawyer confirms the readings marked "ours" and a tax adviser both tax rates before a pack version
states them. Both are go-live conditions of #602. The controls come from SASRA's draft *Guidelines
on ICT for Regulated SACCOs*, sections 2 and 3.

## Design points

### N1. What a SACCO may offer is the licence's (amends D1)

The pack key `deposit_product_types_allowed` lists the product types a licence admits:
`MEMBER_DEPOSIT`, `ORDINARY`, `TARGET`, `CHILDREN`, `HOLIDAY`, `FIXED`, `CALL`. A product of another
type is refused at proposal and again at approval, and with no published value every product is
refused `regulatory.parameter_missing`, as share terms are. So a non-deposit-taking society in Kenya
gets BOSA only, with no country in code.

The key is judged on the start date of each version. A type the law withdraws later is not closed by
the platform: no new version is approved, and the society runs the product down.

### N2. Two control accounts (settles D2)

- `ControlSubledgerKind` gains `MEMBER_DEPOSITS`, and `AccountRole` gains `SAVINGS_DEPOSITS`. The
  role `MEMBER_DEPOSITS` keeps its name and means BOSA from now on; nothing uses it yet. Two roles
  are needed because one journal may name both families (N8).
- A product's mapping set is accepted only when its family's role resolves to that family's control
  account.
- Every seeded chart (`V75`) has **one** control account, "members' deposits", of the class
  `SAVINGS_DEPOSITS`. #587 seeds a second version of each template with both. A tenant that has
  adopted version 1 creates the BOSA account itself, before its first BOSA product, following
  `docs/operations/bosa-control-account.md`. **No migration touches a tenant's chart or moves a
  posted balance.** The old account holds nothing yet: no manual journal reaches a control account,
  and an opening balance on one waits for the module that keeps its accounts.

### N3. The write path, and where money comes from (O5)

`DepositMovementService` is the one writer of `deposit_movement` and `deposit_balance`, for both
families, and follows the write path ADR 0064 and the shares gate set down: `MANDATORY`, inside the
posting transaction, the movement and the journal together, a repeat of a source reference replays.

- **Money in** arrives only through `ObligationProvider` (type `DEPOSIT`): a receipt, a check-off or
  held money. There is no route that types a deposit in. **Money out** leaves only through
  `PayoutDispatcher`.
- So a product is approved only once the tenant has `payments_through_receipts` on, and the
  provider's `unready` names any product whose credit does not debit receipts clearing.
- An obligation is named by the account's id, or by the product's id while the member has no BOSA
  account: the first payment opens it, in the member's home branch, as shares do. A savings account
  is opened by staff.
- The default savings account serves `excessTargetOf`: the member's oldest open account of the type
  `ORDINARY`. Deposits also serve the `SAVINGS` route of a dividend (`DividendPayout`), so
  `deposits` depends on `shares`, and `shares` on nothing here.
- An account's branch is where it opened and never changes. Every posting of it is in that branch.
- An account is never overdrawn, by service and by `CHECK`.

| Event | Debit | Credit |
| --- | --- | --- |
| `BOSA_CONTRIBUTION` | `CLEARING` | `MEMBER_DEPOSITS` |
| `SAVINGS_DEPOSIT` | `CLEARING` | `SAVINGS_DEPOSITS` |
| `SAVINGS_WITHDRAWAL` | `SAVINGS_DEPOSITS` | `PAYOUTS_CLEARING` |
| `SAVINGS_TRANSFER` | `SAVINGS_DEPOSITS` | `SAVINGS_DEPOSITS` (another account) |
| `SAVINGS_TO_BOSA` | `SAVINGS_DEPOSITS` | `MEMBER_DEPOSITS` |
| `SAVINGS_TO_OBLIGATION` | `SAVINGS_DEPOSITS` | `CLEARING` |
| `SAVINGS_INTEREST_ACCRUED` | `INTEREST_EXPENSE` | `INTEREST_PAYABLE` |
| `SAVINGS_INTEREST_PAID` | `INTEREST_PAYABLE` | `SAVINGS_DEPOSITS` |
| `SAVINGS_INTEREST_TAX` | `INTEREST_PAYABLE` | `TAX_PAYABLE` |
| `SAVINGS_INTEREST_FORFEITED` | `INTEREST_PAYABLE` | `INTEREST_EXPENSE` |
| `BOSA_INTEREST_ACCRUED` | `INTEREST_EXPENSE` | `INTEREST_PAYABLE` |
| `BOSA_INTEREST_APPROPRIATED` | `DEPOSIT_INTEREST_RESERVE` | `INTEREST_PAYABLE` |
| `BOSA_INTEREST_PAID` | `INTEREST_PAYABLE` | By route: `MEMBER_DEPOSITS`, `SAVINGS_DEPOSITS`, `PAYOUTS_CLEARING` or `MEMBER_PAYABLE`; and `TAX_PAYABLE` |
| `SAVINGS_CHARGE` | `SAVINGS_DEPOSITS` | `FEES` |
| `DIVIDEND_TO_SAVINGS` | `MEMBER_PAYABLE` | `SAVINGS_DEPOSITS` |
| `LOAN_TO_SAVINGS` (#610) | `MEMBER_PAYABLE` | `SAVINGS_DEPOSITS` |
| `BOSA_REFUND` | `MEMBER_DEPOSITS` | `PAYOUTS_CLEARING` |
| `SAVINGS_REFUND` | `SAVINGS_DEPOSITS` | `PAYOUTS_CLEARING` |
| `REFUND_RETURNED` | `PAYOUTS_CLEARING` | `MEMBER_PAYABLE` |
| `REFUND_PAYOUT` | `MEMBER_PAYABLE` | `PAYOUTS_CLEARING` |
| `BOSA_OFFSET_PRINCIPAL`, `_INTEREST`, `_FEES` | `MEMBER_DEPOSITS` | `PRINCIPAL`, `INTEREST_RECEIVABLE`, `FEES_RECEIVABLE` |
| `SAVINGS_OFFSET_PRINCIPAL`, `_INTEREST`, `_FEES` | `SAVINGS_DEPOSITS` | The same |
| `UNCLAIMED_REMITTED` | `SAVINGS_DEPOSITS` | `SETTLEMENT` |
| `UNCLAIMED_TO_RESERVE` | `SAVINGS_DEPOSITS` | `UNCLAIMED_RESERVE` |
| `UNCLAIMED_RESTORED` | `UNCLAIMED_RESERVE` | `SAVINGS_DEPOSITS` |

### N4. The BOSA contribution (O4)

- The optional by-law `minimum_monthly_deposit` is the least a member may agree to.
  `deposit_contribution_plan` keeps what each member agreed to, dated from the first of a month and
  never rewritten: a change is a new row. A month asks the amount agreed to on its first day, or the
  by-law's where that is more or none was agreed.
- **What is due** is the sum of the months' amounts since the first full month after admission (and
  after the product's first terms), or since the first plan if that is earlier, less all that was
  ever contributed. It is worked out when asked (as ADR 0064 S8), so paying ahead counts and
  catching up clears it at once. Opening balances and interest are not contributions.
- The by-law asks once: of the member's oldest BOSA account, or of the society's oldest BOSA product
  while they have none. Another BOSA account is asked only what the member agreed to.
- The obligation's `due` is what is overdue from earlier months and `expected` adds this month's.
  The deduction schedule therefore asks for what each member agreed to, and arrears in full.
- A member who has not paid for a month before this one stands `BOSA_CONTRIBUTION_OVERDUE`, is told
  once a month, and is on the list of those behind. Nothing else happens to them here: E6 decides
  what it means for a loan.

### N5. Savings interest (amends D9)

- **When.** Nothing on the platform runs long work at the end of a day, and moving the date is one
  short transaction. So `common::dayend` gains `DayLeftTask`: after the date has moved, `lifecycle`
  queues one job for each task from the event it already publishes. This replaces W4's "before the
  business date rolls".
- **For which day.** One run for each **calendar** day left behind, in order, including days the
  date jumped over. A run works out what each account held at the **end** of its day, from the
  balance less later movements, so what is posted meanwhile does not matter.
- **How it is dated.** On the day it accrues for. The day is over and its movements are complete, so
  the posting is of a new entry type, `ACCRUAL`, which posts on its own authority as `REVALUATION`
  does (ADR 0055) and needs its period open. A period is not closed while a day of it has not been
  accrued: accounting declares the port `PeriodCloseCheck`, and `deposits` answers it. Interest is
  thus never in the wrong month or year.
- **How much.** Balance × the yearly rate of its tier ÷ the day count's basis, kept to six decimals
  on the account. The tiers are the version's, each with the balance it starts from, and the whole
  balance earns the rate of the tier it is in (`WHOLE`) or each slice its own (`SLICE`), as the
  product says. No interest is earned below the version's minimum interest balance.
- **What is posted.** One journal for each day, product and branch, because a product names its
  accounts and an account its branch. It posts whole minor units and the run keeps the remainder, so
  what is posted differs from the accounts' sum by less than one unit a product and branch, for
  good. The proof holds exactly that.
- **Paying it.** On the last day of the product's month, quarter or year the same run credits each
  account's whole units, less the pack's `interest_withholding_tax_percent`, in batches. The
  remainder stays accrued. With no published rate nothing is paid: it stays accrued, is reported,
  and is paid by the first run after the rate is published.
- **A credit undone later.** The next run takes back what the reversed amount had earned, as far as
  it is still accrued. What was already paid stays, and is reported.
- **Size.** The largest society has 98,000 members. A run commits in batches and resumes where it
  stopped; #592 measures a day and a month end at that size.

### N6. BOSA interest (O2, O3; amends D8 and W6)

The epic paid a "rebate" from the surplus. Kenya's rules treat it as interest that runs until the
refund, and the seeded Kenyan charts already hold an "interest expense on deposits" account. The
owner lets each society choose, so the optional by-law `deposit_interest_source` says which:

| | `EXPENSE` (also when nothing is stated) | `SURPLUS` |
| --- | --- | --- |
| What it is | A cost of the year it was earned in | A share of what the year left over |
| Declared | After the year's last day and before its final period closes | Once the year is closed and its appropriation, with a `DEPOSIT_INTEREST` line, is posted |
| Limit | None on the platform | The year's declarations together never exceed that line |
| Posted | `ACCRUAL` dated the year's last day, from `INTEREST_EXPENSE` | On the current business date, from `DEPOSIT_INTEREST_RESERVE` |
| The year-end close | Waits while a declaration of the year is undecided, or approved and not yet posted whole | Is not held |
| The appropriation | Is not touched | Cannot be reversed while a live declaration rests on it |

The by-laws in force on the year's last day decide, and the declaration keeps what they said, so a
later change never moves a year from one way to the other. Societies that chose differently have
income statements that cannot be compared; the by-law's description says so.

Both ways then go the same road:

1. The society declares a **rate for each BOSA product** on the by-law basis
   `deposit_interest_basis`: `YEAR_END_BALANCE` or `WEIGHTED_AVERAGE` (the mean of the month-end
   balances). A job works out each account's gross, rounded down to the minor unit. What rounding
   leaves in an appropriation stays in its reserve and is reported.
2. A second person approves it, and it is posted in batches to `INTEREST_PAYABLE`.
3. Once the general meeting has agreed, its minute is attached and the interest is **paid** on the
   current date, net of tax, by the route the member chose, else the by-law
   `deposit_interest_default_route` (`DEPOSITS`, `SAVINGS`, `CASH`, `PAYABLE`; not stated is
   `DEPOSITS`).
4. Until the first payment it can be reversed as a whole and declared again.

**A member who leaves** is paid with the refund: what was posted and not paid, and for the days
since the last declared year, balance × the approved **interim rate** ÷ 365. It is an `INTERIM`
declaration, which posts nothing by itself. With none in force the exit waits
(`deposit_interest_rate_missing`); a rate of zero is a decision and is allowed. A yearly run leaves
out accounts that are closed.

An interim payment is an **expense in both cases**: the year it belongs to has no surplus yet, so
there is nothing to take it from.

### N7. Fixed and call deposits (O6)

- A term is a row of its own, and a rollover is a **new** row: the epic's one row for each account
  would lose the history. An account of the type `FIXED` or `CALL` has one running term.
- The rate and every rule are copied to the term when it is placed. The principal comes from the
  member's savings or a receipt. No other credit is taken while a term runs.
- The run of N5 for the maturity date pays the interest and follows the instruction: roll over the
  principal, with or without interest, at the rate then in force; transfer to a savings account; or
  pay out. A transfer or payout that cannot be made leaves the money on the account, matured and
  earning nothing, and tells the member. Maturity on a day the date jumped over is handled in its
  turn.
- **Ending early** is asked by one person and approved by a second. The member keeps the product's
  `early_interest_percent` of the interest earned so far and loses the rest
  (`SAVINGS_INTEREST_FORFEITED`), and never any principal. At exit and at death nothing is lost.
- A call deposit has no maturity date. It is paid after the notice its product states.

### N8. Withdrawals and transfers

- A withdrawal is refused when the account is not `OPEN`, the amount is above what is available (the
  balance less active holds and the product's minimum balance), a term runs, the notice is not over,
  or the member's standing holds `SUSPENDED`, `EXITING`, `KYC_EXPIRED` or
  `SIGNATORIES_INSUFFICIENT`.
- For a joint, group or company member the withdrawal names who signed, and they must satisfy the
  mandate.
- The optional by-laws `withdrawal_notice_above` (money) and `withdrawal_notice_days` ask for
  notice of a large withdrawal. It is recorded, holds nothing, and is used once.
- It posts and dispatches a payout in one transaction. Cash is then paid from a till under the
  teller limits of ADR 0067 M11, and a bank or mobile payment in an approved batch.
- **A cash withdrawal at the counter needs a second person only above the teller's own limit**
  (owner's decision, 2026-12-27, O8). Within it the teller pays at once; above it, or for a teller
  with no limit set, it waits for one. So here a missing limit asks for approval, where ADR 0060 Q11
  lets the act proceed. This is for payouts of savings only: the others keep their approval. A
  payout that fails is reversed through `PayoutSource`.
- **One till serves both directions.** A cash deposit is a receipt into the teller's open session
  and a cash withdrawal is a payout from the same session, on the same till and in the same count
  (ADR 0067 M10, M11). E5 has no till, session or cash movement of its own.
- A transfer goes from a savings account to another savings account of the same member, to their
  BOSA deposits, or to something they owe (#597). It is final. To another member's savings it is
  allowed only where the pack's `member_to_member_transfer_allowed` says so, because Tanzania bars
  "transfer of funds" unless authorised (GN 675 reg 13(3)(g)).
- BOSA has no withdrawal and no transfer route. **It never pays for shares**, in any market: the
  shares obligation is not offered to it.

### N9. Holds

- `deposit_hold` is unique on its obligation reference for as long as it is active, across accounts:
  a pledge backs one obligation. The available balance is worked out, never stored.
- `LOAN_COLLATERAL` and `GUARANTEE_LIEN` are placed, lowered and released only through the port
  `DepositHolds`, in the lender's transaction. `LEGAL` is placed and released by staff: it is one
  more kind of account request (N13), asked with `maintain` and approved by a second person with
  `approve`, and nothing is held before the approval. `UNCLEARED` is not used: a cheque's money is not credited until it clears (ADR 0067 M12).
  The kind stays in the list for a channel that credits first.
- A hold for more than is available is refused. A legal order alone may hold more than there is,
  because it also catches what arrives later. It does not stop a mistaken receipt from being undone:
  that money was never the member's. A pledge does stop it.
- A held account still takes credits and earns interest.

### N10. Dormancy and unclaimed money (O7; amends D11)

- The daily run makes a savings account `DORMANT` when its member has done nothing on it for the
  product's `dormancy_months`, never more than the pack's `savings_dormancy_months`. Interest,
  charges and postings of the society are not activity; placing or calling a term, or giving
  instructions for one, is. BOSA follows the member and has none.
- A dormant account takes credits, which do not wake it. Reactivation is asked with the member
  present, needs current KYC, and is approved by a second person.
- The pack describes what follows with plain keys, so another country's rule is data:
  `unclaimed_after_months`, `unclaimed_after_months_renewing_term`, `unclaimed_notice_days`,
  `unclaimed_destination` (`AUTHORITY`, `SOCIETY_RESERVE`), `unclaimed_needs_general_meeting`.
  Without the first two no case is ever opened.
- **#599's migration publishes the Tanzanian values** (O7) as the next version of the two Tanzanian
  packs, in `V100`'s way: dormant after 12 months, unclaimed after 60, 90 days' notice, to the
  society's reserve, with the general meeting's approval, each citing GN 496 reg 62. A platform pair
  can end or change them at any time by publishing a later version. The Kenyan values are published
  by a platform pair, once read against the text.
- A case is opened, the member is told and, when they cannot be reached, their next of kin, then the
  notice runs. A second person approves the end: the balance is paid to the authority, or moved to
  the reserve with the meeting's minute. A member who comes back before is reactivated. After a
  transfer to the reserve the old balance is restored; after a payment to the authority the member
  claims there, and the case records it.
- From the opening of a case no charge is taken.
- #599 adds the messages in `en` and `sw`. They name no amount.
- Money moved to the reserve is credited to a new role, `UNCLAIMED_RESERVE`, an equity account.

### N11. Leaving, death and offsets

- `MemberExitClearance` reports for each family: an active hold, a running term, an undecided
  request, a payout under way, an open case, and a missing interim rate. Debt is reported by the
  module that lends.
- At completion, in its transaction, every account is paid its interest and refunded, and closes.
  The exit shows the day by which the pack's `deposit_refund_max_days` wants it done; a late one is
  shown as such, not refused.
- A refund whose payout fails after the member has left becomes `MEMBER_PAYABLE` and is paid again
  from there: a closed account is not reopened. `deposit_refund` holds, for each person, what was
  sent and whether it is owed again.
- For a member who died, the refund is one payout for each nominee, by their percentage, rounded
  down, the last taking the rest. A nominee is a person on the member's record and need not be a
  member, so #600 adds the recipient to `PayoutRequest`: the nominee's `relatedPartyId`, an id only,
  beside the member's. For such a payout payments asks for no standing or payout account of the
  member, pays in cash or by cheque only, keeps the id on the payout, and shows the nominee's name
  from the member's record to whoever pays it.
- `DepositOffsets` is the port by which E6 pays a loan from deposits. It copies `ShareOffsets`:
  asked after the pack's `deposit_offset_notice_days`, approved by a second person within the
  lender's transaction, with both officers on the row. BOSA first, then savings, is E6's choice to
  make.

### N12. Module, dependencies and permissions

- `deposits` depends on `accounting`, `member`, `regulatory::policy`, `shares` (for
  `DividendPayout`) and `common`, never on `payments`. Its base package holds what E6 needs
  (`DepositPositions`, `DepositHolds`, `DepositOffsets`) and the ports `iam` and `lifecycle`
  implement.
- BIAN 14.0.0 publishes **Savings Account** and **Term Deposit** (checked 2026-12-27). Both are
  adapted: BIAN has no domain for a deposit that backs loans and cannot be withdrawn.
- An id of the other family is answered as an id of another tenant is.
- The permissions are in [the deposit schema](../database/deposits-erd.md#permissions). Only the
  administrators get them (`V23`'s rule).

### N13. Every second person has a switch (ADR 0066)

| Setting `require_maker_checker_for_…` | Act | Added by |
| --- | --- | --- |
| `deposit_products` | The terms of a product | #587 |
| `deposit_accounts` | Freezing, unfreezing, reactivating, ending a term early | #588 |
| `deposit_holds` | A legal hold and its release | #590 |
| `deposit_interest` | A BOSA interest declaration or interim rate | #593 |
| `unclaimed_assets` | Paying or moving unclaimed money | #599 |
| `deposit_offsets` | Paying a loan from deposits | #600 |

Turning `deposit_offsets` off departs from SASRA 2.d, and any of them from 12.a. The setting's
description says so.

### N14. Opening balances and the import

- `deposit_opening_line` states what each account held on the opening date: member, product, amount,
  accrued interest, and for a fixed deposit its term. The batch is approved only when each family's
  lines equal its control line in each branch, and the accrued interest its payable line. The
  accrued interest is added by #592 and the term by #596, each with what uses it.
- The import (#601) checks a CSV and loads it into a **draft** batch, all or nothing. It has no
  approval of its own: the batch's second person covers it, as ADR 0064 O29 decided for shares. This
  amends the epic's "then a checker's approval". A file holds one family and at most 2,000 rows, so
  it is read in the request and not in a job, which amends the epic too; a large society sends
  several. The rules are those of the lines, and every row at fault is named.
- Pledges of a legacy loan are imported with the loan, by E6. Until then the society does not use
  exits for such members; #602 states it as a limit.

### N15. Order of locks

1. The members, in ascending id (`MemberStandings.lockForAct`).
2. The request, term, declaration or case being decided.
3. The accounts' balances, in ascending account id.
4. The holds.
5. The business date and the posting's own locks.

A case of unclaimed money (N10) is the one exception to 2: the nightly run locks the accounts it
finds before it opens their cases, so every act on a case locks the account first, then the case.

A run of N5 takes no member lock: it locks the balances of a batch in ascending id. A payment brings
the session and receipt before the product's locks (ADR 0067 M19), which keeps this order.

### N16. Personal data

A child's name and date of birth are envelopes. Reasons, signatories and a legal order's reference
are personal data: exported with the member and overwritten by erasure. Nothing of them, and no
amount, is in an audit row, a log line, a metric or a job argument.

## Keys

| Kind | Key | Added by |
| --- | --- | --- |
| Pack | `deposit_product_types_allowed` | #587 |
| Pack | `member_to_member_transfer_allowed` | #589 |
| Pack | `interest_withholding_tax_percent` | #592 |
| Pack | `savings_dormancy_months`, and the five `unclaimed_…` keys of N10 | #599 |
| Pack | `deposit_refund_max_days`, `deposit_offset_notice_days` | #600 |
| By-law, optional | `minimum_monthly_deposit` | #589 |
| By-law, optional | `deposit_interest_source`, `deposit_interest_basis`, `deposit_interest_default_route` | #593 |
| By-law, optional | `withdrawal_notice_above`, `withdrawal_notice_days` | #595 |

A pack key is a catalogue entry, its samples and a row in the regulatory schema, in the same change.
None is in any pack version until it is published. `docs/operations/publish-deposit-keys.md` (#587,
extended by each) says which value to publish, from which text, and who confirms it first.

## Sub-issues and migrations

The epic planned eight migrations and twelve tables. The points above add eight tables and three
migrations, and no sub-issue.

| Sub-issue | Migration creates |
| --- | --- |
| #587 | `deposit_product`, `deposit_product_version`, the control class, the chart templates' second version |
| #588 | `deposit_account`, `deposit_balance`, `deposit_movement`, `deposit_contribution_plan`, `deposit_account_request` |
| #590 | `deposit_hold` |
| #591 | `deposit_opening_line` (its accrued interest with #592, its term with #596) |
| #592 | `interest_accrual_run`, the entry type `ACCRUAL` |
| #593 | `rebate_declaration`, `rebate_allocation`, `rebate_payment_return`, the appropriation line `DEPOSIT_INTEREST` |
| #595 | `savings_withdrawal` |
| #596 | `deposit_term` |
| #597 | `standing_instruction`, `standing_instruction_run`, `deposit_charge_run` |
| #599 | `unclaimed_asset_case`, the Tanzanian unclaimed values |
| #600 | `deposit_refund`, `deposit_offset`, the nominee on `payout_instruction` |

#589, #594, #598, #601 and #602 have none. The first number is `V126`, since E4 ends at `V125`; each
is checked again when its branch is cut. Every migration only adds, and is safe on a
tenant in use.

## Consequences

- A withdrawal of BOSA money is impossible by any route, and a wrong mapping cannot mix the ledgers.
- A SACCO sets up more before its first deposit: receipts, the second control account, mapping sets,
  posting rules, and a pack version with the keys above.
- Posting interest for a day that is over adds a second kind of posting that waives the backdating
  permission. An ArchUnit rule keeps it to the interest services, and a closed period still refuses.
- Year-end gains a step for a society that books BOSA interest as an expense: it is declared before
  the final period closes.
- Two ways of booking are built, documented and tested, and stay so.

## Not covered

- Loans, and what being behind with contributions means for one (E6).
- Regulatory returns on deposits (E8), printed certificates and statements.
- Overdrafts, current accounts, cards and channels.
- Deposits in a foreign currency.
- Whether interest is paid from borrowings (LN 82 reg 51(3)): no figure on the platform proves it.
