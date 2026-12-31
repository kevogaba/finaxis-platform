# Setting up lending (runbook)

What a society does before its first loan (E6, [ADR 0069](../adr/0069-lending.md)). Nothing is
seeded: until a step is done, the acts that need it are refused with a code that names it. The order
below avoids going back.

## 1. What comes first

- The society takes payments through receipts: `payments_through_receipts` is on
  ([setting up payments](payments-setup.md)). A loan product is not proposed without it.
- A platform pair published the loan keys of the market ([how](publish-loan-keys.md)).
- By-laws are in force. Four of them are about loans, each optional: `loan_deposit_multiple`,
  `loan_minimum_net_pay_percent`, `loan_minimum_membership_months` and
  `loan_minimum_share_capital`.

## 2. The chart

| Account | How it is marked | Role in a mapping set |
| --- | --- | --- |
| Loans to members | Control account `LOAN_PRINCIPAL` | `PRINCIPAL` |
| Interest that loans earned | Control account `ACCRUED_INTEREST_RECEIVABLE` | `INTEREST_RECEIVABLE` |
| Charges and penalties that are due | An ordinary asset, used for nothing else | `FEES_RECEIVABLE` |
| Interest, charges and penalties earned | Ordinary income | `INTEREST_INCOME`, `FEES`, `PENALTY_INCOME` |
| Owed to an insurer | An ordinary liability | `INSURANCE_PAYABLE` |
| Money owed to members | An ordinary liability | `MEMBER_PAYABLE` |
| Receipts and payouts clearing | As for payments | `CLEARING`, `PAYOUTS_CLEARING` |

A product may have accounts of its own for income. All products share the two control accounts.

## 3. Mapping sets and posting rules

- One approved mapping set for each product, or one for several that share their accounts.
- One approved rule for each event a product's terms can post (`LoanPostingEvent`; ADR N9 lists
  them). A proposal of terms names a rule that is missing.
- Where a member's savings pay a loan or receive one, the savings product's own set maps
  `MEMBER_PAYABLE` or `CLEARING` to the same accounts as the loan's.

## 4. People

Only the administrators hold the loan permissions
([the list](../database/lending-erd.md#permissions)). Compose roles for loan officers, approvers, the
committee, the board and whoever pays out.

- **At least three people take part in every loan**: one captures it, another approves it, a third
  pays it out. No setting changes that (O2).
- **Set authority limits before the first application**: `LOAN_APPROVE` for whoever approves alone and
  `LOAN_WAIVE` for whoever approves waivers. Unlike elsewhere, a person without one approves nothing.
- Give `loan_finances.view` only to those who appraise: it opens what an applicant earns.

## 5. The set-up of lending

Each is proposed by one person and approved by another, unless its switch is off.

1. **Core capital** (`POST /api/v1/tenant/core-capital-figures`): an appraisal compares the loans of
   one member with it. State a new figure when the accounts change it.
2. **The insider register** (`POST /api/v1/loan-insiders`): board and committee members, officers,
   staff and the members related to them, each with their staff login if they have one. Without the
   login the platform cannot keep a person from deciding on their own loan.
3. **An approval policy** (`POST /api/v1/tenant/loan-approval-policies`): which stages decide on which
   amounts. `GET .../{id}/route?amount&flags` shows the stages of a loan before the policy is used.
4. **The products** (`POST /api/v1/tenant/loan-products`, then its `/versions`).
   `GET /api/v1/tenant/loan-product-versions/{id}/quote` works out a loan under terms that still wait.

## 6. Loans that already run

Bring them in with the opening balances ([the runbook](opening-loans.md)), before any other journal.

## 7. Each day

- The end of a day earns the interest of every loan, charges what fell due and the penalties of what is
  late, and lets offers lapse. A readiness check warns while the interest of a day is not posted.
- `GET /api/v1/loan-applications?overdue=true` lists the applications that are past the day the law
  wants a decision.
- `GET /api/v1/loans?late=true` lists the loans that are late.
- Each month, build the employers' deduction lists after the end of the day, so that they ask for
  every charge.
