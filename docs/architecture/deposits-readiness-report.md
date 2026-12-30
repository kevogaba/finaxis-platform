# Deposits readiness report (#602)

The gate of epic #585 (E5): member deposits (BOSA) and savings (FOSA) on one engine, from the
products to the refund of a member who leaves. It re-reads
[ADR 0068](../adr/0068-member-deposits-and-savings.md) and
[the deposits schema](../database/deposits-erd.md) against the built migrations and code, says for
each completion criterion what the evidence proves and where it stops, and audits that the two
families are kept apart before loans (E6) rely on them. It mirrors
[the shares readiness report](shares-readiness-report.md).

## Decision

**GO for product work**, since 2026-12-30. E5 is built and matches its design, and both conditions
hold:

1. The stack is merged, and the quality gate passed on the files `main` held then
   ([criterion 10](#10-gradlew-qualitygate-passes-on-main)).
2. The owner signed the epic off on 2026-12-30, with the limits below.

**It is not a go-live approval.** The go-live conditions are listed below and stay open.

| Verified at | |
| --- | --- |
| Date | 2026-12-30 |
| Migrations | `V126` to `V136`; #589, #594, #598, #601 and this report add none |
| Base | `main` at `11aabf6e`, which has #586 to #602 |
| Owner sign-off | 2026-12-30 |

## How it was verified

- **Schema:** a script compared the tables of [the deposits schema](../database/deposits-erd.md) with
  a database built by `V1` to `V136`: 20 tables and 198 documented columns. Every documented column
  exists with the nullability and the closed values stated. The columns a table leaves out are the
  ones its "As built" note names, or the shared conventions. One difference was found and corrected
  in the document: a term's `instruction` may be null, for a call deposit that nobody has called.
- **Criteria:** the tests named below were read, and each pull request's gate ran them. "Tested"
  means that a test asserts it, not that this report ran it by hand.
- **Load:** [the savings interest peak test](../development/savings-interest-peak-test.md): 98,000
  accounts earned a day's interest in 6 seconds and were paid a month's, less the tax, in 17.

## Verification matrix

### 1. The two families have their own control accounts, reconcile and are reported apart

| Item | Evidence |
| --- | --- |
| Each posts to its own control account | `DepositMovementServiceIntegrationTests`, "savings are posted to their own control account, whichever family the member also has"; `DepositProductApiIntegrationTests`, "a family's balances are posted to its own control account" |
| A difference in one leaves the other matched | `DepositReconciliationIntegrationTests`, "a mismatch in one family is a break there and leaves the other matched" |
| Statements | `DepositStatementApiIntegrationTests`, "only who sees the account sees its statement, by its own family's route"; "a member's statement keeps the two families apart" |

**Status: MET.** The rest is in [the separation audit](#separation-audit).

### 2. A BOSA withdrawal is impossible by any route

| Item | Evidence |
| --- | --- |
| No transfer or withdrawal | `DepositTransferServiceIntegrationTests`, "nothing leaves non-withdrawable deposits, whoever asks"; `DepositWithdrawalServiceIntegrationTests`, "non-withdrawable deposits are neither paid out nor announced" |
| The database says so too | `DepositAccountSchemaIntegrationTests`, "a movement's sign follows its type, and BOSA money does not leave as savings do" |
| What may leave | A refund at exit, an offset two officers approve, and the reversal of a mistaken receipt |

**Status: MET.**

### 3. A savings withdrawal respects the product, the holds, the member's standing and the limits

| Item | Evidence |
| --- | --- |
| The product's minimum, months, number and notice | `DepositWithdrawalServiceIntegrationTests`, "the product keeps its minimum, its months and its number of withdrawals"; "a large withdrawal is announced first, and paid once when its day has come" |
| Holds and standing | "money that is held stays"; "enough signatories of a group sign, and a member who may not take part is refused" |
| A second person above the teller's limit | The counter's own payout act (E4), within the `TELLER_PAYOUT` limit (ADR 0068 O8) |
| Paid through E4, and back when it does not arrive | "the money leaves the account and is owed to the member in one act"; "a payout that did not arrive puts the money in the account again, once" |

**Status: MET.** A teller with no limit needs a second person for every cash withdrawal.

### 4. A pledged amount backs one obligation and is not withdrawn while held

| Item | Evidence |
| --- | --- |
| One obligation once | `DepositHoldServiceIntegrationTests`, "one obligation is pledged for once, whichever account it is on" |
| Never more than is available, also at once | "a pledge of more than is available is refused, together with the others of its loan"; "a pledge and a transfer made at once never both take the same money" |
| An offset frees what was pledged for its loan | `DepositOffsetsIntegrationTests` |

**Status: MET.** **Limit:** nothing pledges until loans (E6) do. Pledges of legacy loans come with
the loans, so a society does not complete the exit of such a member before that.

### 5. Savings interest accrues daily, is paid net of tax and reconciles

| Item | Evidence |
| --- | --- |
| Each day once, also days the date jumped over | `DepositInterestIntegrationTests`, "each day is posted once in whole cents, and days the date jumped over too" |
| Net of tax | "the month's interest is added to the savings less the tax, once" |
| Agreement with `ACCRUED_INTEREST_PAYABLE` | "the control account is proved, and an account that is owed too much is counted" |

**Status: MET WITH CONDITION.** Nothing is paid until the pack states the tax
(`interest_withholding_tax_percent`); until then interest accrues and the day's end says so.

### 6. Yearly BOSA interest stays within its appropriation and posts net of tax

| Item | Evidence |
| --- | --- |
| Within what the surplus set aside | `DeclaredInterestIntegrationTests`, "the surplus bears no more than was set aside, and is held by the declaration" |
| Net of tax, by the member's route | "the year bears its interest and each member is paid their way"; "a payout that came back is owed and paid again, and taxed only once" |
| Reversible until paid | "posted interest is taken back whole by a third person until it is paid" |

**Status: MET, as amended.** Each society chooses in its by-laws whether the interest is an expense
of the year or comes out of the surplus (O2). An expense has no appropriation to stay within.

### 7. Fixed deposits are placed again, paid or ended early at the right cost

| Item | Evidence |
| --- | --- |
| At the end | `DepositTermIntegrationTests`, "a term that is over is placed again, with its interest or without, once"; "the money moves to another account or is paid as the member asked" |
| Ended early | "ending early costs the part of the interest the product states, never principal" |
| Call deposits | "a call deposit runs until its notice is over" |

**Status: MET.**

### 8. Dormant savings follow the pack's timeline for unclaimed money

| Item | Evidence |
| --- | --- |
| From dormant to the authority or the reserve | `UnclaimedSavingsApiIntegrationTests`, "unclaimed savings go to the authority after a notice, a minute and a second person" |
| The member comes back | "a member who comes back gets savings out of the reserve again" |
| Without a rule nothing happens | "a society whose pack states no months never has a case" |

**Status: MET WITH CONDITION.** The Tanzanian values are published (O7), from the regulations of
2014, which nobody has confirmed still apply. The Kenyan packs state none.

### 9. Legacy balances of both families import and reconcile

| Item | Evidence |
| --- | --- |
| Files for each family, with terms and interest owed | `DepositOpeningImportIntegrationTests`, "two files open every account of the batch, terms and interest included" |
| All or nothing | "a file at fault loads nothing and names every row" |
| Each family equals its own control line | "a batch whose control line differs from the file is not submitted"; `DepositOpeningIntegrationTests`, "each family must total its own control line" |

**Status: MET.** The batch's second person approves the figures; a file has no approval of its own.

### 10. `./gradlew qualityGate` passes on `main`

**Status: MET.** CI runs the gate on branches, never on `main` itself. The last pull request of the
stack (#908) passed it at `b4606a14`, and `main` at `11aabf6e`, its merge, has the same tree
(`4aad29dd`), so the gate ran on exactly the files that `main` held then. It was not run again
there.

## Separation audit

| Where | How the families are kept apart | Held by |
| --- | --- | --- |
| Routes | Each family has routes of its own. An id of the other is answered like another society's | "one family's routes never find the other's product or version"; "one family's codes open nothing of the other's, even for a holder of its id" |
| Permissions | `bosa_*` and `savings*` codes; none serves both. `unclaimed_asset.*` is about savings only | `FamilyPolicyTests`, "each family has its own types, control account and permissions" |
| Ledger | A control account and posting events for each. `REFUND_RETURNED` and `REFUND_PAYOUT` serve both, and touch neither control account | `FamilyPolicyTests`, "a family's events move its own control account and never only the other's" |
| Code | Only `FamilyPolicy` names a family | `DepositFamilyRuleTests` |
| Schema | The family is in the key of the product, the account and what hangs on them | The schema tests of `deposits` |
| Statements | One family for an account; both, in two parts, for a member | `DepositStatementApiIntegrationTests` |
| Proofs | One for each family, and neither reads the other's rows | `DepositReconciliationIntegrationTests` |
| Money between them | Savings into member deposits in one journal under one event; never the other way | `DepositTransferServiceIntegrationTests` |

## What loans (E6) rely on

- `DepositHolds` places, lowers and ends a pledge in the loan's own transaction.
- `DepositOffsets` asks for and approves paying a loan from deposits, each part its own event.
- `MemberExitClearance` waits for a hold, so an exit waits for the loan.
- Loans implement `MemberIndebtedness` and an `ObligationProvider`, which savings then pay by
  standing instruction.
- The order of locks is ADR 0068 N15.

## Known limits

- **Kenyan law:** a society without a deposit-taking licence seems barred from withdrawable savings,
  and a Tanzanian category A one from fixed deposits. The pack key `deposit_product_types_allowed`
  says so once published; until then no terms are approved.
- **Branches:** a payout of yearly interest or a dividend into savings of another branch needs an
  `INTER_BRANCH` account. Without one the whole payment waits.
- **A term settled late** starts its next term on the day it is settled.
- **A returned refund** is paid from the account the terms then map to `MEMBER_PAYABLE`. A society
  that maps the role to another account in between clears the old one by hand.
- **A member who left** cannot get savings back from the reserve into an account.
- **Messages:** the Kiswahili text has not been read by a fluent reader.

## Decided by the owner

O1 to O8 of ADR 0068, on 2026-12-27.

## Go-live conditions

1. The conditions of [the accounting report](accounting-readiness-report.md#e1-go-live-conditions)
   and of [the payments report](payments-readiness-report.md) hold.
2. A pack version with the deposit keys is published for each market in use
   ([`publish-deposit-keys.md`](../operations/publish-deposit-keys.md)), the tax on interest among
   them. No official text on that tax for a society's deposits was found.
3. A lawyer confirms that GN 496 of 2014 still governs unclaimed savings in Tanzania (O7).
4. A lawyer confirms which deposit types each licence allows.
5. The society has switched to receipts before it takes deposits (O5).
