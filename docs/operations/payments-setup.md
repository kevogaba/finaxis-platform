# Setting up payments (runbook)

What a society does before its first receipt, payout or teller day (E4,
[ADR 0067](../adr/0067-payments-teller-and-check-off.md)). Nothing is seeded: until a step is done,
the acts that need it are refused with a code that names it. The order below avoids going back.

## 1. The chart

| Account | How it is marked | Needed for |
| --- | --- | --- |
| One for each bank account and mobile-money float | An ordinary asset; no two settlement accounts share one | All money outside the tills |
| Receipts clearing | Designation `RECEIPTS_CLEARING` | Every receipt |
| Payouts clearing | Designation `PAYOUTS_CLEARING` | Every payout |
| Cash over and short | Designation `CASH_OVER_SHORT` | Differences of a till |
| Cash in tills and vault | Control account `TELLER_CASH` | Tills |
| Suspense | Control account `SUSPENSE` | Money nobody recognises |
| Money owed to members | An ordinary liability | Held money, dividends |
| Money in transit | An ordinary asset | Transfers between vault, banks and floats |
| Between branches | Designation `INTER_BRANCH` | A society with more than one branch |

## 2. Mapping sets and posting rules

- One approved mapping set for each bank account or float: its `SETTLEMENT` is that account.
- One for the tills and holdings, whose id goes into the setting `payments_mapping_set_id`.
- One approved rule for each event of the ADR's M2 table that the society uses. Each has one debit
  and one credit leg by role.
- `CLEARING`, `PAYOUTS_CLEARING` and `CASH_OVER_SHORT` of every set must be the designated accounts.

## 3. Settings, by-laws and pack values

- `cash_denominations` ([tenant settings](tenant-settings.md)).
- Optional by-laws: `payment_allocation_priority`, `excess_money_route`, `cheque_bounce_fee`.
  Without them money pays fees, loans, shares, then deposits; the rest is held; a bounced cheque
  costs nothing.
- A platform pair publishes `reconciliation_resolve_days` and `reconciliation_escalate_days` for the
  market. Without them suspense and exceptions have no last day, and never stop the end of day for
  being old.

## 4. People

Only the administrators hold the payment permissions
([the list](../database/payments-erd.md#permissions)). Compose roles for tellers, supervisors,
reconcilers and approvers.

- **Set authority limits before the first teller day** (`CASH_TRANSFER`, `TELLER_RECEIPT`,
  `TELLER_PAYOUT`). A person without any limit is not limited.
- Who records money for another branch needs `journal.post_inter_branch`.
- Who records or imports money may not settle its exceptions, so a society needs at least two people
  here, and three where the same two also approve.

## 5. Accounts, layouts and tills

1. File profiles: one for each statement, payout file and employer list
   (`POST /api/v1/tenant/payment-file-profiles`).
2. Settlement accounts, approved by a second person.
3. A vault and its tills, each with a limit. Bring in the cash the society already has with the
   opening batch ([opening the cash in the tills](opening-till-cash.md)).

## 6. The cut-over

Turn `payments_through_receipts` on last. **It cannot be turned off.** It is refused until the
entrance fee and each share product clear in receipts clearing
([tenant settings](tenant-settings.md)). Afterwards nobody records a share payment directly, and an
entrance fee comes out of money held for the applicant.

## Every day

1. Tellers open, transact, count and close; the vault closes last.
2. A statement of each bank account and float is imported and its exceptions are settled.
3. The business day ends. While something is open it is refused, and the readiness list says what
   ([business date](business-date.md)).
