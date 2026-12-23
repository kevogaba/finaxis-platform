# ADR 0064: Member Share Capital And Dividends

## Status

**Accepted** (2026-12-23, #552, epic #551). Decisions D1-D13, workflows W1-W6 and the six open
decisions (option A each) were signed off by the owner on 2026-12-17 in the epic. They are recorded
here unchanged, except where a design point below amends one and says so. The design points S1-S14
come from reading the law and checking the epic against the code. The owner approved them, with the
recommended option of every [owner decision](#owner-decisions), on 2026-12-23. Nothing is built.

The column-level design is [the share schema](../database/shares-erd.md), which every E3 migration
implements. Migration numbers are taken at merge.

Date: 2026-12-23

Builds on: ADR 0018 (atomic financial writes), ADR 0030 (gated reads, mutation implies view),
ADR 0060 (regulatory packs), ADR 0061 (account roles, opening batches, appropriation), ADR 0062
(member register and by-laws), ADR 0063 (in-process events).

## Context

Share capital is the first member sub-ledger behind a control account, so it is also the first
module to answer accounting's sub-ledger ports. It must follow the co-operative and SACCO law of
two markets, and that law was read for this record (see [Market facts](#market-facts)).

## Decisions from the epic

| # | Decision | Amended by |
| --- | --- | --- |
| D1 | Shares are a member sub-ledger. Module `shares` owns products, accounts and movements, mapped to `SHARE_CAPITAL` through a mapping set. It implements the reconciliation proof, `OpeningSubledgerDetail`, `MemberExitClearance` and statements. | S7 |
| D2 | The amount paid is the record; full shares are the amount divided by the par value, rounded down. Part-payments are allowed. | |
| D3 | Product terms are effective-dated versions approved by maker-checker. The pack bounds them; by-laws set the minimum. | S3, S4 |
| D4 | Every movement is a ledger posting in the same transaction as the sub-ledger write, with a unique source reference. | |
| D5 | There is no withdrawal. Shares leave only by exit refund, transfer, offset or seizure, or by reversing an error. Each needs maker-checker and a reason. | S1 |
| D6 | The ownership cap is checked under a lock. A refusal names the rule, never the amounts. | S2 |
| D7 | Build-up is monitored, not enforced at payment. | S8 |
| D8 | A transfer needs an active transferee (or an approved applicant), a transferor who is not indebted, and a checker. Both legs post in one journal. | |
| D9 | E6 decides offsets; E3 executes them. Voluntary shares are seizable on default; compulsory shares only at exit, unless the pack allows. | S5 |
| D10 | An appropriation funds each dividend and bounds it. The basis comes from by-laws, within the pack's set. | S6 |
| D11 | Dividend gates come from the pack. Until E8, capital evidence is an attested document. | S6 |
| D12 | Payout is net of tax and dues, posted to a payable, then routed by the member's choice within by-laws. | S9 |
| D13 | Module `shares` (BIAN: Position Keeping and Corporate Action, adapted). Permission block `44000000-`. | S13 |

The six open decisions, all option A: part-payments allowed; four payout routes; compulsory shares
offset only at exit unless the pack allows; Tanzania's 20% is a per-member cap; the weighted average
uses monthly balances; transfers go to active members and approved applicants.

## Market facts

Read on 2026-12-23. `VERIFIED` means the clause was read in the named text and is quoted in
[the share schema](../database/shares-erd.md#quoted-clauses). A copy's host is named there. The
application of a clause to a SACCO is this record's reading, not legal advice.

| Fact | Tanzania | Kenya |
| --- | --- | --- |
| Ownership cap | One fifth of the society's share capital per member. `VERIFIED`: Cooperative Societies Act, 2013, s.45(1) | One fifth of the issued and paid-up share capital per member. `VERIFIED`: Co-operative Societies Act (Cap. 490), s.15 |
| Exempt from the cap | A registered society | A co-operative society |
| Refund of shares | Only from a share transfer fund, at no more than par, except on death. `VERIFIED`: same Act, s.76(2)(b)-(f) | **Not allowed.** `VERIFIED`: LN 95 of 2010 reg 21(3) (deposit-taking), LN 82 of 2020 reg 22(2) (non-deposit-taking) |
| Transfer | To the society, a member or an accepted applicant (s.45(2)); a SACCO follows prescribed procedures (s.45(4)), which were not read | With committee approval, to a member or an approved applicant, never by an indebted member. `VERIFIED`: Rules 2004 r.10 |
| Shares as loan security | Membership shares never; voluntary shares may be. `VERIFIED`: GN 675 reg 33(1), (3)(d) | Never. `VERIFIED`: LN 95 regs 21(2), 32(4); LN 82 regs 22(1), 32(3) |
| Society's set-off against shares | Yes. `VERIFIED`: Act s.62 | Yes, with 14 days' notice. `VERIFIED`: Act s.34, Rules r.30 |
| Raising the par value or minimum | Nothing found | Non-deposit-taking: the Authority's written approval. `VERIFIED`: LN 82 reg 21(2) |
| Dividend gates | Capital ratios met, losses covered, reserves set aside, and prior approval of the general meeting **and** the Bank or its delegate. `VERIFIED`: GN 675 reg 22(2) | Capital adequacy, after transfers to reserves (LN 95 reg 21(4), (5); LN 82 reg 22(3), (4)); audited accounts and the annual general meeting (Act s.46(2), (3)). `VERIFIED` |
| Withholding tax, resident | 10%, final. `VERIFIED`: Income Tax Act (Cap. 332, R.E. 2023) s.54(1)(a) and First Schedule; TRA 2025/26 table | 5%, final, for a savings and credit society. `VERIFIED` text, see below: Income Tax Act (Cap. 470) as at 1 July 2026, s.2 "qualifying dividend", s.19A, Third Schedule |
| Build-up of 50%, then 24 months | `UNVERIFIED`: TCDC requirement, no instrument read | None found |

**Kenya's rate is 5%, not the 15% or 10% in the epic.** The Third Schedule taxes a resident's
dividend at 15% but a *qualifying* dividend at 5%, as a final tax. The definition leaves out
dividends of societies taxed under s.19A(2) or (3). A credit and savings society is taxed under
s.19A(4), so its dividend qualifies. KRA's 15% answer describes the s.19A(2) societies. The text
read notes that Act No. 19 of 2026 was not fully applied; KPMG's analysis of that Act lists only the
East African citizens' rate as changed for dividends. The owner should have a tax adviser confirm
the reading before the value is published (O6).

**Not read:** Tanzania's SACCOS Regulations, 2014 (GN 496, the prescribed transfer procedures);
the rate for a dividend paid to a non-resident member in either market.

## Design points

### S1. Shares are never refunded in Kenya (amends D5, W4, #561)

W4 refunds shares at exit in both markets. Kenyan regulation forbids it, and Tanzania allows it only
from a share transfer fund.

- A pack key, `share_refund_allowed`, says whether a refund exists at all.
- Where it is `false`, a product version's refund rule must be `NEVER`. At exit, shares leave by
  offset (S5) or transfer. `MemberExitClearance` reports the blocker `SHARES_NOT_TRANSFERRED` while
  a balance remains. On death, they transfer to the nominee, who must be a member or an approved
  applicant (Kenya Act s.39).
- Where it is `true`, `share_refund_requires_fund` says whether refunds draw on a share transfer
  fund. Then each refund is checked against that fund's balance, except on death. #561 designs the
  fund's account and entries and amends this record first.

Not taken: one rule for both markets (illegal in Kenya); leaving the choice to by-laws (a by-law
cannot override the regulation).

### S2. The cap needs a tenant-wide lock (amends D6)

The law measures a member's holding against the *society's* capital, across every product. D6 locks
the product row, so contributions to two products could pass the cap together.

- `share_capital_total` holds the tenant's paid-up total per currency. The movement service locks
  that row first for every movement, checks the cap and updates it. Postings of one tenant already
  queue on its journal counter, so this adds no new bottleneck.
- The check lives in the movement service (#554), so transfers, imports and reinvestment inherit
  it. A `TRANSFER_IN` is an inflow. An `OPENING` movement is reported against the cap, not refused:
  the holding already exists.
- **A small society could never start:** the first member holds 100%. So a holding up to the by-law
  minimum never breaches the cap. Above it, the holding after the movement may not exceed the cap
  times the total after the movement.
- A member that is itself a co-operative society is exempt in law, but the register does not record
  that. The cap applies to every member until it does (O4).

### S3. What the pack bounds in a product version (settles D3)

| Term | Bound |
| --- | --- |
| `refund_rule` | `AT_EXIT` only where `share_refund_allowed` is `true` |
| `seizable_on_default` of a compulsory product | `true` only where `compulsory_shares_seizable` is `true` |
| A higher par value or minimum than the version it follows | A regulator approval reference, where `share_terms_increase_requires_approval` is `true` |
| Currency | The tenant's functional currency; share control accounts are functional |

Each key is read on the version's start date, at proposal and again at approval. A key the pack
lacks refuses the act that needs it (`regulatory.parameter_missing`), as #524 does. No default is
invented.

### S4. Minimums come from by-laws

`minimum_share_capital` (money) is a new by-law key. A compulsory product's `minimum_paid` may not
be below it. By-law values in force later may rise above an approved version; monitoring (S8) uses
the higher of the two.

### S5. A seizure is a set-off, not the enforcement of security (narrows D9)

Both markets forbid a loan secured by compulsory shares, and Kenya by any share. Both give the
society a first charge and set-off over a member's shares for any debt. So:

- the offset cites the debt, and never a pledge; E6 must not offer shares as collateral in Kenya,
  nor compulsory shares in Tanzania;
- `share_offset.notice_given_on` is required, and approval waits for `share_offset_notice_days` from
  the pack (Kenya 14);
- the port joins the caller's transaction, because the loan's own balance moves with it.

### S6. Dividends need work in accounting (settles D10, D11)

`V74` admits only `STATUTORY_RESERVE` and `RESERVE_TRANSFER` lines, so nothing can be appropriated
to dividends today.

- #559's migration also widens `chk_surplus_appropriation_line_kind` with `DIVIDEND`, a transfer to
  a postable, functional, non-control `EQUITY` account.
- Accounting declares a read port in its base package that answers a posted appropriation's year
  end, status and dividend total. `shares` never reads accounting tables.
- Reversing an appropriation is refused while a declaration that is not cancelled names it, through
  a port `shares` implements.
- Both markets require the general meeting, so every declaration takes the meeting date and
  resolution from the appropriation, which already records them.
- The regulator's approval is a pack flag, `dividend_requires_regulator_approval` (Tanzania `true`).
  Capital evidence is required in both markets, so it has no flag.

### S7. Opening detail needs rows and a callback (amends D1, #557)

Accounting asks the owner for a batch's totals *before* it posts, and has no hook to say that it
posted. So:

- `share_opening_line` holds the per-member lines of a draft batch. `OpeningSubledgerDetail`
  answers from it.
- `OpeningSubledgerDetail` gains two callbacks, run inside the batch's own transaction: `posted`
  creates the `OPENING` movements, and `reversed` reverses them. #557 changes accounting for this
  and has one migration, not none.

### S8. Build-up is computed, not stored (amends D7, W3, #560)

- Two scalar pack keys replace `share_buildup_schedule`: `share_buildup_initial_percent` (due at
  admission) and `share_buildup_months` (the balance). A schedule type would need a new value type
  and a migration; no market needs one.
- "Behind" is a query over balances, so the listing and the flag are always current. The nightly job
  only sends the notification, once per member per milestone.
- `MemberStanding` must accept a reason from another module. #546 declares a
  `MemberStandingContributor` port; `shares` answers `SHARE_BUILDUP_OVERDUE`.

### S9. The allocation row moves on; the choice lives on the account (amends the epic's ERD)

- The epic makes `dividend_allocation` insert-only, but #562 sets tax, dues and net, and #564 sets
  the route. Its amounts of basis and gross stay unchangeable by grant; the settlement columns get
  a column-level `UPDATE`.
- The member's choice is `share_account.dividend_payout_route`, null meaning the by-law default. No
  issue had a place for it.

### S10. Account roles

`AccountRole` gains `DIVIDEND_RESERVE` (`EQUITY`) and `MEMBER_PAYABLE` (`LIABILITY`) as constants,
with no migration. Existing roles cover the rest:

| Event | Debit | Credit |
| --- | --- | --- |
| `SHARE_CONTRIBUTION` | `CLEARING` | `SHARE_CAPITAL` |
| `SHARE_TRANSFER` | `SHARE_CAPITAL` | `SHARE_CAPITAL` |
| `SHARE_REFUND` | `SHARE_CAPITAL` | `MEMBER_PAYABLE` |
| `SHARE_OFFSET` | `SHARE_CAPITAL` | `PRINCIPAL` |
| `DIVIDEND_DECLARATION` | `DIVIDEND_RESERVE` | `MEMBER_PAYABLE`, `TAX_PAYABLE` |

The rules are tenant data: each tenant approves its own posting rules and mapping set. A product
version is refused until its set covers the events its terms allow
(`AccountMappingSets.requireCovers`). `SHARE_REFUND` is needed only for `AT_EXIT`, and
`SHARE_OFFSET` for every product, because any share may be set off at exit. `DIVIDEND_DECLARATION`
is checked when a dividend is declared, not here. Dues are credited by the dues provider's own
event. #564 adds the event that turns a payable into shares (`REINVEST`): debit `MEMBER_PAYABLE`,
credit `SHARE_CAPITAL`.

### S11. Versions follow the by-law shape

A version is proposed whole, then approved, rejected or withdrawn, and superseded by the next, as
`V53`, `V63` and the by-laws do. A first version starts on or after the business date and a
successor strictly after it, checked at proposal and approval, so a par value cannot change for a
date already passed. `share_product` holds only what never changes (code, name, class, currency) and
has no status: a product can be used while one of its versions is in force, as a posting rule
resolves (this drops the epic's `status` column).

### S12. Order of locks

The share total, then the accounts in ascending id, then the posting's own locks. A caller's own
rows (a transfer, an offset, a declaration, an exit) are locked before the share total.

### S13. BIAN mapping

The landscape listed `shares` as `BIAN: none` (FX-DEV-006). D13 maps it to Position Keeping and
Corporate Action, both adapted: v14 publishes both, and neither covers member equity as such. The
deviation stays, reworded.

### S14. Module boundaries

`shares` depends on `accounting::posting`, `accounting::domain` and accounting's base ports, on
`regulatory::policy`, and on `member`'s base ports and `SocietyPolicy`. It declares its own ports
for permissions, business date and functional currency, which `iam` and `lifecycle` implement. It
never reads another module's tables, and holds no foreign key into `member` until #554, which adds
the account's key.

## Pack keys

Added to the catalogue by the issue that first reads them. All use existing value types, so none
needs a migration. **None is published by a migration**: two platform people publish them as a new
pack version (ADR 0060). A key without a value refuses the act that needs it.

| Key | Type | Tanzania | Kenya | Added by |
| --- | --- | --- | --- | --- |
| `share_refund_allowed` | `BOOLEAN` | `true` (Act s.76(2)) | `false` (LN 95 reg 21(3); LN 82 reg 22(2)) | #553 |
| `compulsory_shares_seizable` | `BOOLEAN` | `false` (owner decision, epic) | `false` (owner decision, epic) | #553 |
| `share_terms_increase_requires_approval` | `BOOLEAN` | `false` (owner decision, O8) | Non-deposit-taking `true` (LN 82 reg 21(2)); deposit-taking `false` (owner decision, O8) | #553 |
| `max_share_ownership_percent` | `PERCENT` | `20` (Act s.45(1)) | `20` (Act s.15) | #554 |
| `share_offset_notice_days` | `INTEGER` | `14` (owner decision, O8) | `14` (Rules r.30) | #558 |
| `dividend_allowed_bases` | `ENUM` list | `YEAR_END_BALANCE`, `WEIGHTED_AVERAGE` (owner decision, O8) | The same (owner decision, O8) | #559 |
| `share_buildup_initial_percent` | `PERCENT` | `50` UNVERIFIED | none | #560 |
| `share_buildup_months` | `INTEGER` | `24` UNVERIFIED | none | #560 |
| `share_refund_requires_fund` | `BOOLEAN` | `true` (Act s.76(2)(d)) | not read: no refund | #561 |
| `dividend_requires_regulator_approval` | `BOOLEAN` | `true` (GN 675 reg 22(2)(d)) | `false`: no such rule found | #562 |
| `dividend_withholding_tax_percent` | `PERCENT` | `10` (Cap. 332, First Schedule) | `5` (Cap. 470, Third Schedule) | #562 |

An `UNVERIFIED` value is left out of the packs until its text is read (O7). A value the owner
decided is published citing `owner decision 23-12-2026`. The two tax rates are published only once a
tax adviser confirms them (O6).

**By-law keys:** `minimum_share_capital` (money, #553), `dividend_basis` (`YEAR_END_BALANCE` or
`WEIGHTED_AVERAGE`, #559) and `dividend_default_payout_route` (#564). Every by-law version states
every key, so each addition makes the next by-law version state it. Versions approved earlier refuse
with `member.bylaw_parameter_missing` when it is asked for.

## Permissions

Block `44000000-`, module `shares`, all `TENANT` scope. Administrators receive every code (V23's
rule).

| Code | Kind | Risk | Requires | Added by |
| --- | --- | --- | --- | --- |
| `share_product.view` | view | `LOW` | | #553 |
| `share_product.propose`, `.approve` | mutation | `MEDIUM`, `HIGH` | `share_product.view` | #553 |
| `share_account.view` | view | `LOW` | | #554 |
| `share_movement.post`, `.reverse` | mutation | `HIGH` | `share_account.view` | #554 |
| `share_transfer.request`, `.approve` | mutation | `MEDIUM`, `HIGH` | `share_account.view` | #556 |
| `share_offset.request`, `.approve` | mutation | `HIGH` | `share_account.view` | #558 |
| `dividend.view` | view | `LOW` | | #559 |
| `dividend.prepare`, `.approve` | mutation | `MEDIUM`, `HIGH` | `dividend.view` | #559 |

A `HIGH` code must have an audited call site in the change that seeds it, or
`HighRiskOperationAuditCoverageTests` fails; #559 therefore seeds `dividend.approve` as pending
until #562. #557 and #563 reuse accounting's opening-batch permissions.

## Changes to the issues

| Issue | Change |
| --- | --- |
| #554 | Owns the cap check and `share_capital_total` (S2) |
| #555 | Keeps the contribution route and port; the race test covers two products |
| #557 | One migration: `share_opening_line`; adds the opening callbacks to accounting (S7) |
| #559 | Its migration also widens the appropriation line kind (S6) |
| #560 | Two scalar keys, no stored flag (S8) |
| #561 | Also waits on #556, which adds `MemberIndebtedness` and the pending transfers it reports; no refund in Kenya (S1) |
| #546 (E2) | Declares `MemberStandingContributor` (S8) |

With the cap in #554, #556 and #563 need no link to #555.

## Owner decisions

Decided on 2026-12-23: the recommendation in every row, so A for O1 to O7 and B for O8.

Two confirmations are still to come from outside, and neither blocks building: SASRA on O5, before a
Kenyan tenant uses such a transfer, and a tax adviser on O6, before the rates are published.

| # | Question | Options | Recommendation |
| --- | --- | --- | --- |
| O1 | Kenya forbids refunds. What happens to an exiting member's shares? | A: the exit waits until they are transferred or set off. B: the member exits and the shares stay in a holding account. C: refund anyway | A. B leaves a non-member owning capital; C breaks LN 95 and LN 82 |
| O2 | Tanzania's refund must come from a share transfer fund | A: require it, designed in #561. B: refund from share capital directly | A: the Act requires it unless the Commission directs otherwise |
| O3 | A new society cannot meet the 20% cap | A: a holding up to the by-law minimum never breaches. B: start the cap after a number of members. C: always enforce | A: it needs no extra setting, and stops as soon as members hold more than the minimum |
| O4 | A member that is a co-operative society is exempt in law | A: apply the cap to everyone for now. B: add a society flag to the member register | A: stricter than the law, and safe. Revisit when a tenant has one |
| O5 | Kenyan transfers by a member who is *not* leaving | A: allow with approval (Rules r.10). B: only at exit (the narrow reading of LN 95 reg 21(3)) | A, and ask SASRA to confirm |
| O6 | Withholding tax: Tanzania 10%, Kenya 5% | A: accept as read, confirm with a tax adviser before publishing. B: keep the epic's 15% for Kenya | A |
| O7 | Tanzania's 50% and 24 months have no instrument read | A: leave out until TCDC's text is supplied. B: publish as an owner decision | A: monitoring is then off for Tanzania until the value exists |
| O8 | Notice before a set-off in Tanzania; which dividend bases; approval to raise share terms in Tanzania and for deposit-taking Kenya | A: decide each before its issue publishes. B: adopt 14 days, both bases, and `false` as owner decisions | B: each is a safe, ordinary value, and unblocks product approval |

## Consequences

- One new module, eleven tables, and small additive changes to `accounting`, `member` and
  `regulatory`.
- A product version is refused while a value its terms need is missing: a pack key of #553 for a
  refund at exit, seizable compulsory shares or raised terms, and the by-law
  `minimum_share_capital` for any compulsory product. That is fail-closed on purpose.
- E0's sign-off condition applies: no share posting in production until it is met.
- #554 waits for the real `MemberStanding` (#546), by the owner's choice on 2026-12-23.
