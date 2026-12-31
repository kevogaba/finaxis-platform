# ADR 0069: Lending

## Status

**Proposed** (2026-12-30, #604, epic #603). It is accepted when the owner merges it. Decisions
D1-D14, the approval model, workflows W1-W5 and the epic's seven open decisions (option A each) were
signed off by the owner on 2026-12-17. They are recorded here unchanged, except where a design point
below amends one and says so. The [owner decisions](#owner-decisions) O1-O7 were made on 2026-12-30.

It is built by #605 to #619. The column-level design is [the lending
schema](../database/lending-erd.md), which every E6 migration implements.

Date: 2026-12-30

Builds on: ADR 0018 (atomic financial writes), ADR 0030 (gated reads, mutation implies view),
ADR 0057 (derived posting legs), ADR 0060 (regulatory packs, authority limits), ADR 0061 (account
roles, openings), ADR 0062 (member register and by-laws), ADR 0064 (shares, whose write path this
copies), ADR 0066 (a switch for every maker-checker decision), ADR 0067 (payments), ADR 0068
(deposits).

## Context

Lending is what a SACCO exists for and where it loses money. The rules differ from one society to
the next and from one product to the next: who approves, how interest runs, what is charged, in what
order a repayment is applied. E6 keeps all of that as data on the product and the policy, and keeps
one engine. Credit risk (guarantors, collateral, classification, provisioning, write-off, exposure
limits over the whole book) is the next epic, E6B, which fills two ports that this one declares.

## Decisions from the epic

| # | Decision | Amended by |
| --- | --- | --- |
| D1 | Module `lending`; the product version decides route, terms, charges, mapping set and approval policy. No code branches on a product code. | |
| D2 | An approved product version never changes. A loan keeps its version for life. | |
| D3 | Routes are data inside a fixed state machine, and stage types are a closed set. | N4 |
| D4 | Approval policies are separate, versioned and shared. `loan.approve` also checks the authority limit. | N2 |
| D5 | Separation of duties is enforced, never configured. | O2, O3, N3 |
| D6 | Appraisal rules are data with a fixed vocabulary, and the result is kept. | N5 |
| D7 | Interest methods are a closed set, computed by one pure engine. | N6 |
| D8 | Charges are computed, never typed. | N8 |
| D9 | Every movement is a posting by account role, in one transaction with the loan's balance. | N9 |
| D10 | A repayment follows the product's order. | N10 |
| D11 | Interest accrues daily and can be suspended. | N7 |
| D12 | A top-up is a new loan; a restructure keeps the history. | N13 |
| D13 | Security is a port. | N11 |
| D14 | Module `lending`, BIAN Consumer Loan and Loan (adapted), permission block `47000000-`. | |

The seven open decisions, all option A: everything by configuration; a stage says whether one
rejection ends it; a lower amount picks the remaining stages again and a higher one returns the
application to appraisal; a policy may let a stage override a failed rule, with a reason; an early
repayment shortens the term or lowers the instalment, as the product says; core capital is an
attested figure until E8 works it out; whoever approved last never pays the loan out.

## Owner decisions

Decided by the owner on 2026-12-30.

| # | Question | Decision |
| --- | --- | --- |
| O1 | How is E6 delivered? | Stacked pull requests, one branch for each sub-issue. |
| O2 | May a society switch off the rule of the different person for a loan? | **No**, for the decisions on a loan and its payout. The set-up around them (products, policies, the insider register, core capital, waivers) has the usual switches (N14). It keeps D5 and departs from ADR 0066 for loan decisions only. |
| O3 | How does the platform know an insider? | A register of insiders with their staff login, each entry approved by a second person, and the applicant's own declaration on each application (N3). |
| O4 | Does interest keep growing on what a late member still owes? | Each product chooses: on the actual balance, or as scheduled (N7). |
| O5 | What proves that a member accepted the offer? | The signed agreement, uploaded. A code by SMS may be added later. |
| O6 | May staff pay a loan from the member's deposits or shares? | Yes, in this epic, asked and approved by two people (N12). Recovery without asking is E6B's. |
| O7 | When is a processing fee income? | At once, when the loan is paid out. It is not spread over the term. |

O7 is simple and usual for a society of this kind. An auditor who applies the effective interest
method of IFRS 9 would spread a fee that is part of the yield, so the readiness gate (#619) lists it
for the society's auditor.

### Assumptions the owner was told

They stand until the owner says otherwise.

1. Where a stage asks for a personal limit, a person with none set is **refused**. Elsewhere (ADR
   0060 Q11) an act without a limit proceeds.
2. A society switches to receipts (`payments_through_receipts`) before its first loan product is
   approved, as for deposits.
3. Money above what is due goes where the by-laws send it. It repays a loan early only when the
   member asks for that.
4. The Kenyan limit on interest of a delinquent loan is built now, as a pack value.
5. The Tanzanian rules (a term of five years at most, no new loan while in default, no charge for
   repaying early) are pack values, not code.
6. In Kenya only loans backed in full by the member's own deposits can go live before E6B adds
   guarantors.

## Market facts

What was read for this record on 2026-12-30. **A figure becomes a pack value only when a platform
pair publishes it with its citation, and no code states one.** The status says how each was read:

- *Text*: the regulation itself, from the copy named.
- *Summary*: a reading tool's account of a copy of the regulation, not compared word for word. It is
  read against the text before it is published.
- *Draft*: a proposed guideline, not yet law.

| Fact | Source | Status |
| --- | --- | --- |
| **Tanzania.** The standard form states name, date of birth or registration, residence or place of business, occupation, purpose, economic sector, amount, collateral offered, marital status, dependants, employer, income, expenses and assets and other loans, with consent to share credit information | GN 675 of 2019 reg 29 | Text |
| The credit committee approves every loan, and only one that is partly or fully secured | reg 30 | Text |
| What the agreement states, signed by both | reg 31 | Text (N4) |
| The reasons for a refusal are given within 7 days | reg 32 | Text |
| One borrower: 10% of core capital when secured by voluntary shares, savings, time deposits or goods, else 5% | reg 33 | Text |
| Membership shares are not collateral | reg 33(3)(d) | Text |
| A loan to a board or committee member or their related party needs the majority of the board, without the applicant; one to an employee needs the credit committee; none on better terms; employees and officers together at most 5% of assets | reg 35 | Text |
| Early repayment on any business day without a penalty, and without interest for the time left | reg 37 | Text |
| Delinquent when an instalment is missed or short, or 30 days after a one-off repayment was due | reg 39(1) | Text |
| No other loan while one is in default | reg 39(3) | Text |
| Accrual stops at 90 days, and what was accrued goes to suspense | reg 41 | Text |
| Restructured once; a better class only after four instalments on time | reg 42 | Text |
| A term of at most five years | reg 28(2)(q) | Text |
| 14 days' written notice before recovery | reg 79 | Text |
| Affordability by the one-third rule; three months of membership; the approved amount told within 7 days; schedules on the reducing balance | TCDC system requirements, Loans i to ix | Draft |
| **Kenya, deposit-taking.** Early repayment without interest for the whole term | LN 95 of 2010 reg 28(3) | Summary |
| Interest on a delinquent loan is at most what was owed when it became delinquent | LN 95 reg 31 | Summary |
| Loans are fully secured, never on shares | LN 95 reg 32 | Summary |
| A new loan product needs the Authority's approval | LN 95 reg 34 | Summary |
| One borrower: 10% of core capital, all their loans together | LN 95 reg 35(5) | Summary |
| Insiders: the board approves, on no better terms, and the Authority is told within 14 days | LN 95 reg 36 | Summary |
| The reasons for a refusal within 14 days | LN 95 reg 38 | Summary |
| **Kenya, non-deposit-taking.** The same rules on delinquent interest, security, one borrower and product approval | LN 82 of 2020 regs 31, 32, 34 | Summary |
| Insiders at most 10% of the loan book, reported monthly | LN 82 reg 36 | Summary |
| 60 days' notice of a changed term | LN 82 reg 28(6) | Summary |
| Restructured again only with the board's approval | LN 82 reg 40(6) | Summary |
| No self-approval, no override of a charge at payout, approval limits and their trail, the fields of the loan listing | SASRA draft guideline on ICT, 4 and 12, Appendix 2 | Draft |

A lawyer confirms the Kenyan readings before a pack version states them. That is a go-live condition
of #619.

## Design points

### N1. Products (#605)

- A product has a code, a name and a currency, and never changes. Its **version** carries everything
  else, is proposed whole, approved by a second person and dated, as a deposit product's (ADR 0068).
- **The version names a policy, not one version of it.** It holds the id of one version of the
  policy; an application takes the version of that same policy in force on the day it is submitted.
  So a society changes who approves without re-approving its products.
- What the service checks, at proposal and again at approval:
  - receipts are on; the policy has a version in force on the start date;
  - every event the terms can cause is mapped (N9), with principal and accrued interest on their
    control accounts;
  - the term is within the pack's `loan_max_term_months`;
  - a version with a charge for early repayment is refused where `loan_prepayment_charge_allowed` is
    false;
  - the security asked for satisfies `loan_security_rule` (N11);
  - every rule is at least as strict as the by-law of the same kind (N5);
  - where the pack's `loan_product_needs_authority` is true, the version states the Authority's
    approval reference.
- Those pack keys, and `delinquent_interest_capped` (N7), must be published for a product to be
  approved. A missing one refuses with `regulatory.parameter_missing`, as for shares and deposits.
- `ProductCodeRuleTests` forbids a comparison with a product code anywhere in `lending`.

### N2. Approval policies (#606)

- A policy is a list of **stages**. Each has a sequence number, a type, a band of amounts, flags, a
  permission, a scope (`BRANCH` or `TENANT`), a quorum, a rejection rule, whether the personal limit
  counts, and whether it may override a failed appraisal rule.
- **A stage applies** when the amount is in its band and it has no flags, or the application has at
  least one of them. A band is above its lower end and up to its upper end, which may be open. The
  flags are `INSIDER`, `TOP_UP`, `RESTRUCTURE`, `OVER_MULTIPLE` and `NEW_MEMBER`.
- Stages with one sequence number are alternatives by amount: their bands follow on from each other
  without a gap or an overlap. What applies runs in sequence order.
- **The amount judged is the loan's principal**, with the charges that are added to it.
- What no policy can do, checked when it is proposed and approved:
  - leave an amount without a deciding stage (`APPROVAL`, `COMMITTEE` or `BOARD`);
  - leave out a `BOARD` stage with the flag `INSIDER` for every amount. It is stricter than the
    Tanzanian rule for an employee, and is what the epic promises;
  - leave out a `COMMITTEE` stage for some amount where the pack's `loan_committee_required` says
    so;
  - name a permission other than the one that belongs to its type;
  - turn off any rule of N3.
- `OVER_MULTIPLE` and overriding are for the society's own rules. A limit of the law is never
  overridden (N5).
- `AuthorityOperationClass` gains `LOAN_APPROVE` and, with #614, `LOAN_WAIVE`. Neither needs a
  migration.
- A route shows which stages an amount and flags would ask for, before the policy is approved.

### N3. Who may not decide (O2, O3; settles D5)

- **The insider register** (`loan_insider`) holds each board member, committee member, manager,
  employee and related party of one who is a member of the society: the member, the capacity, whose
  relative they are, and the staff login where they have one. An entry and its end are each asked by
  one person and approved by another.
- An application is an insider's when the member has a current entry **or** the applicant says so.
  A declaration without an entry adds the flag all the same and is shown to who keeps the register.
- **Refused at every stage**, with an audit row `DENIED`, whatever the tenant's settings:
  1. the applicant: whoever's login the register links to the applicant, or to somebody who signs
     for a joint, group or company member;
  2. whoever captured, submitted or appraised the application;
  3. a related party of an insider applicant, both ways;
  4. a guarantor (E6B answers, through `LoanSecurity`);
  5. anyone who already decided on this application in this round, at an earlier stage or in the
     same one. After a return the next round is judged afresh, by the same people if need be;
  6. and at payout, whoever made the last approval.
- **The limit of this.** Nothing on the platform links a staff login to a member but this register.
  A staff member who borrows and is in no entry is not recognised as the applicant. Each decision
  therefore records the decider's own statement that they are neither the applicant nor related, and
  the readiness gate asks each society to enter its staff before its first loan.

### N4. Applications and the route (#608; settles D3)

- The states are the epic's. The **route is worked out once at submission** from the product's
  stages and the policy's, in the order the product lists the types, and stored as one row for each
  stage. A return puts the application back in `DRAFT`; the next submission makes a new round, and
  the rows and decisions of the earlier one stay.
- The pack's `loan_application_required_fields` lists what must be filled in, by name. What the
  member's record already holds (name, birth, residence, employer) is read from there and not typed
  again. Marital status, dependants, income, expenses, assets and other loans are one encrypted
  envelope, shown only with `loan_finances.view`. Consent to share credit information is part of the
  submission.
- **Amounts.** A stage may approve less than was asked, with a reason: the appraisal runs again and
  the stages still ahead are picked again. A committee or a board that the lower amount asks for
  and that has not looked at the loan is never left out. To approve more, the application is
  returned, its captor states the higher amount, and it is submitted as a new round.
- **No personal limit is no authority** (#608). At an `APPROVAL` stage a person approves up to their
  own `LOAN_APPROVE` limit, and one with none approves nothing. This is stricter than the ledger,
  where nobody is held to a limit until one is set.
- **Quorum.** A stage passes when enough different people approved. Under `ANY_REJECTS` one
  rejection ends the application; under `MAJORITY` more rejections than the quorum can bear do.
  Committee and board members each decide with their own login, and the meeting's minute may be
  attached.
- **The offer** is made when the last stage passes: amount, terms, charges, the whole schedule as if
  paid out that day, the effective yearly rate with every charge, the total payable, the penalty and
  the security. That is what GN 675 reg 31 asks for. It is an answer of the API, not a file: #528
  renders files. It lapses after the product's `offer_days`.
- A withdrawal is possible until the offer is accepted, so an offer the member turns down is
  withdrawn (#608). As built (#613): an accepted loan of which nothing was paid out can be given up
  too, or its deposits would stay pledged for good.
- **Acceptance** (O5) uploads the agreement the member signed, with who signed for a member that is
  not a person, judged by their mandate. The deposits are pledged in the same transaction (N11).
- The pack's `loan_decision_days` gives each submitted application a date by which the member must
  hear. Those past it are listed, and the member is told of the decision and, on a refusal, its
  reason in a closed list of words that a message may carry. As built (#617): the words are kept in
  `LoanRefusalWords`, in English and Kiswahili, and what an approver typed is never sent. A member
  also hears that the application was received and that the loan was paid out, that an instalment
  falls due within three days, once, and that a loan is late, at once and then once a month. A new
  schedule for a running loan pays nothing out, so nothing is said of it.
- **Room for digital loans.** Epic #911 lets members apply and accept by themselves. So an
  application records its origin (`STAFF` is the only one now), a product version lists the ways of
  accepting it admits (`SIGNED_AGREEMENT` is the only one now), and the application keeps the whole
  offer and its digest, with which way it was accepted, when, and on what evidence. A new origin or
  way is then a value with its own checks. The payout asks whether the offer was accepted, never for
  a document, and the state changes sit in one component that the services with the permission check
  call. Whether a stage may ever be decided without a person is
  that epic's question; here people decide every stage.
- An application is refused at submission while the member's standing holds `SUSPENDED`, `EXITING`,
  `KYC_EXPIRED` or `SIGNATORIES_INSUFFICIENT`.

### N5. Appraisal (#608, #616; settles D6)

| Rule | Fails when | Limit from |
| --- | --- | --- |
| `DEPOSIT_MULTIPLE` | All the member's loans, this one included, are above so many times their BOSA deposits. Savings never count | Product, by-law `loan_deposit_multiple` |
| `NET_PAY` | After every instalment and deduction, less than this share of pay is left | Product, by-law `loan_minimum_net_pay_percent` |
| `TENURE` | Fewer months since admission | Product, by-law `loan_minimum_membership_months` |
| `SHARES` | Less share capital | Product, by-law `loan_minimum_share_capital` |
| `EXISTING_LOANS` | More running loans of this product | Product |
| `SINGLE_BORROWER` | All the member's loans are above a share of core capital | Pack, always applied |
| `IN_DEFAULT` | A loan of the member is in arrears | Pack `loan_refused_while_in_default`, always applied where true |

- A product may be stricter than the by-law, never looser, and need not repeat it: the by-law
  applies by itself.
- The pack states two shares of core capital, `single_borrower_secured_percent` and
  `single_borrower_other_percent`. The first counts when the loan is backed in full by deposits (or,
  with E6B, by other accepted security).
- **The last two rules are never overridden.** The others are, by a stage that may, with a reason: it
  names every rule that fails and that nobody approved against yet, so nothing is passed over
  unseen (#608).
- An appraisal needs by-laws in force: without them the platform cannot tell what the society
  itself decided (#608).
- The facts come through the port `EligibilityFacts`. The result, with the facts it used and the
  version of the by-laws and the pack, is stored on the application and shown to every approver. The
  rules run again when the amount changes, and the last two once more at payout.
- **Core capital** is `CoreCapitalSource`: the latest approved figure whose date is not after the
  business date. One person states it, another approves it. With none, no application passes
  appraisal (`lending.core_capital_missing`). E8 replaces the source and not its callers.

### N6. Schedules (#607; settles D7)

- One pure function takes the principal, the rate, the method, the number and frequency of
  instalments, the dates, the grace, the day count and the rounding, and gives the lines. The
  calculator, the offer, the payout and every later schedule use it.
- `FLAT`: interest on the original principal for the whole term, in equal parts. `REDUCING_ANNUITY`:
  equal instalments. `REDUCING_EQUAL_PRINCIPAL`: equal principal. `BULLET`: interest each instalment
  and the principal with the last; a term of one instalment is a single payment.
- **The interest of a period is the rate times the period's part of a year** by the product's day
  count: `ACTUAL_365`, `ACTUAL_360`, `ACTUAL_ACTUAL` or `THIRTY_360`. The equal instalment is worked
  out from those very parts, so months of 28 and 31 days still give equal instalments.
- **Rounding** (amended by #607). Interest is rounded once for each period, to the currency's minor
  unit. The equal instalment of `FLAT` and `REDUCING_ANNUITY`, and the equal part of the principal
  of `REDUCING_EQUAL_PRINCIPAL`, are a multiple of the product's rounding step (such as one
  shilling), and the last line takes the rest. The lines always add up to the principal and the
  interest exactly. Rounding the interest itself to the step would have made it differ from the
  interest that each day earns (N7).
- An amount too small for so many instalments of so coarse a step has no schedule, and is refused.
- **What a loan costs a year** is the yearly rate at which everything the member pays, on its days,
  is worth what they got on the first: interest and every charge but the one for clearing it early.
- **Grace.** In principal grace only interest is due. In interest grace nothing is due: the interest
  is earned, not added to the principal, and is due with the first instalment after it.
- Due dates are the day of the month of the payout, or the product's fixed `due_day`, which suits
  check-off; a month that is too short uses its last day. The first is at least the product's
  `first_instalment_days` after the payout. A due date on a holiday is not moved.

### N7. Daily interest (#612; O4; amends D11 and W4)

- It is a `DayLeftTask`, as savings interest is (ADR 0068 N5): it runs after the business date has
  moved, once for each calendar day left behind, and posts with the entry type `ACCRUAL` on the day
  it belongs to. A fiscal period waits for its last day (`PeriodCloseCheck`). This replaces W4's
  "after E4's gate".
- **One journal for each day, product version and branch**, in whole minor units, with what is left
  carried to the next day. D11 said one for each tenant and day; a version names its accounts, which
  the next version may change, and a loan keeps its version and its branch.
- **Interest runs from the day of the payout to the day before a repayment.**
- **A run's day is what its loans gained that day**, so the days of a version and branch add up to
  what its loans hold, whatever a loan's own rounding does. `loan_balance.accrued_ahead` is what an
  act worked out before the run reached those days; the first run after it takes it in, and it is
  never posted twice. An undone payout gives back what it had earned: the next days then post
  nothing until their loans have made up for it.
- `late_interest` on the product version (O4):

| | `ACTUAL_BALANCE` | `AS_SCHEDULED` |
| --- | --- | --- |
| A day earns | On the principal really outstanding that day | What the schedule says the period earns, in equal parts |
| A member who pays late | Owes more interest | Owes the same interest, and the penalties |
| After the last due date | Goes on, up to the pack's limit | Stops |
| `FLAT` | Not possible | Always |

- **Earned is not due.** A schedule line holds both: `interest_earned`, what its period earns, and
  `interest_due`, what the member then pays. They differ in interest grace, where a period earns and
  nothing is due, and at the first instalment after it, where the earlier periods' interest is due
  too. Both add up to the same over the schedule.
- What a loan has earned in a period is always worked out **whole, from the start of the period**
  and rounded once, never by adding up rounded days. So a member who pays on time owes exactly the
  schedule, to the cent.
- **A payment does not wait for the run.** Before it changes a loan, any act first brings that one
  loan up to yesterday with the same function, and charges what fell due up to today. The run finds
  both done, and still counts the interest in the day's journal.
- **The limit on a delinquent loan.** Where the pack's `delinquent_interest_capped` is true, the
  loan keeps what was owed on the day it became delinquent (`loan_delinquent_after_days` after an
  unpaid due date). Interest and penalties earned since then never exceed that amount.
- **The suspension hook** is the port `LoanAccrualSuspension`: E6B stops and resumes a loan's
  interest from a date. A stopped loan earns nothing in the books. What becomes of interest already
  accrued, and whether the member still owes the rest, are E6B's rules.
- Resuming starts a new day: what a stopped loan would have earned is never earned later.
- Once the days that are over are posted, the same task charges the fees that fall due on the new
  business date and the penalties (N8), and records what is due and the days past due (N10). A
  batch of loans is one journal for each charge, a movement for each loan, so the write path of N9
  holds for them too and the run itself is about interest alone.

### N8. Charges and penalties (settles D8)

| Timing | When it is charged | How it is paid |
| --- | --- | --- |
| `DEDUCTED` | At payout | Held back from what the member gets |
| `CAPITALISED` | At payout | Added to the principal |
| `PERIODIC` | With each instalment | As part of the instalment |
| `AT_PAYOFF` | When the loan is cleared before its last due date | With the clearance |

- A charge is an amount or a share of the principal, with an optional least and most. It is either
  the society's income (`FEES`) or money owed to an insurer (`INSURANCE_PAYABLE`, a new account
  role). There is one income account for the fees of a product.
- With tranches, a `DEDUCTED` or `CAPITALISED` charge is taken from the first.
- **Income at once** (O7): a charge at payout is income on that day.
- **A penalty** is an amount or a share of the overdue instalment, or of its principal, charged once
  an instalment is so many days late, and again each month while it is, if the product says so. It
  has an optional most for each instalment. There is no penalty by the day: it would post for every
  late loan every night and is hard to explain to a member.
  As built (#614): the share is of what is late of the instalment that day, rounded half to even.
  Whoever locks a loan charges what fell due first, so a payment never misses a penalty of the days
  before it. The most for an instalment counts waived penalties too, or a waiver would only be
  charged again. On a loan that the law caps (N7), a penalty takes no more than the law leaves.
- **A waiver** (#614) of a penalty, a fee or interest is asked and approved, up to the approver's
  `LOAN_WAIVE` limit. Insurance is not waived: it is not the society's money. Nobody can change a
  charge at payout. As built: an approver without a limit approves nothing, and nobody approves a
  waiver for a loan they have an interest in (N2), whatever the switch says. What the member paid
  counts towards the insurance first. Interest is waived in whole minor units. How much there is to
  waive is checked when asked and again when approved; a waiver that leaves nothing owed closes the
  loan. An approved waiver is not undone: the society would charge again.

### N9. The write path (#609; settles D9)

`LoanMovementService` is the one writer of `loan_movement` and `loan_balance`, on the pattern of the
shares gate: `MANDATORY`, inside the posting transaction, the movement and the journal together, and
a repeat of a source reference replays. A loan is kept in the branch its application was made in,
and every posting of it is there.

| Event | Debit | Credit |
| --- | --- | --- |
| `LOAN_PAID_OUT` | `PRINCIPAL` | `PAYOUTS_CLEARING` |
| `LOAN_PAID_TO_SAVINGS` | `PRINCIPAL` | `MEMBER_PAYABLE` |
| `LOAN_CHARGE_FROM_LOAN` | `PRINCIPAL` | `FEES` |
| `LOAN_INSURANCE_FROM_LOAN` | `PRINCIPAL` | `INSURANCE_PAYABLE` |
| `LOAN_INTEREST_ACCRUED` | `INTEREST_RECEIVABLE` | `INTEREST_INCOME` |
| `LOAN_CHARGE_DUE` | `FEES_RECEIVABLE` | `FEES` |
| `LOAN_INSURANCE_DUE` | `FEES_RECEIVABLE` | `INSURANCE_PAYABLE` |
| `LOAN_PENALTY` | `FEES_RECEIVABLE` | `PENALTY_INCOME` |
| `LOAN_REPAID` | `CLEARING` | `PRINCIPAL`, `INTEREST_RECEIVABLE`, `FEES_RECEIVABLE` |
| `LOAN_REFINANCED` | `PRINCIPAL` of the new loan | `MEMBER_PAYABLE` |
| `LOAN_REPAID_BY_LOAN` | `MEMBER_PAYABLE` | As `LOAN_REPAID` |
| `LOAN_ARREARS_CAPITALISED` | `PRINCIPAL` | `INTEREST_RECEIVABLE`, `FEES_RECEIVABLE` |
| `LOAN_INTEREST_WAIVED` | `INTEREST_INCOME` | `INTEREST_RECEIVABLE` |
| `LOAN_FEE_WAIVED` | `FEES` | `FEES_RECEIVABLE` |
| `LOAN_PENALTY_WAIVED` | `PENALTY_INCOME` | `FEES_RECEIVABLE` |

- **A repayment is one journal**, because payments names one for each part of a receipt, though it
  may pay no fee or no principal. Accounting refuses a line of zero. #609 therefore lets a caller
  state a fact as zero, and the legs of that fact then give no line, as ADR 0057's rounding leg does
  when there is nothing to round. A posting left with one side is refused as before.
- An offset (N12) posts through the deposit's or share product's mapping set. Its three accounts
  must be the loan's own, or it is refused.
- The run posts many loans' interest, fees or penalties in one journal. Each fee and penalty is
  still a movement of its loan, naming that journal.
- **Proofs.** For each branch the loans' principal equals `LOAN_PRINCIPAL`, and their accrued
  interest equals `ACCRUED_INTEREST_RECEIVABLE` but for what the runs carry. `ModuleLedgerProof`
  proves the fees receivable.
- `lending` declares `JournalReversalOwner`: no accountant reverses its journals alone.

### N10. What is due, and repayment (#611, #614; settles D10)

- **One formula.** What is due on a day is all that the running schedule asked for up to that day,
  less all that was settled of principal and interest under it, and never more than what would clear
  the loan. Settled is repaid, or waived: a waiver of interest settles the oldest interest that was
  asked for, so it is no longer in arrears, and is no cash and no principal. After the last due date
  it is all that is left. Charges and penalties that are due are added. So a member who pays an
  instalment a few days early is not asked for a few cents again, and one who paid late owes the
  extra interest at the end and not as arrears each month.
- **Days past due** run from the due date of the oldest instalment that what was settled does not
  cover.
- **The order** is the product's, by default penalties, fees, interest, principal. Interest means
  all that is earned up to the day. Principal takes first what the schedule asked for, and what is
  left of the money goes to interest and then to principal.
- **Obligations.** `lending` is the `ObligationProvider` of the type `LOAN`, one obligation for each
  loan, named by its id. `due` is the above, and `accepts` is the clearance. `expected`, which
  check-off asks for, is the same formula on the last day of the month: what is due already is in it
  once, and what was paid early is not asked for again. Repayments come only from there and from
  N12.
- **Early repayment.** Money a person states for the loan above the next instalment makes a new
  schedule from that day: with fewer instalments (`REDUCE_TERM`) or lower ones
  (`REDUCE_INSTALMENT`). Less than that only counts towards the next instalment. As built (#611):
  "the next instalment" is everything the schedule asks for up to the next due date or the end of
  the month, whichever is later, because check-off sends the whole month's money at once. With one
  instalment left there is no new schedule to make. `loan_movement.made_schedule_version` names
  what the payment made.
- **Clearance** is the principal, the interest up to yesterday, the charges due and an `AT_PAYOFF`
  charge. Interest for the time left is never asked, for a flat loan either. Paying it closes the
  loan with nothing left and frees the pledges. As built (#611): the charge is asked only while at
  least two instalments are still to come, once for each code, and comes with any payment of all
  that is owed, also when that money does not cover the charge itself. Interest is cleared at the
  currency's minor unit, and what rounding leaves is taken off the accrued interest. `accepts` is
  never less than `expected`, or check-off could not send the last instalment.
- **Undoing** a repayment gives back exactly its parts. It is refused once a later schedule exists.
  As built (#613): it is never refused because the deposits cannot be pledged again, for a cheque
  that bounced has to be recorded either way. What there still is of them is pledged again.

### N11. Security (#613; settles D13)

- A product version says which kinds of security it asks for, `DEPOSITS`, `GUARANTORS` or
  `COLLATERAL`, and how much of the principal each covers. The pack's `loan_security_rule` is
  `NONE`, `PARTIAL` or `FULL`.
- The port `LoanSecurity` answers for one kind whether an application's requirement is met, and if
  not why, in codes. `lending` provides `DEPOSITS`. With no provider for `GUARANTORS` or
  `COLLATERAL` the stage waits (`lending.security_provider_missing`), so such a product can be
  prepared and not used.
- **Shares are never security**, in either market.
- Pledges use `DepositHolds`: BOSA accounts first, then savings, oldest first, placed at acceptance
  in one call and kept for the loan. A pledge's reference is used once in the tenant, so each
  account has its own: the application's id, a colon and the account's id. Each repayment lowers
  them to the cover of what is still owed, the last placed first. They are freed when the loan
  closes.
- As built (#613): the cover is worked out from the approved principal less what was repaid, so a
  loan paid out in parts stays covered for the parts to come, and it is rounded up. The security is
  asked for at the stage and again at acceptance, where `lending.security_not_met` names what is
  missing. `GET /api/v1/loan-applications/{id}/security` tells where each kind stands, without an
  amount. Deposits pledged for a loan may pay that very loan (N12). An accepted loan of which
  nothing was paid out can be given up (N4), which frees the deposits. Nothing more is pledged of a
  member who is leaving, and what is pledged stays.
  An offset takes the free money of its account first and frees no more of the pledge than it
  needs. The cover of what is still owed is then made up from the member's other deposits, as far
  as they reach.

### N12. Paying a loan from deposits or shares (#611; O6)

Staff ask and approve through `DepositOffsets` and `ShareOffsets`, which keep the request, the
notice the pack asks for and both officers. `lending` says how the amount divides, by N10's order,
and moves the loan in the same transaction. The switches of those ports apply (ADR 0064, ADR 0068):
an offset is not a decision to lend, so O2 does not cover it.

As built (#611): `loan.offset` is needed at the loan's branch, beside the code of the account that
pays, both to ask and to approve. The account has to be the borrower's own. The parts are worked out
when it is approved, on what is owed then. Rejecting and withdrawing stay with the module that keeps
the request. An approved offset is not undone.

### N13. Payout and changes to a loan (#610, #615; settles W2, W5, D12)

- A payout goes to a savings account, a bank, a mobile wallet or by cheque. **There is no cash
  payout**, and staff cannot turn one that waits into cash: each `PayoutSource` says how its payouts
  may be paid. To savings it passes `MEMBER_PAYABLE` through a new port of `deposits`,
  `SavingsCredits`, which refuses an account it is not mapped to, as a dividend's does.
- **A payout that never arrives** is undone once: the disbursement and the interest since are taken
  back, the loan becomes `CANCELLED` if nothing else was paid out, and the application is `ACCEPTED`
  again. If the member has repaid something meanwhile, the return is refused until that is undone.
  As built (#610): it is refused while it would take off more than is owed, so a part whose earlier
  parts still cover what was repaid does come back. The same people may then pay again. Taking the
  interest back is #612's, which makes that interest.
- **Tranches.** Each is paid out by its own act, and makes a new schedule for the instalments left.
  As built (#610): the first payout works the appraisal out again, and only the limits of the law
  can refuse it then; a later one needs the member in good standing and nothing overdue on the
  loan. The charges are worked out on the approved amount and taken once, by the first payout that
  stands.
- **A top-up or refinancing** is a new application that names the old loan. At payout the old loan
  is cleared from the new one first, in one transaction, through `MEMBER_PAYABLE`; the member gets
  the rest.
- **A reschedule or restructure** is an application too, so that the same stages and rules of N3
  decide it, with the flag `RESTRUCTURE`. It pays nothing out: when it is applied, by somebody who
  did not approve it last, the loan gets a new schedule. A restructure may add the arrears to the
  principal. The epic drew it as an act on the loan with stages of its own, which would have needed
  a second route engine.
- As built (#615): an application states its `kind` and, unless `NEW`, `changes_loan_id`, once, and
  is made in the branch of that loan. One loan has one open application about it.
  - `TOP_UP` is of the loan's own product and `REFINANCE` of any whose terms in force allow it
    (`top_up_allowed`). Both get a loan number of their own, are paid out at once and never below
    what clears the old loan that day, its charge for clearing it early included. When all of it
    goes there, nothing is sent to the member. The deposits pledged for the old loan back the new
    one. If the payout never arrives, the old loan runs again with its schedule and its pledges.
  - `RESCHEDULE` and `RESTRUCTURE` keep the loan, its number, its terms and its rate, and are carried
    out by `POST /loan-applications/{id}/new-schedule` under `loan.disburse`. The amount decided is
    a ceiling: approvers cannot lower it, and the change is refused when more is owed by then. A
    restructuring always adds the interest that is due, the fees and the penalties to the principal;
    a rescheduling leaves the fees and penalties owed as they are, and spreads what was earned with
    the first new instalment. There is no grace again, and no more security is asked for.
  - The appraisal leaves the old loan out, but being late on it still counts against a new loan.
- Every schedule stays. The loan shows how often it was changed; what that means for its class and
  how often it is allowed are E6B's.

### N14. Switches (O2, ADR 0066)

| Setting `require_maker_checker_for_…` | Act | Added by |
| --- | --- | --- |
| `loan_products` | The terms of a product | #605 |
| `loan_policies` | An approval policy | #606 |
| `loan_insiders` | An entry of the insider register or its end | #606 |
| `core_capital` | The core capital figure | #606 |
| `loan_waivers` | A waiver | #614 |

A decision at a stage, a payout, and applying a reschedule have none. Turning any of the others off
departs from SASRA's draft 12.a, and the setting says so.

### N15. Other ports

- `MemberExitClearance`: a running loan or an open application holds the exit. A loan is repaid
  first, from the member's deposits or shares if need be, so completing an exit settles nothing.
- `MemberIndebtedness` of `shares`: whoever has a running loan.
- `GuarantorCheck` of `member`: a member with a loan in arrears may not guarantee.
- `MemberActivity` is **not** implemented yet (#616). No product reports activity so far, so no
  member becomes dormant. If loans reported alone, every member who only saves or holds shares would
  count as inactive and become `DORMANT`. The deposits, shares and lending providers have to come
  together.
- `DayEndChecks` (`loan_interest_posted`): interest that is behind warns and does not stop the day.
- `DeductionVariances` is shown with a loan (`GET /api/v1/loans/{loan_id}/deductions`), so that
  staff see an employer's stopped deduction. Its amounts are the member's, not one loan's.
- For E6B the base package holds `LoanSecurity`, `LoanAccrualSuspension` and `LoanPositions` (what
  is owed and the days past due since #614; how often a decision gave it another schedule since #615).

`lending` depends on `accounting`, `member`, `regulatory::policy`, `shares`, `deposits` and
`common`, never on `payments`. BIAN 14.0.0 publishes **Consumer Loan** and **Loan** (checked
2026-12-30). Both are adapted: BIAN has no domain for a loan backed by a member's own deposits.

### N16. Order of locks

1. The members, in ascending id (`MemberStandings.lockForAct`).
2. The application, waiver or other request being decided.
3. The loans' balances, in ascending loan id.
4. The deposit and share accounts and their holds, by their own ports.
5. The business date and the posting's own locks.

The run of N7 takes no member lock: it locks the balances of a batch in ascending id. Whoever
stops or resumes a loan's interest holds that loan's balance too, so neither overtakes the other.

### N17. Opening loans and the import (#618)

- `loan_opening_line` states what each loan was on the opening date: member, product, number,
  principal, accrued interest, charges due, the instalments left, the next due date, the oldest
  unpaid one and what is pledged. The batch is approved only when the lines equal the control lines
  of each branch.
- The import checks a CSV and loads it into a draft batch, all or nothing, 2,000 rows at a time. It
  has no approval of its own: the batch's second person covers it, as for shares and deposits. This
  amends the issue's "then a checker's approval".
- An opened loan has no application. Its schedule starts with one line for what was overdue, due on
  the day the oldest unpaid instalment was, so that N10 finds the arrears and their age by its one
  formula. The rest is worked out by N6 from the principal that was not overdue, and its pledges are
  placed when the batch is posted, after the deposits it opens.
- As built (#618): the old books count up to and with the opening date, and Finaxis from the next
  day. The loan keeps its own rate and number and is in its member's home branch. The interest that
  is accrued and not overdue is asked with the first instalment that is left, and a flat loan's
  interest stays on what was lent. All that is overdue has the age of the oldest unpaid instalment.
  The charges and penalties are on no control account, so the approval itself compares them with the
  batch's lines on the products' accounts. The penalties count towards the most for the instalment
  that asks for all that was overdue, and the approval asks for the accounts of the loan's interest
  even where its product earns none.
- Reversing the batch frees the pledges and cancels the loans; it is refused once anything happened
  to one of them. Their numbers may then be used again.
- A loan's statement (`LoanStatements`, accounting's contract) is of its principal. Interest is
  posted in one line for many loans, so there is none of it, and a cancelled loan has none at all.

### N18. Personal data

The finances of an applicant are an envelope. Purposes, reasons, statements and documents are
personal data: exported with the member and removed by erasure once no loan is running. No name,
reason or amount is in an audit row, a log line, a metric or a job argument.

## Keys

| Kind | Key | Added by |
| --- | --- | --- |
| Pack | `loan_max_term_months`, `loan_prepayment_charge_allowed`, `loan_security_rule`, `loan_product_needs_authority`, `delinquent_interest_capped`, `loan_delinquent_after_days` | #605 |
| Pack | `loan_committee_required` | #606 |
| Pack | `loan_application_required_fields`, `loan_decision_days`, `loan_refused_while_in_default`, `single_borrower_secured_percent`, `single_borrower_other_percent` | #608 |
| By-law, optional | `loan_deposit_multiple`, `loan_minimum_net_pay_percent`, `loan_minimum_membership_months`, `loan_minimum_share_capital` | #605 |

A pack key is a catalogue entry, its samples and a row in the regulatory schema, in the same change.
None is in any pack version until it is published. `docs/operations/publish-loan-keys.md` (#606,
extended by each) says which value to publish, from which text, and who confirms it first.

## The loan listing (SASRA draft, Appendix 2)

E8 makes the file. Every column has a source from the start.

| Column of the listing | Source |
| --- | --- |
| Member, branch, loan number, product, currency | `loan_account`, `loan_product` |
| Employer | The member's current employment |
| Loan officer | `loan_application.captured_by` |
| Purpose, economic sector | `loan_application` |
| Amount, payout date, maturity | `loan_account` |
| Repayment type: straight line, fixed instalment, bullet | From `interest_method` |
| Rate, number and frequency of instalments, first and last due date | `loan_product_version`, `loan_schedule_line` |
| Outstanding principal and interest, amount in arrears, days late, since when | `loan_balance` |
| Restructured, and how often | `loan_restructure` |
| Cash collateral | The pledges, through `DepositPositions` |
| Guarantors, class, provision | E6B |

## Sub-issues and migrations

The epic planned eight migrations and sixteen tables. The points above add five tables (the insider
register, core capital, an application's documents and its transition log, the opening lines) and
three migrations (the column of #611, the messages of #617, the lines of #618), and no sub-issue.

| Sub-issue | Migration creates |
| --- | --- |
| #605 | `loan_product`, `loan_product_version`, `loan_charge` |
| #606 | `approval_policy`, `approval_policy_stage`, `loan_insider`, `core_capital_figure`, the stage permissions |
| #608 | `loan_application`, `loan_application_stage`, `loan_decision`, `loan_document`, `loan_application_transition_log` |
| #609 | `loan_account`, `loan_schedule_line`, `loan_balance`, `loan_movement` |
| #610 | `loan_disbursement` |
| #611 | `loan_movement.made_schedule_version`, `loan.offset` |
| #612 | `loan_accrual_run` |
| #614 | `loan_adjustment` |
| #615 | `loan_restructure`, the kinds of application that change a loan |
| #617 | Default messages |
| #618 | `loan_opening_line` |

#605 refers to the policy, so **#606 is built before #605**. #607, #613, #616 and #619 have no
migration. The first number is `V138`; each is checked again when its branch is cut. Every
migration only adds, and is safe on a tenant in use.

## Consequences

- Two products with different routes, rates and accounts need no code.
- A society sets up a good deal before its first loan: receipts, a policy, the insider register,
  core capital, mapping sets, posting rules, authority limits for its approvers and a pack version
  with the keys above. #619 writes the order down.
- A very small society with fewer than three officers cannot lend on the platform: one captures, one
  approves and another pays out. That is the owner's decision O2.
- Interest is posted for a day that is over, by a second module, under the rule that keeps that to
  the interest services.
- What is due is worked out from the schedule and what was repaid, so there is one definition for
  the member, the teller, check-off and the arrears list.

## Not covered

- Guarantors, collateral, classification, provisioning, IFRS 9, write-off, recovery without asking,
  limits on insiders and concentration over the book, and restructuring limits (E6B).
- Applications and acceptance by members themselves, and mobile loans (epic #911; N4 leaves
  room).
- Loan returns and listings as files (E8), and the rendered agreement (#528).
- Loans in a foreign currency, revolving credit, rates that follow an index, and moving a due date
  off a holiday.
- Telling the Authority of an insider's loan: the platform shows them, the society reports.
