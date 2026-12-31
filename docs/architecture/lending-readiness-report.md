# Lending readiness report (#619)

The gate of epic #603 (E6): loans from the product to the last repayment. It re-reads
[ADR 0069](../adr/0069-lending.md) and [the lending schema](../database/lending-erd.md) against the
built migrations and code, says for each completion criterion what the evidence proves and where it
stops, and lists what credit risk (E6B) and digital loans (#911) can rely on. It mirrors
[the deposits readiness report](deposits-readiness-report.md).

## Decision

**GO for product work**, since 2026-12-31. E6 is built and matches its design, and both conditions
hold:

1. The stack is merged, and the quality gate passed on the files `main` held then
   ([criterion 9](#9-qualitygate-passes-on-main)).
2. The owner signed the epic off on 2026-12-31, with the limits below.

**It is not a go-live approval.** The go-live conditions are listed below and stay open.

| Verified at | |
| --- | --- |
| Date | 2026-12-31 |
| Migrations | `V138` to `V148`; #607, #613, #616 and this report add none |
| Base | `main` at `55ceec20`, which has #604 to #619 |
| Owner sign-off | 2026-12-31 |

## How it was verified

- **Schema:** the columns of the 21 tables in the migrations were compared with
  [the lending schema](../database/lending-erd.md) by a script. Each is in its table's section, in a
  shorthand the document defines, or in the section of the issue that added it.
- **Criteria:** the tests named below were read, and each pull request's gate ran them. "Tested"
  means that a test asserts it, not that this report ran it by hand.
- **Load:** [the loan repayment peak test](../development/loan-repayment-peak-test.md)
  repaid 5,000 loans, twice the average month, in 3 min 3 s, each once and to the cent.

## Verification matrix

### 1. Two products with different routes, interest, charges and mapping sets run side by side

| Item | Evidence |
| --- | --- |
| In force together | `LoanProductApiIntegrationTests`, "two products with their own terms, charges and accounts are in force together" |
| No code asks which product a loan has | `ProductCodeRuleTests` |
| Every interest method | `LoanScheduleTests`, "whatever the terms, the lines add up to the principal and the interest"; one test for each of flat, annuity, equal principal and bullet |
| Changed terms touch no running loan | "the next version supersedes the approved one, whose terms stay" |

**Status: MET.**

### 2. The amount and the applicant decide who approves

| Item | Evidence |
| --- | --- |
| Committee above the first band, board above the second | `LoanDecisionApiIntegrationTests`, "a large loan needs the officer, the committee and the board, in that order" |
| An insider's loan always reaches the board | `LoanPolicyRulesTests`, "a policy that decides every amount and sends insiders to the board is one"; `LoanApplicationApiIntegrationTests`, "the policy decides who looks at a loan by its amount and by who asks" |
| Quorums | `LoanDecisionsTests`, "a stage passes with its quorum, and a return comes before everything" |

**Status: MET.** **Limit:** the platform knows an insider from the register and from the applicant's
own declaration. It cannot find one that neither names.

### 3. Who may not approve is refused

| Item | Evidence |
| --- | --- |
| Above their limit, or without one | `LoanDecisionApiIntegrationTests`, "an approver decides only up to their own limit, and somebody without one never" |
| The applicant, the captor, the appraiser, a relative | "nobody who took part or has an interest decides at any stage" |
| Whoever approved last does not pay out | `LoanPayoutApiIntegrationTests`, "whoever approved it last or has an interest in it does not pay it out" |

**Status: MET, but for guarantors**, who come with E6B. No setting switches any of this off (O2).

### 4. A payout posts the product's charges and reaches savings, a bank or a phone

| Item | Evidence |
| --- | --- |
| Charges nobody can change | `LoanPayoutApiIntegrationTests`, "nobody changes the charges when they pay a loan out" |
| Each way out | "a loan goes into the member's savings at once"; "there is a cheque and mobile money, and no cash" |
| A payout that comes back | `LoanPayoutReturnsIntegrationTests`, "a payout that never arrived is taken off once, and the loan can be paid out again" |
| All or nothing | "a payout and its undoing are there together or not at all" |

**Status: MET.**

### 5. A repayment follows the product's order, and clearing a loan leaves nothing

| Item | Evidence |
| --- | --- |
| The order | `LoanObligationsIntegrationTests`, "a payment is applied once, in the product's order" |
| Exactly nothing left | "paying the clearance quote closes the loan with nothing owed" |
| Early repayment | "an early repayment shortens the loan, and undoing it brings the old schedule back" |
| By an employer | `LoanCheckoffApiIntegrationTests`, "an employer's payment repays the instalment that the list asked for" |
| From deposits or shares | `LoanOffsetApiIntegrationTests` |

**Status: MET.**

### 6. Interest is earned daily, and the ledger agrees with the loans

| Item | Evidence |
| --- | --- |
| Each day once | `LoanInterestIntegrationTests`, "each day is posted once in whole cents, and days the date jumped over too" |
| Principal and interest agree with their control accounts | `LoanReconciliationIntegrationTests`, "postings agree with every proof, undone or not, and the query returns nothing" |
| A difference is found where it is | "a movement that says another principal is a break of the principal alone"; "interest that no posting explains is a break of the interest alone" |
| Fees and penalties | "fees that the ledger did not get are found by the module's own proof" |
| How late a loan is | `LoanDuesTests`, "days past due match the hand-computed cases" |
| It can be suspended | "a loan that was stopped earns nothing until it is resumed" |

**Status: MET.** Nothing suspends interest yet: E6B does, through `LoanAccrualSuspension`.

### 7. A top-up is a new loan, and a new schedule keeps the history

| Item | Evidence |
| --- | --- |
| A new number, and the old loan cleared | `LoanChangeApiIntegrationTests`, "a top-up is a new loan that clears the old one and gives the member the rest" |
| Every schedule stays readable | "a reschedule keeps the loan and every schedule stays readable" |
| Arrears move into the principal | "a restructure adds the arrears to the principal and the loan is late no more" |

**Status: MET.** How often a loan may be restructured is E6B's limit; the history it needs is kept.

### 8. Loans of the old books come in and agree with the ledger

| Item | Evidence |
| --- | --- |
| Totals equal the control lines | `LoanOpeningImportIntegrationTests`, "an approved file opens its loans, and its totals are the batch's lines"; `LoanOpeningIntegrationTests`, "the lines of the batch must be what its loans come to" |
| All or nothing | "a file at fault loads nothing and names every row" |
| They go on like any other | "an opened loan earns and is repaid like any other" |

**Status: MET.** The batch's second person approves the figures; a file has no approval of its own.

### 9. `qualityGate` passes on `main`

**Status: MET.** CI runs the gate on branches, never on `main` itself. The last pull request of the
stack (#932) passed it at `54c9f0fd`, and `main` at `55ceec20`, its merge, has the same tree
(`5a75cfdd`), so the gate ran on exactly the files that `main` held then. It was not run again there.

#934 to #946 were merged into the branch of #932, so `main` holds the work of #609 to #619 in the one
commit of #932.

## Who is kept apart

| Act | Who may not do it | Can a tenant switch it off? |
| --- | --- | --- |
| Decide at any stage of a loan | The captor, the submitter, whoever decided before in the round, the applicant, those who sign for them and their relatives in the register | No |
| Pay a loan out | Whoever approved it last, the applicant, those who sign for them and their relatives | No |
| Approve a waiver | An interested person | No |
| Approve a waiver, an insider entry, a policy, a product's terms or a core capital figure | Its proposer | Yes, each by its own switch (ADR 0066) |
| Approve an offset | Its proposer | Yes, with the switch of deposits or shares: it is no decision to lend |
| Undo a payout or a repayment | Whoever posted it | No |

A refusal at a stage and a refused self-approval are recorded `DENIED`.

## What later epics rely on

- **Credit risk (E6B)** implements `LoanSecurity` for guarantors and collateral, stops interest through
  `LoanAccrualSuspension`, and reads how late a loan is from `LoanPositions`. A product that asks for
  security nobody can confirm yet is refused with a reason.
- **Digital loans (#911)** use the origin of an application, the acceptance methods of a product and the
  offer with its digest. `LoanApplicationStateChange` checks no permission, so a member's own act can use
  it.
- **Returns (E8)** find a source for each column of the loan listing (ADR 0069, "The loan listing").

## Known limits

- **Security:** only a member's own deposits secure a loan. Where the law wants every loan secured, a
  society can lend only against deposits until E6B adds guarantors.
- **Small societies:** a loan needs three different people (O2).
- **Dormancy:** paying a loan does not yet count as activity of a member, because deposits and shares
  do not report theirs either. A society that sets `dormancy_months` is not affected until one does.
- **Fees:** a processing fee is income on the day of the payout (O7). An auditor who applies the effective
  interest method of IFRS 9 would spread it.
- **Offsets and waivers** are not undone once approved.
- **Late interest at the day's end** warns and does not stop the day.
- **Messages:** the Kiswahili text has not been read by a fluent reader. A new schedule sends none.
- **SMS** has no provider yet (#800), so messages reach members by e-mail only.
- **Check-off** repays one loan after another, because receipt numbers have no gaps.

## Decided by the owner

O1 to O7 of ADR 0069, on 2026-12-30.

## Go-live conditions

1. The conditions of [the accounting report](accounting-readiness-report.md#e1-go-live-conditions), of
   [the payments report](payments-readiness-report.md) and of
   [the deposits report](deposits-readiness-report.md#go-live-conditions) hold.
2. A lawyer confirms the Kenyan clauses, which were read in a summary only, and the Tanzanian ones
   against later amendments. Then a platform pair publishes the loan keys of each market in use
   ([`publish-loan-keys.md`](../operations/publish-loan-keys.md)).
3. The society's auditor accepts that a processing fee is income at once (O7).
4. The society is set up in the order of [the runbook](../operations/lending-setup.md), with the old
   loans in its opening batch.
5. The peak test is run at the society's own volume on hardware like its own.
