# Payments readiness report (#584)

The gate of epic #566 (E4): settlement accounts, receipts, payouts, tills, statements, suspense,
cheques, check-off and the end-of-day gate. It re-reads
[ADR 0067](../adr/0067-payments-teller-and-check-off.md) and
[the payments schema](../database/payments-erd.md) against the built migrations and code, and says
for each completion criterion what the evidence proves and where it stops. It mirrors
[the shares readiness report](shares-readiness-report.md).

## Decision

**Not decided yet.** The owner decides once the stack is merged and the gate has passed on
`main`. The peak test has passed. A GO is for product work (E5 and E6), **not a go-live
approval**: the go-live conditions are listed below and open.

## Verification matrix

### 1. Cash, bank, mobile-money, cheque and check-off receipts allocate by priority, all or nothing

| Item | Evidence |
| --- | --- |
| The order and the excess | `AllocationRulesTests`, `AllocationPlannerTests`; `ReceiptApiIntegrationTests`, "money pays what is owed in the usual order and the rest is held" |
| Bank and mobile money | `ReceiptApiIntegrationTests`, "a stated split is applied as it is, and one that does not fit is refused whole" |
| Cash | `TellerApiIntegrationTests`, "cash pays what is owed, fills the till and is printed on a slip" |
| Cheques | `ChequeApiIntegrationTests`, "a cheque pays nothing until the bank has its money" |
| Check-off | `CheckoffRemittanceApiIntegrationTests`, "each difference is told apart, and the receipts add up to the payment" |
| All or nothing | `ReceiptEffectsIntegrationTests`, `TellerEffectsIntegrationTests`, `ChequeEffectsIntegrationTests`, `CheckoffEffectsIntegrationTests`, through `FinancialTransactionAtomicityFixture` |
| Real products | `SharesThroughReceiptsIntegrationTests`, `AdmissionFromHeldMoneyIntegrationTests` |

**Status: MET WITH LIMITS.** Check-off credits each member in a transaction of their own, so an
employer's payment is not one transaction; a repeat credits only who is left. Loans and deposits
have no provider until E5 and E6.

### 2. A statement line for a captured receipt credits nothing twice

| Item | Evidence |
| --- | --- |
| The same money | `StatementMatchingIntegrationTests`, "a line that shows a recorded receipt never takes the money again" |
| The same file, or two that overlap | `StatementImportApiIntegrationTests`, "what two files repeat is kept once, two equal payments of one file both" |
| The same reference | `ReceiptApiIntegrationTests`, "a reference is recorded once, and other facts under it are refused" |

**Status: MET.** **Limit:** references are compared exactly, apart from spaces and leading zeros.

### 3. Unidentified money waits in suspense, ages, escalates and is settled independently

| Item | Evidence |
| --- | --- |
| In and out of suspense | `SuspenseApiIntegrationTests`, `SuspenseProofContractTests` |
| Ageing and escalation | `SuspenseApiIntegrationTests`, "what waits past its last day is brought to management once" |
| Independence | `ReconciliationApiIntegrationTests`, "whoever had a part in the money may not settle it, and the refusal is recorded" |

**Status: MET WITH CONDITION.** The days are pack values that no version holds yet, so nothing has a
last day until they are published.

### 4. A teller day opens, transacts within limits, balances by denomination and closes

| Item | Evidence |
| --- | --- |
| The day | `TillApiIntegrationTests`, "a day is counted and closed, and a till that does not match waits"; `CashCountingTests` |
| Limits | `TellerApprovalApiIntegrationTests`; `TellerApiIntegrationTests`, "a till above its limit takes no more until cash has left it" |
| Differences | `TillVarianceApiIntegrationTests`, "the holder never approves their own difference while the switch is on" |

**Status: MET WITH LIMIT.** A person for whom no authority limit is set is not limited (ADR 0060
Q11).

### 5. Tills and vault reconcile to `TELLER_CASH`, and clearing nets to zero

| Item | Evidence |
| --- | --- |
| Tills | `TellerCashProofContractTests`, `TillOpeningIntegrationTests`; [`teller-cash.sql`](../operations/sql/teller-cash.sql) |
| Clearing | `PaymentsClearingProofIntegrationTests`, which also plants each kind of break |
| Cash in transit | `TreasuryTransferApiIntegrationTests`, "money on its way that no transfer explains is found, by the sweep and the operator" |

**Status: MET.** The daily proof sweep runs all three. Clearing holds what is still waiting, such as
a sent payout: the proof is that open items explain the balance.

### 6. Payouts leave by till, file or cheque and are confirmed by statement

| Item | Evidence |
| --- | --- |
| Bank and mobile-money files | `PayoutApiIntegrationTests`, "a batch goes from what is owed to one file and to settled"; `PayoutFileWriterTests` |
| Till | `TellerApiIntegrationTests`, "an approved payout is paid once and is over" |
| Cheque | `IssuedChequeApiIntegrationTests`, "the bank's statement confirms the cheque it shows" |
| Statement | `StatementMatchingIntegrationTests`, "a payout is confirmed by the line that shows it, and a charge is an exception"; `SharesThroughReceiptsIntegrationTests`, "a dividend paid in a bulk file is confirmed by the bank's statement" |

**Status: MET WITH LIMIT.** The file layouts were built without a sample from a bank or a provider.
Cash paid by mistake is not undone.

### 7. A check-off cycle runs from schedule to member, with differences followed up

| Item | Evidence |
| --- | --- |
| Schedule | `CheckoffCycleApiIntegrationTests` |
| Remittance and differences | `CheckoffRemittanceApiIntegrationTests`, "a payment that is short waits for a second person, who sees who stays unpaid" |
| Twice the average volume | `CheckoffPeakTest`; [the recorded result](../development/checkoff-peak-test.md) |

**Status: MET WITH CONDITION.** 5,000 members, twice an assumed average of 2,500, were credited in
4 min 22 s on a small shared machine. No society's own volume is known yet, so go-live condition 5
stays.

### 8. The day does not end while a till, the vault or a channel is open, unless overridden

| Item | Evidence |
| --- | --- |
| The refusal | `DayEndApiIntegrationTests`, "an open till stops close of business and a move of the date" |
| The override | "an override lets the day end, but not by whoever authorised it"; "an override covers only the checks that failed when it was asked" |

**Status: MET.** The second person is a tenant's switch, on by default.

### 9. `./gradlew qualityGate` passes on `main`

| Item | Evidence |
| --- | --- |
| The gate | To be recorded once the stack is merged |

**Status: OPEN.**

## Known limits

- A bounced-cheque fee that is unpaid does not keep a member from leaving.
- A cheque the bank takes back after it cleared is undone as a receipt, by a second person.
- A deposit equal to a transfer under way waits for that transfer.
- A member's money for a loan in another branch waits in suspense when whoever imported the
  statement may not post between branches.
- No bank, mobile-money provider or payroll system is connected: people move the files.

## Waived by the owner

- Share refunds: shares are never refunded (ADR 0064 S1).
- A mandatory second person: each is a tenant's switch (M18). The settings that depart from SASRA
  11.5.1.c, 12.a and 13.b say so.

## Go-live conditions

1. The conditions of [the accounting report](accounting-readiness-report.md#e1-go-live-conditions)
   and of [the shares report](shares-readiness-report.md#go-live-conditions) hold.
2. A pack version with `reconciliation_resolve_days` and `reconciliation_escalate_days` is published
   for each market in use.
3. Each society is set up in the order of [the runbook](../operations/payments-setup.md), authority
   limits included, before its first teller day.
4. Its real statement, payout and payroll files are read and written once in a test tenant.
5. The peak test is run at the society's own volume.
6. How long statements and employer files are kept is decided. Today a file that was read stays.

## Acceptance criteria of #584

- [ ] Every completion criterion has its evidence and its limits.
- [ ] `./gradlew qualityGate` passes on `main`.
- [ ] The owner signs off the epic.
