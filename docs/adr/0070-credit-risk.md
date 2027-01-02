# ADR 0070: Credit risk

## Status

**Proposed** (#622, epic #621). Decisions D1-D13, workflows W1-W5 and the epic's seven open
decisions were signed off by the owner on 2026-12-17. They stand, except where a design point below
amends one and says so. The owner made the [decisions](#owner-decisions) O1-O6 on 2027-01-02.

The column-level design is [the credit risk schema](../database/credit-risk-erd.md).

Date: 2027-01-02

Builds on: ADR 0018 (atomic financial writes), ADR 0060 (regulatory packs), ADR 0061 (account roles,
openings, appropriation), ADR 0062 (members, by-laws, acknowledgements), ADR 0066 (switches), ADR
0067 (payments), ADR 0068 (deposits, holds, offsets), ADR 0069 (lending).

## Context

Lending (E6) knows what every loan owes and how late it is. It can lend only against the borrower's
own deposits, never stops counting interest as income, and sets nothing aside for a loan that will
not come back. This epic adds guarantors, property, collection, classes, provisions, write-off and
the limits over the whole book. What the law says of each is data of the market's regulatory pack.

## Decisions from the epic

| # | Decision | Amended by |
| --- | --- | --- |
| D1 | Module `creditrisk` beside `lending`; permission block `48000000-` | N1 |
| D2 | A guarantee is a lien on real money | N2, O2 |
| D3 | Release is automatic, `PRO_RATA` or `ON_PAYOFF` by product | N3 |
| D4 | The collateral register keeps history | N4 |
| D5 | Classes are computed daily from the pack, never typed | N5 |
| D6 | Interest suspension follows the class | N6, O3 |
| D7 | Prudential provisions by run, approved, only the change posted | N8 |
| D8 | IFRS 9 in parallel where the pack requires it | N8 |
| D9 | Write-off is a board decision and leaves a memorandum | N9 |
| D10 | Collections are cases; recovery from the member, then guarantors | N7, O4 |
| D11 | Insiders are an effective-dated register | N10 |
| D12 | Limits are checked at approval and daily | N10 |
| D13 | Every run is idempotent and posts through the engine | |

## Owner decisions

| # | Question | Decision |
| --- | --- | --- |
| O1 | How is the epic delivered? | Stacked pull requests, one branch for each sub-issue |
| O2 | How much may a member guarantee? | One for one against free deposits. The by-law multiple of the epic is dropped |
| O3 | Does suspended interest stay owed? | Yes: the debt goes on, and its interest is no income until it is paid |
| O4 | How do guarantors share a loss? | The by-laws choose; in proportion when they say nothing |
| O5 | Which acts need a second person? | Each has its own switch. Four are on by default: write-off, recovery from a guarantor, class exception and discharge of collateral. The others are off by default and can be turned on (N11) |
| O6 | What does a Kenyan society without approved loss rates post? | The prudential provision, with a warning |

### Assumptions the owner was told

1. Guarantors' deposits are held when the offer is accepted, as the borrower's own are, not at
   payout.
2. A guarantor cannot leave the society until released or replaced.
3. Each society states what part of a property's value counts, for each type. It is proposed and
   then approved (N11).
4. The society's own concentration limits warn the approvers. The law's limits refuse.
5. A month without a provision run closes with a warning; one with a run that waits does not close.
6. Every legal figure is a pack value that platform administrators publish.

## Market facts

Read on 2027-01-02. *Text* is the regulation itself. *Summary* is a reading tool's account, not
compared word for word: a lawyer confirms it before a pack states it.

| Fact | Source | Status |
| --- | --- | --- |
| **Tanzania.** Classes by days past due 0-30, 31-90, 91-180, 181-365, above 365; provisions 0, 10, 30, 50, 100% | GN 675 reg 40 | Text |
| Accrual is suspended once a loan is delinquent for 90 days, and accrued interest moves to suspense; restored once the loan is regular | reg 41 | Text |
| Restructured once; no better class before four consecutive full instalments on time; reported on a line of its own | reg 42 | Text |
| Written off when delinquent for more than a year, or uncollectible; then off the balance sheet and still collected | reg 43 | Text |
| A guarantor has enough of voluntary shares, savings, time deposits or other collateral, is told of the liability first, and gets a written acknowledgement of what they paid | reg 34 | Text |
| What the disclosure to a guarantor states, signed by them | reg 78 | Text |
| A register of collateral; an owner who is not the borrower authorises its use in writing; membership shares never | reg 33(3) | Text |
| Loans to employees and officers together at most 5% of total assets | reg 35(5) | Text |
| 14 days' written notice to the borrower before recovery | reg 79(2) | Text |
| Pledged savings and deposits are not used again for another guarantee; a guarantor consents; a defaulted balance can be shared among guarantors in proportion | TCDC system requirements, Savings iii, Deposits iv, Loans iv and x | Guideline |
| **Kenya, deposit-taking.** Classes by days 0, 1-30, 31-180, 181-360, above 360; allowances 1, 5, 25, 50, 100% | LN 95 regs 41, 44 | Summary |
| Interest of substandard and worse is suspended, is no income, and counts in the provision; accrued interest income is at most 30 days' earnings **of the whole portfolio** | reg 42 | Summary |
| Restructured once; a better class after six months or six instalments | reg 41 | Summary |
| Collateral is charged, insured, valued by an independent registered valuer and again every three years | reg 43 | Summary |
| **What is recovered after a write-off goes to the allowance, not to income** | reg 45 | Summary |
| Loans never on a member's shares; no guarantee beyond capacity | reg 32 | Summary |
| **Kenya, non-deposit-taking.** The same classes, also by instalments outstanding (1, 2-6, 7-12, above 12), and the same allowances and recoveries | LN 82 regs 40, 42, 43 | Summary |
| A second restructure needs the board | reg 40(6) | Summary |
| A guarantor is told in writing within a month of a default, and once a year how the loan performs | regs 32(2), 71(4) | Summary |
| Insider loans at most 10% of the gross loans; writing one off needs the Authority's approval | regs 36, 43(3) | Summary |
| **Kenya, all.** IFRS 9 in parallel with the prudential provisions, as separate reports; write-off by the board, kept in memorandum; no override of a class but an approved exception | SASRA draft guideline on ICT, 5 | Draft |

Two corrections to the epic follow. Its Kenyan "accrued capped at 30 days" is a measure of the whole
book, not of a loan, so it is shown with each provision run and not enforced on a loan. And
recoveries are income only where the pack says so (N9).

Open for the lawyer: whether a loan repaid weekly is classed by the days or by the instalments
outstanding where the two differ. The days are used.

## Design points

### N1. Module and ledger vocabulary (#623; amends D1, D13)

- `creditrisk` depends on the base packages of `lending`, `deposits` and `member`, and on
  `accounting`, `regulatory::policy`, `member::policy` and `common`. `lending` never depends on it:
  what lending needs from here it asks through ports in its own base package, as `LoanSecurity`.
- Two control classes, `LOAN_LOSS_PROVISION` and `INTEREST_IN_SUSPENSE`.
- **No new account role.** The epic's `PROVISION_EXPENSE` and `ECL_ALLOWANCE` exist as
  `IMPAIRMENT_EXPENSE` and `LOSS_ALLOWANCE` (#518), and `RECOVERY_INCOME` exists. Its
  `STATUTORY_LOAN_LOSS_RESERVE` is a designated account, as the statutory reserve is, because no
  rule may post to retained earnings (N8). `LOSS_ALLOWANCE` and `INTEREST_IN_SUSPENSE` start to
  admit their control accounts. There is one allowance account: it holds the prudential figure or
  the ECL (N8), never both.
- **The accounts come from one mapping set for the society**, the setting
  `credit_risk_mapping_set_id`, as payments has its own. A loan product's set is fixed once
  approved, and the products that live societies already approved name none of these accounts.
- Until that setting is stored, classes are computed and shown and nothing is posted. A live society
  is so never stopped by a migration.

### N2. Guarantees (#625; amends D2, W1)

- A guarantee names a loan application or a running loan, a member and an amount. It is asked for by
  staff until the offer is accepted: while the application is a draft, under review or offered.
  The member has 30 days to answer, and is asked again after that.
- **Capacity** is what the guarantor has free in member deposits and savings (`DepositPositions`),
  one for one (O2), less what they consented to and is not held yet. **Shares never count**: Kenyan
  law forbids them and ADR 0069 N11 already excludes them. It is stricter than the Tanzanian law,
  which admits voluntary shares. So no hold on shares is needed, and the epic's assumption about E3
  falls away.
- **Who may guarantee** is `GuarantorEligibility`, never the borrower or who signs for them.
- **Consent** is a `MemberAcknowledgements` request whose subject is the guarantee. Whether it was
  given is read from there when needed, so it has one source. The disclosure of reg 78 is an answer
  of the API.
- The provider of `SecurityKind.GUARANTORS` says the security is there when the consented guarantees
  cover what is asked and every guarantor still has the money.
- **The holds are placed at the acceptance of the offer**, in its transaction (assumption 1),
  deposits first, then savings, the oldest first, as `GUARANTEE_LIEN`. One lien for each account,
  its reference the guarantee's id, a colon and the account's id. An application that ends frees
  them.
- Guarantors never decide on the loan and never pay it out: `lending` asks each provider for the
  members who have an interest in an application and joins them to `LoanInterests`.
- **Substitution**: a new guarantee names the one it replaces, its guarantor consents, and an
  approval places the new holds and frees the old ones together.
- A live guarantee holds the guarantor's exit (`MemberExitClearance`).
- **First come, first served.** A request and a consent count the guarantor's other consented
  promises; the confirmation of the security and the acceptance count what is free then. So of two
  applications that lean on the same money, the one accepted first has it. At acceptance a
  guarantee nobody agreed to is cancelled.
- A top-up or a refinancing is a new loan: its guarantors need the money for both until the old one
  closes.
- Two members who guarantee each other's loans may see one of two acceptances made at the same
  moment refused by the database as a deadlock; it is asked for again.

### N3. Exposure and release (#627; settles D3)

- `LoanSecurity` gains what it needs to follow a loan: accepted, paid out, owed changed, closed,
  given up and brought back. `lending` calls every provider where it now lowers the borrower's own
  pledges (`LoanProgress`), inside the same transaction.
- Under `PRO_RATA` a guarantee is its first amount times the part of the approved principal that is
  not repaid, rounded up to the minor unit. Under `ON_PAYOFF` it stays whole. The product version
  states which; a version from before says `PRO_RATA`.
- **Every change is a `guarantee_movement`**, and the exposure is their sum.
- Undoing a repayment restores the exposure exactly. The money may be gone by then: what there is
  gets held again, and what is missing shows on the guarantee. It never stops the undoing, because a
  cheque that bounced has to be recorded (ADR 0069 N11).

### N4. Collateral (#626; settles D4)

- An item belongs to a member or to somebody who authorised its use in writing. Its description,
  registration number and owner are an envelope; its documents are in the document store.
- Valuations, charges and policies are added, never changed.
- `collateral_rule` says for each type what part of the latest valuation counts, proposed and
  approved (assumption 3). A type without a rule secures nothing.
- An item secures loans up to that part, all loans together. A valuation older than the pack's
  `collateral_revaluation_months` secures no new loan; for a running one it is an alert.
- **Discharge** needs every loan it secures closed, cancelled or written off and recovered, and an
  approval. The same holds for taking it off one loan.

### N5. Classes (#628; settles D5)

- Five classes in a fixed order: `PERFORMING`, `WATCH`, `SUBSTANDARD`, `DOUBTFUL`, `LOSS`. Tanzania
  calls the first two current and especially mentioned; the names are the frontend's.
- The pack's `loan_classification_bands` is the band table that #506 prepared: exactly five bands of
  days with their provision rate. It brings the value type `BAND_TABLE`.
- **The daily step** is a `DayLeftTask`. Such tasks do not wait for one another, so it first asks
  `lending` whether the interest of the day is posted for every loan; while it is not, the job fails
  and is tried again, and no run is recorded. For each running loan it takes the class of its days
  past due, then:
  1. a **restructured** loan keeps at least the class it had when it was restructured, until the
     borrower paid `loan_upgrade_after_instalments` in a row on time, or `loan_upgrade_after_months`
     passed without being late, whichever the pack states and comes first;
  2. an approved **exception** in force replaces the result;
  3. where `loan_class_by_borrower` is true, the default, every loan of a member takes the worst
     class of them all.
- "In a row on time" is counted from the last day the loan was late, or from the restructure.
- An exception names a class, a reason, an approver and a last day of at most 90 days later. It
  never outlives it.
- **How often a loan may be restructured** is `loan_max_restructures`; beyond it a loan is refused,
  or goes to the board where `loan_further_restructure_by_board` is true. `lending` reads both
  itself when the application is submitted and again when the change is made.
- It also goes over each loan that stopped running and still has interest in suspense (N6), once:
  its classification then ends.
- The step is one run for each day and branch. Running it again changes nothing. It works from the
  loans as they are when it runs, which is right after the date moved: a payment taken in between is
  counted a day early.

### N6. Interest in suspense (#629; settles D6, O3)

- A loan is suspended while its class is at or beyond `loan_interest_suspended_from_class`, or it is
  late by `loan_interest_suspended_after_days`, whichever comes first. Tanzania states both: its 90
  days come a day before its third class.
- **One rule:** what a suspended loan owes in interest is in suspense, all of it, and of any other
  loan nothing is. The daily step compares that with what it posted before and posts the change, one
  journal for each branch: interest income against `INTEREST_IN_SUSPENSE`.
- **Interest that a restructure adds to the principal was not paid**, so it is no income either. A
  loan that was suspended when it was restructured stays suspended until it may have a better class
  (N5). Until then what is in suspense is the interest it owes and the suspended interest that was
  added to its principal, the latter never more than the principal still owed. `lending` tells how
  much interest each restructure added. Once the loan is regular again, all of it is income.
- A loan that is cleared stops running before the step sees it. So the step goes over closed loans
  that still have something in suspense as well, and gives it back to income: it was paid. Of a
  loan that was written off or cancelled, the write-off or the cancelling took it out.
- So every case needs no posting of its own. A payment of interest lowers what is owed, and the next
  step gives that much back to income: recognition on cash. A loan that recovers gives back the
  rest. Waived interest leaves suspense with the waiver.
- `lending` goes on earning as before, held by the law's cap on a delinquent loan (ADR 0069 N7). So
  `LoanAccrualSuspension` of #612 has no caller: O3 says that the debt goes on.
- Each loan's amount is kept on its classification. Their sum for each branch is the sub-ledger that
  proves the control account.
- A payment is income from the end of its day, not from its minute.

### N7. Arrears, notices and recovery (#630, #631; settles D10, W5)

- **A case** opens once when a loan is late by the by-law `arrears_case_after_days`, 30 when nothing
  is stated, and closes by itself when nothing is late. It has an officer, and actions: a call, a
  visit, a letter, a promise with its date and amount. Notes are envelopes.
- **Messages** to guarantors go through `MemberMessaging`, when a case opens and then once a month,
  in their language, and never name the borrower's amount. The pack's
  `guarantor_default_notice_days` and `guarantor_statement_months` say by when.
- Expiring insurance and valuations are listed and counted, 30 days ahead.
- **Recovery** is asked by one person and approved by another, and waits for
  `loan_recovery_notice_days` after the written notice to the borrower.
- **The order** is fixed: the borrower's own deposits, through the offset of ADR 0069 N12; shares
  where the pack allows it; then the guarantors. Guarantors are asked only when nothing free is left
  in the borrower's deposits.
- **Among guarantors** the by-law `guarantor_recovery_order` is `PROPORTIONAL`, the default, or
  `IN_SEQUENCE` (O4), the oldest guarantee first. Nobody pays more than their exposure.
- A recovery from guarantors is one act in one transaction for all of them: each one's held deposits
  are debited and the loan repaid, by N10 of ADR 0069. It is applied once by its own id.
- **It does not go through `DepositOffsets`**, which keeps a request, a notice and a second person of
  its own, with its own switch. `deposits` gains a port that debits held money for an act which the
  calling module has already decided, frees as much of the lien and asks nobody. So the switch
  `guarantor_recoveries` alone governs a recovery from guarantors, and
  `require_maker_checker_for_deposit_offsets` alone the offset of the borrower's own deposits.
- **The guarantor's claim** is the recovery line itself: what they paid, for which borrower. They
  get a written acknowledgement (reg 34(3)).
- **A collateral sale** is recorded with its date and proceeds. The money comes in as a receipt.

### N8. Provisions and expected loss (#632, #633; amends D7, D8, W3)

- **One run for both figures.** The epic drew two runs and two approvals of one month's end. Each
  line holds the prudential figure and, where the pack's `expected_credit_loss_required` is true,
  the expected loss, so the two reports come from one set of loans and cannot disagree about it.
  This drops `ecl_run` and `ecl_line`.
- **Prudential:** the class's rate times what the loan owes, less interest in suspense, less the
  security that `provision_security_deducted` admits: deposits held for it, the borrower's and the
  guarantors', and nothing else by default.
- **Expected loss:** the rate of the loan's product and stage in the approved matrix, times the same
  amount before security. The stage is the first of these that fits: **3** for a loan of class
  `SUBSTANDARD`, `DOUBTFUL` or `LOSS`, restructured or not; **2** for one of class `WATCH`, and for
  a restructured one that has not yet earned a better class (N5); **1** for every other, a
  restructured loan that has earned it included.
- **What the ledger holds** is the expected loss where it is required and a matrix is approved, else
  the prudential figure, and the run says that the rates are missing (O6).
- **The reserve** is the prudential figure above the expected loss, never below zero, moved between
  retained earnings and the designated `LOAN_LOSS_RESERVE`. Retained earnings take no posting of a
  rule, so a new port of `accounting` does it with its own entry, as the appropriation does.
- The run is computed by the system at the end of a period's last day, or asked by a person for the
  last day that is over. A newer one supersedes one that waits. Approval posts, for each branch,
  the difference between the run's figure and **the allowance held at that moment**
  (`loan_allowance`), dated the run's day. That is what the last approved run left, with what
  write-offs added and used and what recoveries returned since; never that run's own total.
- **A run that waits keeps its period open** (`PeriodCloseCheck`). A period's end without one is a
  day-end check that only warns (assumption 5).
- `LoanProvisionProof` proves the control account from the lines of the last approved run, less what
  write-offs used and plus what recoveries returned since.

### N9. Write-off (#634; settles D9, W4)

- It is proposed by a person, or by the system once a loan is late by `loan_write_off_after_days`.
- **The board decides** with the quorum of the `BOARD` stage that every approval policy must have
  for insiders (ADR 0069 N2), on the policy of the loan's product. So no policy of its own has to be
  set up. Each member decides with their own login, once. The proposer does not while the switch is
  on; with it off they count as one of the quorum, so a board of three stays three people.
- Where `insider_write_off_needs_authority` is true, an insider's names the Authority's approval.
- The provision is first raised to the whole loss, then used: in one transaction, principal, fees
  and penalties against `LOSS_ALLOWANCE`, and the interest against suspense. `lending` does it
  through a port and the movement `WRITE_OFF`, and the loan becomes `WRITTEN_OFF`.
- **The memorandum** is what was written off less what came back. It is no account of the ledger.
  Interest does not grow on it.
- **Money that comes later** is a receipt, through an `ObligationProvider` of the new type
  `WRITTEN_OFF_LOAN`. It goes to `RECOVERY_INCOME`, or to `LOSS_ALLOWANCE` where
  `write_off_recovery_to` says so, as Kenya does. Guarantees of the loan stay and may be called on.
- A member with a memorandum balance cannot leave, and gets no new loan where the pack refuses one
  while in default.

### N10. Limits (#624, #635; settles D11, D12)

- **`loan_insider` of #606 is the register.** The epic's `insider_party` is not built, and the
  insider flag, the relatives who may not decide and the limit on one borrower already exist.
- New at approval, through a port that `lending` asks with the appraisal and again at the first
  payout: all loans of insiders against `insider_loans_max_percent_of_assets` or
  `insider_loans_max_percent_of_loans`, and a borrower together with their related parties against
  the single-borrower limit where `single_borrower_counts_related` is true. A limit of the law
  refuses and names itself, never an amount.
- Total assets come from a new read port of `accounting`, core capital from ADR 0069 N5.
- **Concentration** by sector, product and employer is the society's own, three optional by-laws in
  percent of the loans. Above one the appraisal shows a warning.
- **The daily step** judges all of them, opens one `limit_breach` for each and closes it when it is
  over. Open ones are listed, and holders of `limit_breach.view` see how many there are. There is no
  e-mail to staff: the platform has none for them yet.

### N11. Second persons (O5, ADR 0066)

Every act below is proposed and then approved, and has a switch `require_maker_checker_for_…`. While
it is on, whoever proposed does not approve.

| Switch | Default |
| --- | --- |
| `loan_write_offs`, `guarantor_recoveries`, `loan_class_exceptions`, `collateral_discharges` | On; only two people turn it off (ADR 0066) |
| `guarantee_substitutions`, `collateral_rules`, `loan_provisions`, `loss_rates` | Off; on only for a stored `true`, as period close (ADR 0048) |

- The steps and permissions stay the same with a switch off: the proposer approves only if they hold
  the approval permission, and that is audited `HIGH`. So no table has a CHECK that the two differ;
  `self_approved` says when they do not.
- Once a society turned on one of the second row, turning it off again takes two people, as for any
  other.
- This amends the epic's rule of a checker on every money mover.
- **One rule has no switch, because it is not about a second person:** whoever has an interest in a
  loan (its borrower, who signs for them, a relative in the insider register, a guarantor) never
  approves a recovery, an exception, a discharge, a substitution or a write-off of it. ADR 0069 N4
  holds the same for the loan itself.

Everything that waits joins one list, `/api/v1/credit-risk/approvals`.

### N12. Order of locks

Members in ascending id, the borrower's and the guarantors' together; then the application or
request; loans in ascending id; guarantees and collateral in ascending id; deposit accounts by their
port; the business date and the posting's own. `lending` therefore asks the providers who the
guarantors are before it locks the borrower.

### N13. Opening and import (#636)

- `credit_risk_opening_line` states what each opened loan had: its class, interest in suspense,
  provision, whether it was restructured and how far it is to an upgrade; and written-off loans with
  their memorandum. The opening batch is approved only when the lines equal its two new control
  lines. A CSV is checked and loaded, all or nothing, under the batch's own second person.
- Guarantees and collateral are two more CSVs, loaded after the batch is posted, because they hold
  deposits that the batch opens. A guarantee loaded this way names its signed form and is approved,
  under the switch of a substitution.
- It needs a table, so a migration the epic did not count.

### N14. Personal data

Collateral details and collection notes are envelopes. Reasons are overwritten by erasure. A member
who guarantees, or owes a memorandum balance, cannot be erased, because they cannot leave. No name,
reason or amount is in an audit row, a log line, a metric or a job argument.

## Keys

| Kind | Key | Tanzania | Kenya | Added by |
| --- | --- | --- | --- | --- |
| Pack | `loan_classification_bands` | 0, 31, 91, 181, 366 at 0, 10, 30, 50, 100% | 0, 1, 31, 181, 361 at 1, 5, 25, 50, 100% | #628 |
| Pack | `loan_class_by_borrower` | `true` | `true` | #628 |
| Pack | `loan_max_restructures` | 1 | 1 | #628 |
| Pack | `loan_further_restructure_by_board` | `false` | non-deposit-taking `true` | #628 |
| Pack | `loan_upgrade_after_instalments` | 4 | 6 | #628 |
| Pack | `loan_upgrade_after_months` | none | 6 | #628 |
| Pack | `loan_interest_suspended_from_class` | `SUBSTANDARD` | `SUBSTANDARD` | #629 |
| Pack | `loan_interest_suspended_after_days` | 90 | none | #629 |
| Pack | `collateral_revaluation_months` | none | 36 | #626 |
| Pack | `loan_recovery_notice_days` | 14 | to be confirmed | #631 |
| Pack | `guarantor_default_notice_days` | none | 30 | #630 |
| Pack | `guarantor_statement_months` | none | 12 | #630 |
| Pack | `provision_security_deducted` | `DEPOSITS` | `DEPOSITS` | #632 |
| Pack | `expected_credit_loss_required` | `false` | `true` | #633 |
| Pack | `loan_write_off_after_days` | 365 | none | #634 |
| Pack | `write_off_recovery_to` | `INCOME` | `ALLOWANCE` | #634 |
| Pack | `insider_write_off_needs_authority` | `false` | non-deposit-taking `true` | #634 |
| Pack | `insider_loans_max_percent_of_assets` | 5 | none | #624 |
| Pack | `insider_loans_max_percent_of_loans` | none | non-deposit-taking 10 | #624 |
| Pack | `single_borrower_counts_related` | to be confirmed | to be confirmed | #624 |
| By-law, optional | `arrears_case_after_days` | | | #630 |
| By-law, optional | `guarantor_recovery_order` | | | #631 |
| By-law, optional | `loan_concentration_sector_percent`, `loan_concentration_product_percent`, `loan_concentration_employer_percent` | | | #635 |
| Setting | `credit_risk_mapping_set_id` | | | #623 |

The values are what the sources above say, for who publishes them to check; no migration publishes
one. `docs/operations/publish-credit-risk-keys.md` (#628, extended by each) says how. Without
`loan_classification_bands` no loan is classed, and nothing after it runs.

## Sub-issues and migrations

Twelve migrations instead of ten. Each only adds, or widens a CHECK, and is safe on a tenant in use.

| Order | Sub-issue | Migration |
| --- | --- | --- |
| 1 | #623 | The control classes and the first permissions |
| 2 | #625 | Guarantees; the release rule of a product version |
| 3 | #627 | None |
| 4 | #626 | Collateral |
| 5 | #628 | Classes, exceptions and runs; the value type `BAND_TABLE` |
| 6 | #629 | None: its column comes with #628 |
| 7 | #624 | Limit breaches |
| 8 | #635 | None |
| 9 | #630 | Cases, actions and messages |
| 10 | #631 | Recoveries |
| 11 | #632 | Provision runs |
| 12 | #633 | The matrix, the designation of the reserve |
| 13 | #634 | Write-offs; the status and movement of `lending` |
| 14 | #636 | Opening lines |
| 15 | #637 | None |

The epic said that no table of E6 changes. Three do, each by a column or a CHECK: the release rule
on `loan_product_version`, the status of `loan_account` and the type of `loan_movement`.

The first number is `V149`; each is checked again when its branch is cut.

## Consequences

- A society can lend against guarantors, which Kenyan law in effect asks for.
- Nothing posts until a society stores its mapping set and its market's pack has the bands.
- A provision is one approval a month, in both markets.
- Income follows cash for a bad loan, with a day's delay.
- A guarantee ties up real money, so a society whose members guarantee several times their deposits
  today will approve fewer loans (O2).

## Not covered

- Credit bureaus and returns (E8), legal recovery, and turning a guarantor's claim into a loan.
- PD, LGD and EAD models.
- Telling the Authority: the platform shows what has to be reported.
