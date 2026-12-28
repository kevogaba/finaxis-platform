# Shares readiness report (#565)

The gate of epic #551 (E3): share products, accounts, contributions, transfers, offsets, opening
balances, statements, build-up, dividends and exit. It re-reads
[ADR 0064](../adr/0064-member-share-capital-and-dividends.md) and
[the shares schema](../database/shares-erd.md) against the built migrations and code, says for each
completion criterion what the evidence proves and where it stops, and records the pattern that
deposits (E5) and loans (E6) copy. It mirrors
[the regulatory readiness report](regulatory-readiness-report.md).

## Decision

**GO for product work**, since 2026-12-26. E3 is built and matches its design, and both conditions
hold:

1. The stack is merged, and the quality gate passed on the files `main` held then
   ([criterion 9](#9-gradlew-qualitygate-passes-on-main)).
2. The owner signed the epic off on 2026-12-26, with the waivers and limits below.

**It is not a go-live approval.** The go-live conditions are listed below and stay open.

| Verified at | |
| --- | --- |
| Date | 2026-12-26 |
| Migrations | `V101` to `V108`; #439, #555, #561, #563, #564 and this report add none |
| Base | `main` at `b108b93e`, which has #552 to #565 and #439 |
| Owner sign-off | 2026-12-26 |

## How it was verified

- **Schema:** the columns of the 13 tables that `V101`, `V102`, `V103`, `V104`, `V105`, `V106` and
  `V108` create were compared by script with the tables in the ERD. One difference was found, the
  proposer's columns of `share_offset`, and the ERD now states it. Constraints and grants were not
  compared by script: the six schema test classes and `ApplicationRolePrivilegesTests` hold them.
- **Criteria:** the tests named below were read, and they run in CI on each pull request. "Tested"
  means that a test asserts it, not that this report ran it by hand.
- **Runbooks:** read against the pack keys of the ADR. `share_offset_notice_days` was missing from
  [`publish-share-keys.md`](../operations/publish-share-keys.md) and is added by this change.

## Verification matrix

### 1. Contributions move the ledger and the sub-ledger together, and a retry changes nothing

| Item | Evidence |
| --- | --- |
| Compulsory and voluntary products | `ShareProductApiIntegrationTests`, `ShareContributionApiIntegrationTests` |
| One transaction for the journal, the movement, the balance, the total and the audit row | `ShareMovementServiceIntegrationTests`, "a repeated payment applies once and a failure leaves nothing", through `FinancialTransactionAtomicityFixture` |
| A retry | The same test (`assertDuplicateAppliesOnce`); "an officer records a payment and a receipt number pays once" |
| Another module pays in | Port `ShareContributions`; "another module pays in through the port, once and in its own transaction" |

**Status: MET.**

### 2. A contribution above the ownership cap is refused

| Item | Evidence |
| --- | --- |
| The cap counts every product the member holds | `ShareMovementServiceIntegrationTests`, "the cap counts every product a member holds" |
| Payments at the same time | "payments made at once are all counted"; "payments made at once into two products cannot together pass the cap" |
| The same cap on transfers and dividends | "a receiver never passes the ownership cap"; "the ownership cap holds a dividend back" |

**Status: MET.** **Limit:** a holding up to the by-law minimum never breaches the cap (O3). An
opening balance above it is reported, not refused, because the shares already exist.

### 3. A Tanzanian member who misses a build-up milestone is flagged

| Item | Evidence |
| --- | --- |
| Half at admission, the rest 24 months after the first payment | `ShareBuildupTests`, `ShareBuildupApiIntegrationTests` |
| A list for staff and one message for each milestone | "who has not paid what is due is listed until they pay it"; "the nightly job writes to a member once for each milestone" |

**Status: MET WITH CONDITION.** The figures are pack values, `share_buildup_initial_percent` and
`share_buildup_months`. No seeded version holds them, so nobody is flagged until they are published.

### 4. A transfer needs a checker, an active receiver and a giver who owes nothing

| Item | Evidence |
| --- | --- |
| A second person, with the committee's minute | `ShareTransferApiIntegrationTests`, "an approval with the committee's minute moves the shares at once" |
| An admitted receiver | "shares may be meant for an applicant and wait for their admission" |
| A giver who owes nothing | `ShareTransferServiceIntegrationTests`, "a member who owes the society transfers nothing" |

**Status: MET WITH LIMITS.** The checker is a tenant's switch, on by default; off, the asker may
approve and the audit row is `HIGH` (S19, the owner's rule). `MemberIndebtedness` has no
implementation yet, so **nobody counts as indebted until loans (E6) implement it**.

### 5. No route withdraws shares; offsets and seizures record who approved them

| Item | Evidence |
| --- | --- |
| Shares leave an account by transfer, offset or reversal only | `ShareMovementType`, `ShareLedgerRuleTests` |
| An exit waits until the member holds nothing | `ShareExitApiIntegrationTests`, "an exit waits until the last share is transferred and then closes the account" |
| Nominees of a member who died | "each nominee of a dead member has a part, which transfers do not change" |
| Offsets and seizures keep the approving officers and the decision | `ShareOffsetServiceIntegrationTests`, `ShareOffsetSchemaIntegrationTests` |

**Status: MET, as amended.** The criterion also names exit refunds. The owner decided on 2026-12-26
that shares are never refunded, in either market (S1), so there is no refund to record.

### 6. The sub-ledger reconciles, opens from an approved batch and serves statements

| Item | Evidence |
| --- | --- |
| Agreement with `SHARE_CAPITAL`, and breaks found | `ShareCapitalReconciliationIntegrationTests`, `ShareCapitalProofContractTests`, and the query the proof sweep runs |
| Opening detail under a batch that a second person approves | `ShareOpeningIntegrationTests` |
| Statements | `ShareStatementApiIntegrationTests`, `ShareStatementContractTests` |

**Status: MET.**

### 7. A dividend stays within its appropriation, posts net of tax and dues, and honours the gates

| Item | Evidence |
| --- | --- |
| Enough money set aside, with evidence of the capital | `DividendApprovalIntegrationTests`, "a dividend is submitted only with its figures, its evidence and enough money" |
| Tax | "an approved dividend is owed to the members and its tax to the revenue authority" |
| The regulator's approval | "the regulator's approval is named where the pack asks for it and its keys are needed" |
| Unpaid required shares first | "the by-laws may have the dividend pay the shares a member is behind with first" |
| Paid out once | `DividendPayoutIntegrationTests`, "an allocation is paid whole or not at all, and once" |
| Unpaid shares are compulsory ones | "unpaid shares are compulsory ones even when voluntary shares earned the dividend" |
| Paid out of the account it was credited to | "a dividend is paid out of the account it was credited to, or not at all" |
| Reversible until a member is paid | "a payout that paid nobody leaves the dividend reversible" |

**Status: MET WITH LIMITS.** No module records a member's dues, so `dues_deducted` is always zero.
When this gate was passed only the route into shares paid out. Cash (#583) and savings (#594) have
since implemented `DividendPayout`.

### 8. Legacy share balances import and reconcile

| Item | Evidence |
| --- | --- |
| A CSV file is checked, then loaded into the draft opening balance | `ShareOpeningApiIntegrationTests`, "a file is checked, then loaded, and may be sent again" |
| A file with an error loads nothing and names each row | "a file with a row at fault loads nothing and names every one" |
| The total agrees with the ledger | `ShareOpeningIntegrationTests`, "the detail must total the batch's own line" |

**Status: MET.** The opening balance's second person approves the figures; the file has no approval
of its own (O29).

### 9. `./gradlew qualityGate` passes on `main`

**Status: MET.** CI runs the gate on branches, never on `main` itself. The last pull request of the
stack (#846) passed it at `c3165818`, and `main` at `b108b93e`, its merge, has the same tree
(`d1ec2032`), so the gate ran on exactly the files that `main` held then. It was not run again there.

## The pattern for a product write path (E5 and E6)

Deposits and loans hold money for members as shares do. Copy these, in this order:

1. **One transaction, opened by the route or the caller.** The route is
   `@IdempotentMutation(transaction = SERIALIZABLE)`. The service that moves money joins it
   (`MANDATORY`) and never opens its own.
2. **Permission first, from the caller's visibility.** `mutationBranchVisibility`, then the row. An
   unknown id and a row out of sight get the same refusal.
3. **Locks in one stated order.** The member through `MemberStandings.lockForAct`, the request being
   decided, any tenant-wide total, then the accounts in ascending id, then the ledger's own (S12).
4. **A source reference that belongs to the product.** Each origin has a prefix that other modules
   may not use (`ShareMovementService.RESERVED_REFERENCES`). A repeat finds the earlier movement by
   it, posts again so that the ledger compares the figures, and returns the first answer. A
   reference whose movement was reversed never pays again.
5. **Post by event and account role.** Rules and mapping sets name the accounts
   (`SharePostingEvent`); no code names a GL account. A product's terms are approved only when their
   mapping set holds every role their events need.
6. **One writer of balances.** One service writes the movement, the balance and the total, after the
   journal and with its id. `ShareLedgerRuleTests` pins who may use the store.
7. **The module owns its reversals.** It declares a `JournalReversalOwner`, so that accounting alone
   cannot reverse its journals, and passes `sourceModule` when it reverses one.
8. **Prove it.** Register each durable effect in `FinancialTransactionAtomicityFixture`; assert that
   a failure leaves nothing and a repeat applies once. Add the sub-ledger's proof to the sweep and
   run accounting's proof and statement contracts.
9. **A job that posts installs its actor's context first** (`actingFor`), commits in batches and
   checks each row's state again under its lock.
10. **Second persons sit behind tenant switches** (S19). A self-approval is stored on the row, held
    by a `CHECK`, and audited `HIGH`.
11. **Personal data stays erasable.** Typed reasons join the member's export and erasure; amounts
    are kept. An audit row holds no name, reason or amount.

Loans also implement `MemberIndebtedness` and call `ShareOffsets`. Deposits implement
`DividendPayout` for the savings route. Both implement `MemberExitClearance`, as shares do, so that
an exit waits for them.

## Known limits

- **Taxes:** a member who lives abroad is taxed at the resident rate (O22).
- **Weighted average:** refused for a year that is only partly in the system (O18).
- **Co-operative members:** the cap applies to them too, though the law exempts them (O4).
- **Offsets:** an offset has no reversal of its own; the lending module corrects it.
- **Refund role:** `SHARE_REFUND` stays in the posting events, unused, because both packs state
  `share_refund_allowed` as `false`.
- **Build-up messages:** the Kiswahili text has not been read by a fluent reader.

## Waived by the owner

- A refund at exit, and Tanzania's share transfer fund (O24, O27; replaces the epic's D5 and W4).
- A separate approval, and a batch table, for an imported file (O29).
- A mandatory second person: each is a tenant's switch (S19).

## Go-live conditions

1. The conditions of [the accounting report](accounting-readiness-report.md#e1-go-live-conditions)
   hold.
2. A pack version with the share keys is published for each market in use
   ([`publish-share-keys.md`](../operations/publish-share-keys.md)). Without it, terms are not
   approved and shares are neither held nor transferred.
3. A tax adviser confirms the withholding rates (O6), and SASRA confirms transfers by a member who
   is not leaving (O5). For Tanzania, TCDC or a lawyer confirms the transfer procedure (S20).
4. The laws, read as first made, are checked against their current text.
5. Each society states `minimum_share_capital` in its by-laws before its first compulsory product.
   The by-laws screen has to offer the new keys first.
6. Each society's opening shares are posted and reconcile
   ([`opening-member-shares.md`](../operations/opening-member-shares.md)).

## Acceptance criteria of #565

- [x] Every completion criterion has its evidence and its limits.
- [x] `./gradlew qualityGate` passes on `main` (in CI, on the same tree).
- [x] The owner signs off the epic (2026-12-26).
