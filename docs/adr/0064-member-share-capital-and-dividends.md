# ADR 0064: Member Share Capital And Dividends

## Status

**Accepted** (2026-12-23, #552, epic #551). Decisions D1-D13, workflows W1-W6 and the six open
decisions (option A each) were signed off by the owner on 2026-12-17 in the epic. They are recorded
here unchanged, except where a design point below amends one and says so. The design points S1-S14
come from reading the law and checking the epic against the code. The owner approved them, with the
recommended option of every [owner decision](#owner-decisions) O1-O8, on 2026-12-23.

**Built** by #553 to #564 (`V101` to `V108`). What the evidence proves, and where it stops, is in
[the readiness report](../architecture/shares-readiness-report.md) (#565).

**Refreshed on 2026-12-25** against the finished member work (epic #530, up to #546) and a second
reading of the law. The owner decided O9 to O25 and the rule of S19 that day. S15, S18 and the other
changes marked "refresh" are **proposed**: the owner accepts them by merging this record, or amends
them first.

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
| D5 | There is no withdrawal and, since S1, no refund at exit. Shares leave only by transfer, offset or seizure, or by reversing an error. Each needs maker-checker and a reason. | S1, S19 |
| D6 | The ownership cap is checked under a lock. A refusal names the rule, never the amounts. | S2 |
| D7 | Build-up is monitored, not enforced at payment. | S8, S15 |
| D8 | A transfer needs an active transferee (or an approved applicant), a transferor who is not indebted, and a checker. Both legs post in one journal. | S16, S17, S20 |
| D9 | E6 decides offsets; E3 executes them. Voluntary shares are seizable on default; compulsory shares only at exit, unless the pack allows. | S5 |
| D10 | An appropriation funds each dividend and bounds it. The basis comes from by-laws, within the pack's set. | S6, S21 |
| D11 | Dividend gates come from the pack. Until E8, capital evidence is an attested document. | S6 |
| D12 | Payout is net of tax and dues, posted to a payable, then routed by the member's choice within by-laws. | S9 |
| D13 | Module `shares` (BIAN: Position Keeping and Corporate Action, adapted). Permission block `44000000-`. | S13 |

The six open decisions, all option A: part-payments allowed; four payout routes; compulsory shares
offset only at exit unless the pack allows; Tanzania's 20% is a per-member cap; the weighted average
uses monthly balances; transfers go to active members and approved applicants.

## Market facts

Read on 2026-12-23, and Tanzania's s.41 on 2026-12-25. `VERIFIED` means the clause was read in the
named text and is quoted in [the share schema](../database/shares-erd.md#quoted-clauses). A copy's
host is named there. The application of a clause to a SACCO is this record's reading, not legal
advice.

| Fact | Tanzania | Kenya |
| --- | --- | --- |
| Ownership cap | One fifth of the society's share capital per member. `VERIFIED`: Cooperative Societies Act, 2013, s.45(1) | One fifth of the issued and paid-up share capital per member. `VERIFIED`: Co-operative Societies Act (Cap. 490), s.15 |
| Exempt from the cap | A registered society | A co-operative society |
| Refund of shares | Only from a share transfer fund, at no more than par, except on death. `VERIFIED`: same Act, s.76(2)(b)-(f) | **Not allowed.** `VERIFIED`: LN 95 of 2010 reg 21(3) (deposit-taking), LN 82 of 2020 reg 22(2) (non-deposit-taking) |
| Transfer | To the society, a member or an accepted applicant (s.45(2)); after two years' holding (s.45(2)(a)); by someone who no longer qualifies as a member (s.45(2)(c)); a SACCO follows "prescribed procedures" (s.45(4)), which no text read states (S20) | With committee approval, to a member or an approved applicant, never by an indebted member. `VERIFIED`: Rules 2004 r.10 |
| Shares as loan security | Membership shares never; voluntary shares may be. `VERIFIED`: GN 675 reg 33(1), (3)(d) | Never. `VERIFIED`: LN 95 regs 21(2), 32(4); LN 82 regs 22(1), 32(3) |
| Society's set-off against shares | Yes. `VERIFIED`: Act s.62 | Yes, with 14 days' notice. `VERIFIED`: Act s.34, Rules r.30 |
| Raising the par value or minimum | Nothing found | Non-deposit-taking: the Authority's written approval. `VERIFIED`: LN 82 reg 21(2) |
| Dividend gates | Capital ratios met, losses covered, reserves set aside, and prior approval of the general meeting **and** the Bank or its delegate (GN 675 reg 22(2)); accounts audited and approved by the general meeting (Act s.77(1)). `VERIFIED` | Capital adequacy, after transfers to reserves (LN 95 reg 21(4), (5); LN 82 reg 22(3), (4)); audited accounts and the annual general meeting (Act s.46(2), (3)). `VERIFIED` |
| Withholding tax, resident | 10%, final. `VERIFIED`: Income Tax Act (Cap. 332, R.E. 2023) s.54(1)(a) and First Schedule; TRA 2025/26 table | 5%, final, for a savings and credit society. `VERIFIED` text, see below: Income Tax Act (Cap. 470) as at 1 July 2026, s.2 "qualifying dividend", s.19A, Third Schedule |
| Build-up | Half of the required shares before a member may exercise a member's rights; the rest within 24 months of the first payment. `VERIFIED`: Cooperative Societies Act, 2013, s.41(1), (2) | None found |

**Kenya's rate is 5%, not the 15% or 10% in the epic.** The Third Schedule taxes a resident's
dividend at 15% but a *qualifying* dividend at 5%, as a final tax. The definition leaves out
dividends of societies taxed under s.19A(2) or (3). A credit and savings society is taxed under
s.19A(4), so its dividend qualifies. KRA's 15% answer describes the s.19A(2) societies. The text
read notes that Act No. 19 of 2026 was not fully applied; KPMG's analysis of that Act lists only the
East African citizens' rate as changed for dividends. Checked again on 2026-12-25: Deloitte's 2026
Kenya highlights and PwC's summary (reviewed 17 July 2026) both give 5% for a resident individual,
but neither names societies, and KRA's own pages disagree with each other (a co-operative FAQ says
15%, a withholding-tax FAQ 10%, a 2020 article 5%). The owner should have a tax adviser confirm the
reading before the value is published (O6).

**No Tanzanian text states a SACCO transfer procedure.** Section 45(4) sends a SACCO's transfers to
"the prescribed procedures" and names no instrument. On 2026-12-25 the owner supplied the texts TCDC
publishes, and none states one: the SACCOS Regulations, 2014 (GN 496), GN 675 of 2019 (which only
asks a lending policy to cover transfers of voluntary shares, reg 28(o)), the Cooperative Societies
Regulations, 2015 (GN 272) and their 2018 amendment (GN 223). GN 272 also leaves out "cooperative
financial institutions" unless their own regulations say otherwise (reg 2). The Written Laws
(Miscellaneous Amendments) Act, 2025 (No. 1) changes none of the share sections used here. S20
states the default; a Tanzanian lawyer's or TCDC's confirmation of it is a go-live condition.

**What GN 272 says is guidance only, for the same reason.** Reg 67(c) puts at most 15% of a year's
surplus into the share transfer fund and caps the fund at 15% of core or institutional capital. For
a SACCO this record uses the Act's own cap, s.76(2)(e): 10% of the subscribed share capital.

**Whether GN 496 still applies is not settled.** No text read revokes it. The Microfinance Act,
2018, s.68 deleted s.141(3) of the Cooperative Societies Act, one of the two powers GN 496 was made
under, and GN 675 covers much of the same ground under the newer Act. This record follows GN 675
where both speak, and no pack value rests on GN 496 alone. Its reg 61(2) lets a member withdraw
voluntary shares. The owner decided against it (O26), which the Act allows: a share is redeemed only
where the by-laws say so (s.71(1)(e)).

**Also unread:** the rate for a dividend paid to a non-resident member in either market.

## Design points

### S1. Shares are never refunded (amends D5, W4, #561)

W4 refunds shares at exit in both markets. Kenyan regulation forbids it, and Tanzania allows it only
from a share transfer fund. The owner decided on 2026-12-26 that no society refunds shares at exit,
in either market, so the share transfer fund is not built.

- A pack key, `share_refund_allowed`, says whether a refund exists at all; it is `false` in both
  markets, so a product version's refund rule must be `NEVER`. The key and the rule stay for a
  market that decides otherwise; no act refunds a share today.
- Shares leave a departing member by transfer (S20) or offset (S5), and **the exit waits until none
  is left**. `ShareExitClearance` (`MemberExitClearance`, product `shares`) names the blockers:
  `shares_not_transferred` while an account holds anything, `share_request_pending` while a
  transfer, an offset or a reversal waits for a decision, and `share_opening_pending` while opening
  balances that are not posted state shares for the member. Completing the exit closes the empty
  accounts. A dividend declared but not paid out does not hold the exit: it stays payable.
- **Two transfer rules give way**, or some exits could never finish: a member whose exit is under
  way may transfer a product whose terms say it is not transferable, and the pack's holding months
  do not apply once the member has died (Tanzania's Act s.45(2)(a) binds a member who chooses to
  sell).
- **On death** the shares go to the nominees by one ordinary transfer each, each with its minute
  and its own checker. `GET /api/v1/share-accounts/{share_account_id}/nominee-parts` works out what
  each is to receive: what the account held when the death was recorded, by the percentages the
  member named, each rounded down to the currency's smallest unit. What the rounding leaves goes to
  the largest part, the first of equals; what no nominee is named for is shown as undivided. The
  parts do not change while the transfers are made. A nominee must be a member, or an applicant admitted before the approval (Kenya Act s.39).

Not taken: a refund from a share transfer fund in Tanzania (allowed by s.76(2), but the owner
prefers one rule); one approval that moves everything to every nominee; leaving the choice to
by-laws (a by-law cannot override the regulation).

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
  a postable, functional, non-control `EQUITY` account. An appropriation has at most one such line,
  as it has one `STATUTORY_RESERVE` line.
- Accounting declares a read port in its base package that answers a posted appropriation's year
  end, status, dividend total and the account that total was moved to. `shares` never reads
  accounting tables.
- The declaration debits that same account: its mapping set must map `DIVIDEND_RESERVE` to it,
  checked at submission and again under the approval's locks. Otherwise the dividend would draw on
  one reserve and leave the money appropriated for it in another.
- Reversing an appropriation is refused while a declaration that is neither `CANCELLED` nor
  `REVERSED` names it, through a port `shares` implements. A dividend reversed in full (S21) leaves
  the appropriation free to be corrected (ADR 0061 W5).
- Both markets require the general meeting, so every declaration takes the meeting date and
  resolution from the appropriation, which already records them.
- The regulator's approval is a pack flag, `dividend_requires_regulator_approval` (Tanzania `true`).
  Capital evidence is required in both markets, so it has no flag.
- As built (#562): a draft is submitted, then approved, withdrawn by its submitter, or returned by a
  person who did not make it. Every gate is judged at the submission and again at the approval. The
  approval fixes the tax rate and queues a job, which posts the allocations in batches of up to
  1,000, one product each, at the institution's level and in the approver's name. The dividend is
  `POSTED` once no batch is left. An account that earns nothing stays `COMPUTED`.
- The tax is an event of its own, `DIVIDEND_TAX`, because the ledger has no line of zero and a
  market may levy none.
- **Dues are not deducted yet.** No module charges dues, so `dues_deducted` is `0` and the port the
  epic names waits for the first module that does.

### S7. Opening detail needs rows and a callback (amends D1, #557)

Accounting asks the owner for a batch's totals *before* it posts, and has no hook to say that it
posted. So:

- `share_opening_line` holds the per-member lines of a draft batch. `OpeningSubledgerDetail`
  answers from it.
- `OpeningSubledgerDetail` gains two callbacks, run inside the batch's own transaction: `posted`
  creates the `OPENING` movements, and `reversed` reverses them. #557 changes accounting for this
  and has one migration, not none.
- As built: `PUT /api/v1/share-openings/{batch}/lines` states up to 500 members at a time, so a
  society can open its books before the legacy import (#563), which uses the same
  `ShareOpeningService`. Stating a member again replaces their line, zero removes it, and the rest
  stay. It takes the batch's own permissions (`opening_balance.prepare`, `opening_balance.view`),
  because the lines are that batch's evidence. Accounting decides who changes a draft's lines and when (`OpeningBatchDrafts`). The
  ownership cap does not refuse an opening: what the member held before is history, not a new
  breach (S2). A reversal is refused once a member holds less than the batch gave them.
- **The legacy import (#563) is a file for a draft batch** (O29):
  `POST /api/v1/share-openings/{batch}/import`, a CSV of member number, product code, amount and
  first payment, 2,000 rows at most, in the form of accounting's own opening import. It is read
  whole first; `check_only` stops there. The report names each row at fault by number and code, the
  rows of members above the ownership cap (a warning) and the totals by branch. With no fault it is
  loaded in one transaction through `ShareOpeningService`, or not at all. There is no batch table,
  no job and no approval of the file: nothing moves until the opening batch's own checker approves
  the figures, and the batch is refused unless they equal its `SHARE_CAPITAL` lines. Rows replace
  what was stated for the same member and product, so a large society sends several files.

### S8. Build-up is computed, not stored (amends D7, W3, #560)

- Two scalar pack keys replace `share_buildup_schedule`: `share_buildup_initial_percent` (due at
  admission) and `share_buildup_months` (the balance, counted from the first payment, S15). A
  schedule type would need a new value type and a migration; no market needs one.
- The by-laws state the society's own months (O23), and the pack's `share_buildup_months` is the
  most they may state (ADR 0062 P13: a looser proposal is refused, a looser by-law in force is
  flagged and gives way). Where the pack has none (Kenya), the by-laws choose freely.
- "Behind" is a query over balances, so the listing and the flag are always current. The nightly job
  only sends the notification, once per member per milestone.
- `MemberStanding` must accept a reason from another module. #546 shipped without a way to do so
  (refresh), so #560 adds a `MemberStandingContributor` port to `member`'s base package and the
  reason `SHARE_BUILDUP_OVERDUE`; `shares` answers it.
- The minimum is the higher of the by-laws' minimum share capital and the highest minimum of the
  compulsory products in force (S1). With no such product there is nothing to pay into, so nobody
  is behind. The same holds for a milestone that neither the pack nor the by-laws state: a tenant
  that has not set the rule up sees no flags and sends no messages.
- What the messages say needs `V107`, data only: the default templates of `member.shares.overdue`.
  They name no amount.

### S9. The allocation row moves on; the choice lives on the account (amends the epic's ERD)

- The epic makes `dividend_allocation` insert-only, but #562 sets tax, dues and net, and #564 sets
  the route. Its amounts of basis and gross stay unchangeable by grant; the settlement columns get
  a column-level `UPDATE`.
- The member's choice is `share_account.dividend_payout_route`, null meaning the by-law default. No
  issue had a place for it. An officer records it with `share_movement.post` at the account's branch.
- As built (#564): paying out is an act of its own, under `dividend.approve`, and not part of the
  approval, because the first member paid out makes the dividend final (S21).
  - Unpaid shares are paid first, then the rest goes by the member's route, else by the by-law
    `dividend_default_payout_route`, else it stays payable.
  - Unpaid shares are compulsory ones, whichever product earned the dividend: that product if it is
    compulsory, else that of the member's oldest open compulsory account, else the compulsory
    product in force that asks the most, whose account is opened in the member's home branch.
  - `SAVINGS` and `CASH` are served by the module that keeps them, through the port
    `DividendPayout`. Until one does, that money stays payable. `CASH` is served since #583
    (`DividendCashPayout`): it asks the payments module for a payout to the member.
  - What cannot go its way (no such module, the ownership cap, a member who is leaving, a closed
    account) stays payable, is listed, and is tried again when the payout is asked for again. It
    holds no other member up. An allocation of which nothing was paid stays `POSTED`, so a dividend
    nobody was paid out of can still be reversed (S21); `ROUTED` with `PAYABLE` means that its
    unpaid shares were paid and the rest is owed.
  - A payout draws on the account the dividend was credited to. A product whose mapping set names
    another `MEMBER_PAYABLE` since is refused, or the society would go on owing what it has paid.
  - The dividend was posted at the institution's level and becomes shares in the account's branch,
    so `MEMBER_PAYABLE` is right for the whole society but not for one branch.

### S10. Account roles

`AccountRole` gains `DIVIDEND_RESERVE` (`EQUITY`) and `MEMBER_PAYABLE` (`LIABILITY`) as constants,
with no migration. Existing roles cover the rest:

| Event | Debit | Credit |
| --- | --- | --- |
| `SHARE_CONTRIBUTION` | `CLEARING` | `SHARE_CAPITAL` |
| `SHARE_TRANSFER` | `SHARE_CAPITAL` | `SHARE_CAPITAL` |
| `SHARE_REFUND` | `SHARE_CAPITAL` | `MEMBER_PAYABLE` |
| `SHARE_OFFSET_PRINCIPAL` | `SHARE_CAPITAL` | `PRINCIPAL` |
| `SHARE_OFFSET_INTEREST` | `SHARE_CAPITAL` | `INTEREST_RECEIVABLE` |
| `SHARE_OFFSET_FEES` | `SHARE_CAPITAL` | `FEES_RECEIVABLE` |
| `DIVIDEND_DECLARATION` | `DIVIDEND_RESERVE` | `MEMBER_PAYABLE`, `TAX_PAYABLE` |
| `DIVIDEND_REINVESTMENT` | `MEMBER_PAYABLE` | `SHARE_CAPITAL` |
| `DIVIDEND_PAYOUT` | `MEMBER_PAYABLE` | `PAYOUTS_CLEARING` |

An offset may pay any part of the debt (O15); the loans module says how its amount divides. The
ledger has no line of zero and a rule posts all of its lines, so each part above zero is its own
event and posting (#558).

The rules are tenant data: each tenant approves its own posting rules and mapping set. A product
version is refused until its set covers the events its terms allow
(`AccountMappingSets.requireCovers`). `SHARE_REFUND` is needed only for `AT_EXIT`, which no pack
allows and no act posts (S1), and
the three offset events for every product, because any share may be set off at exit.
`DIVIDEND_DECLARATION` and `DIVIDEND_TAX` are checked when a dividend is submitted and approved, not
here. The declaration debits `DIVIDEND_RESERVE` and credits `MEMBER_PAYABLE`; the tax debits
`MEMBER_PAYABLE` and credits `TAX_PAYABLE`. Dues are credited by the dues provider's own
event. `DIVIDEND_REINVESTMENT` (#564) turns a payable into shares; it is checked when a payout is
asked for, for each product that has such an account.

An event states its amount as the fact `SHARE_CAPITAL`. A transfer states two, `SHARE_CAPITAL_OUT`
for the debit and `SHARE_CAPITAL_IN` for the credit, because each belongs to its own account and
branch (S17). An offset's events state `SHARE_CAPITAL` for the debit and `LOAN_PAID` for the credit,
for the same reason.

### S11. Versions follow the by-law shape

A version is proposed whole, then approved, rejected or withdrawn, and superseded by the next, as
`V53`, `V63` and the by-laws do. A first version starts on or after the business date and a
successor strictly after it, checked at proposal and approval, so a par value cannot change for a
date already passed. `share_product` holds only what never changes (code, name, class, currency) and
has no status: a product can be used while one of its versions is in force, as a posting rule
resolves (this drops the epic's `status` column).

### S12. Order of locks

In this order (refresh):

1. the members, through `MemberStandings.lockForAct`, in ascending id. Its contract is to be called
   before any lock of the product's own;
2. the caller's own row (a transfer, an offset, a declaration);
3. the share total;
4. the accounts, in ascending id;
5. the posting's own locks.

A dividend's payout (#564) locks the declaration before the member, which keeps two payouts of one
dividend apart. No act that holds a member's lock takes a declaration's, so the two never wait for
each other.

A decision that names only a transfer or an offset reads that row without a lock to learn its
members, locks them, then locks the row and reads it again. An exit already holds its member row.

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

### S15. Build-up counts from the first payment (amends D7, W3, #560; refresh)

The epic counts milestones from admission. The Act counts the 24 months "from the date of payment
of the initial shares", and asks for half of the required shares before a member exercises a
member's rights. So:

- the half is due from admission, and the balance by the first payment plus the by-laws' months
  (S8);
- the first payment is the earliest movement into the member's compulsory accounts, an `OPENING`
  one included. A migrated member's real date may be earlier, so an opening line may state it
  (`share_opening_line.first_paid_on`);
- a member who never paid has no account and would be missed by a query over balances. #560 adds a
  paged port to `member`'s base package that lists admitted members, and treats one with no
  compulsory account as behind. For that member the months run from admission: counting from a
  payment that never came would leave the longest debtor out for good;
- the flag informs. Which rights a member below the half loses (voting, borrowing) is for the module
  that grants the right, as the epic says.

"Required shares" is read as the minimum of S4, the higher of the by-law and the product version.

### S16. Only an admitted member holds shares (amends D8, #554, #556; refresh)

D8 lets shares go to an approved applicant. `MemberStandings` answers `NOT_ADMITTED` for every
application, whatever its state, and an approved applicant may still withdraw, which would leave a
person who never joined owning capital. So a transfer may be **requested** for an applicant, and is
**approved** only once they are admitted; until then the approval is refused and the request waits.
Kenya's Rules r.10 permits transfer to an approved applicant and does not require it. See O9.

A contribution is accepted from an `ACTIVE`, `DORMANT` or `SUSPENDED` member, and refused for
`NOT_ADMITTED`, `EXITING` and `EXITED` (W1). An overdue KYC review does not refuse one.

### S17. An account stays in the branch it opened in (amends D8; refresh)

`share_account.branch_id` is the home branch when the account opened, and every posting on the
account is in that branch, so the sub-ledger and the ledger agree per branch as well as per tenant.
A later change of home branch (#545) does not move the account (O10, decided). Reads are
target-aware on the account's branch.

A transfer between accounts of two branches is one posting with one journal per branch (`V70`), so
"one journal" in D8 means one posting. Each movement names its own branch's journal. The checker
then also needs `journal.post_inter_branch` at the transferor's branch, and the tenant needs an
`INTER_BRANCH` account.

### S18. Reasons are erasable, amounts are not (refresh)

ADR 0062 asks every table that holds a member's personal data to add an eraser and join the access
export, but both ports are internal to `member`. A reason typed on a reversal, a transfer or an
offset can name a person. #554 moves the two ports to `member`'s base package, adds the member's
accounts and movements to the export, and overwrites the reasons with a fixed text on erasure. The
movement stays otherwise insert-only: its one updatable column is `reason`.

### S19. A tenant switches each second person on or off (amends D5, D8; owner, 2026-12-25)

The owner's rule: every act that needs a checker sits behind a tenant setting, and a tenant turns on
the ones it wants. It follows [ADR 0032](0032-per-tenant-maker-checker-switches.md), and is meant
for the whole platform; for now only this epic applies it.

- **On**, the person who asked may not approve. **Off**, they may, if they hold the approval
  permission. The approval step, its permission and every other check stay.
- **Amended by the owner, 2026-12-26.** The reversal's switch is a declared switch like the others,
  on by default; it was off by default and one person could change it. A stored `false`, which no
  second person had approved, is closed by `V112`.
- An approval that relied on a switch being off is a **self-approval**: its audit row is `HIGH` with
  `selfApproved = true`, and the row it decides stores `self_approved`, which a `CHECK` holds to the
  two actors. So the database still refuses a self-approval that does not say what it is.
- A rejection is never the asker's own, whatever the switch says: they withdraw.
- Every switch here is a declared switch of
  [ADR 0066](0066-a-tenant-switch-for-every-maker-checker-decision.md): turning it off is a request
  that a second person approves, and turning it on again is immediate. Every change is audited
  `HIGH` and takes the organisation row lock that an approval reads the switch under.

| Setting | Act | Default | Added by |
| --- | --- | --- | --- |
| `require_maker_checker_for_share_products` | A product's terms | on | #553 |
| `require_maker_checker_for_share_reversals` | The reversal of a movement | on | #554 |
| `require_maker_checker_for_share_transfers` | A transfer | on | #556 |
| `require_maker_checker_for_share_offsets` | An offset or a seizure | on | #558 |
| `require_maker_checker_for_dividends` | A declaration, and its reversal | on | #562 |

**The reversal differs.** On, it is a request that a second person approves. Off, it is one step
with a reason, by anyone who holds `share_movement.reverse`, and always a `HIGH` audit row. Either
way the person who posted the movement never reverses it: accounting refuses that for every journal
(`JournalReversalService`), and this epic does not change it. Accounting also asks the reverser for
`journal.reverse`, for their amount limit, and to work in the account's branch.

A share journal is reversed only through `shares`: the module declares itself a
`JournalReversalOwner`, so the accountant's own route refuses it
(`accounting.module_journal_not_reversible`). Reversed in accounting alone, the journal would leave
the member's balance and the tenant's switch behind.

A contribution needs no checker: one person posts it. An opening batch keeps accounting's own second
person.

### S20. A transfer names the committee's minute (#556; owner, 2026-12-25)

Kenya's Rules r.10 asks for the committee's approval. In both markets, an approval states the
committee's minute reference and its date, whoever approves.

Both rules of a transfer are pack values, so a change of law is a new pack version, not code:

- `share_transfer_allowed` says whether a member may transfer shares at all. It is `true` in both
  markets.
- `share_transfer_min_holding_months` says how long shares are held first: `24` in Tanzania
  (s.45(2)(a)), `0` in Kenya, where no such rule was found. What a member may transfer is the lowest
  balance of the account over that period. An imported balance counts from its `first_paid_on`.

**Tanzania's default** is the Act's general rule: two years' holding, to an admitted member (S16),
approved with the committee's minute. It rests on s.45(2) and (3), which s.45(4) displaces for a
SACCO, though no text read states the procedure it sends a SACCO to. Paragraph (c) of s.45(2), read
literally, would allow a transfer only from someone who no longer qualifies as a member. It is not
adopted, because subsection (2) does not bind a SACCO; `share_transfer_allowed` switches transfers
off if TCDC reads it otherwise. By-laws may be stricter than a pack value, never looser.

### S21. How a dividend is shared out (amends S6, D10; owner, 2026-12-25)

- **A rate for each product.** A declaration states one rate per share product, applied to the
  amount paid. The total is what the computation gives, and may not pass the appropriation's
  dividend total.
- **Who earns** is the by-law `dividend_eligibility`: `HOLDER_AT_YEAR_END`, or `HELD_DURING_YEAR`,
  which also pays people who left during the year (to `MEMBER_PAYABLE`). Under the year-end basis
  both give the same people.
- **The weighted average** uses the 12 month-end balances. A year whose twelve months are not all in
  the system is refused, and that year uses the year-end balance.
- **Rounding** is down to the minor unit, for each account. What is left stays in the reserve.
- **Unpaid required shares** come out of the dividend only where the by-law
  `dividend_deducts_share_arrears` is `true`; the amount becomes shares. Otherwise only tax and dues
  reduce it. The by-law is read at the approval, "unpaid" is what the build-up rules call behind
  (S8), and the amount stays in `MEMBER_PAYABLE` until the payout turns it into shares (S9).
- **The tax** is rounded half up to the minor unit, for each account.
- **A posted dividend can be reversed whole**, with a reason, until the first member is paid out.
  After that it is final. The reversal takes `dividend.approve` and `journal.reverse`; accounting
  never lets the approver, who posted it, reverse it, and the makers are refused while
  `require_maker_checker_for_dividends` is on.
- **A non-resident member** is taxed at the resident rate, because the register does not record tax
  residence. That is a go-live limit for a society with members abroad.

### S22. An account's number and states (#554; owner, 2026-12-25)

The number is the member's number, a hyphen and the product's code, such as `000123-ORD`. A product
code therefore has no hyphen and at most 20 characters, so the parts can always be told apart. An
account is `OPEN` or `CLOSED`; the epic's `FROZEN` is dropped, because no act sets it.

## Pack keys

Added to the catalogue by the issue that first reads them. All use existing value types, so none
needs a migration. **None is published by a migration**: two platform people publish them as a new
pack version (ADR 0060). A key without a value refuses the act that needs it.

| Key | Type | Tanzania | Kenya | Added by |
| --- | --- | --- | --- | --- |
| `share_refund_allowed` | `BOOLEAN` | `false` (owner decision 26-12-2026; Act s.76(2) would allow it from a fund) | `false` (LN 95 reg 21(3); LN 82 reg 22(2)) | #553 |
| `compulsory_shares_seizable` | `BOOLEAN` | `false` (owner decision, epic) | `false` (owner decision, epic) | #553 |
| `share_terms_increase_requires_approval` | `BOOLEAN` | `false` (owner decision, O8) | Non-deposit-taking `true` (LN 82 reg 21(2)); deposit-taking `false` (owner decision, O8) | #553 |
| `max_share_ownership_percent` | `PERCENT` | `20` (Act s.45(1)) | `20` (Act s.15) | #554 |
| `share_transfer_allowed` | `BOOLEAN` | `true` (Act s.45(2); S20) | `true` (Rules r.10) | #556 |
| `share_transfer_min_holding_months` | `INTEGER` | `24` (Act s.45(2)(a)) | `0` (owner decision to confirm: no rule found) | #556 |
| `share_offset_notice_days` | `INTEGER` | `14` (owner decision, O8) | `14` (Rules r.30) | #558 |
| `dividend_allowed_bases` | `ENUM` list | `YEAR_END_BALANCE`, `WEIGHTED_AVERAGE` (owner decision, O8) | The same (owner decision, O8) | #559 |
| `share_buildup_initial_percent` | `PERCENT` | `50` (Act s.41(1)) | none | #560 |
| `share_buildup_months` | `INTEGER` | `24` (Act s.41(2)) | none | #560 |
| `dividend_requires_regulator_approval` | `BOOLEAN` | `true` (GN 675 reg 22(2)(d)) | `false`: no such rule found | #562 |
| `dividend_withholding_tax_percent` | `PERCENT` | `10` (Cap. 332, First Schedule) | `5` (Cap. 470, Third Schedule) | #562 |

An unverified value is left out of the packs until its text is read (O7). A value the owner decided
is published citing `owner decision 23-12-2026`. The two tax rates are published only once a tax
adviser confirms them (O6).

**By-law keys:** `minimum_share_capital` (money, #553), `dividend_basis` (`YEAR_END_BALANCE` or
`WEIGHTED_AVERAGE`, #559), `dividend_eligibility` (#559), `share_buildup_months` (integer, #560),
`dividend_deducts_share_arrears` (boolean, #562) and `dividend_default_payout_route` (#564). A
version may leave any of these out, unlike E2's four: tenants are in use, and a new required key
would refuse their pending by-laws and every proposal from a client that does not know it. What
needs a value that is not stated refuses with `member.bylaw_parameter_missing`, so a tenant states
the key before its first compulsory share product.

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
| `dividend.prepare` | mutation | `MEDIUM` | `dividend.view` | #559 |
| `dividend.approve` | mutation | `HIGH` | `dividend.view` | #562 |

A `HIGH` code must have an audited call site in the change that seeds it, or
`HighRiskOperationAuditCoverageTests` fails; `dividend.approve` therefore comes with the approval
itself (#562), not with the draft. #557 and #563 reuse accounting's opening-batch permissions.

## Changes to the issues

| Issue | Change |
| --- | --- |
| #554 | Owns the cap check and `share_capital_total` (S2); accounts for admitted members only (S16); opens `member`'s eraser and export ports (S18); a reversal request beside the one-step reversal (S19) |
| #555 | Keeps the contribution route and port; the race test covers two products |
| #557 | One migration: `share_opening_line`; adds the opening callbacks to accounting (S7) |
| #559 | Its migration also widens the appropriation line kind (S6); a rate per product (S21) |
| #562 | Its approval has a way back until the first payout (S21) |
| #556 | An applicant's transfer waits for admission (S16); two branches need `journal.post_inter_branch` (S17); the minute, `share_transfer_allowed` and `share_transfer_min_holding_months` (S20) |
| #560 | Two scalar keys, no stored flag (S8); counts from the first payment and adds two ports to `member` (S15) |
| #561 | No refund in either market: the exit waits for transfers and offsets, and the nominees' parts are worked out for staff (S1). Two waivers in the transfer's rules |
| #563 | Loads a file into the draft opening batch; no table, no job and no approval of its own (S7) |

With the cap in #554, #556 and #563 need no link to #555.

**What can start** (2026-12-26): #547 (exit) and #549 (member import) are merged, so nothing outside
this epic blocks #561, #563 or #565.

## Owner decisions

O1 to O8 were decided on 2026-12-23: the recommendation in every row, so A for O1 to O7 and B for
O8. O9 to O25 were decided on 2026-12-25. The table shows the options of O1 to O10 and only the
answer of O11 to O25.

Two confirmations are still to come from outside, and neither blocks building: SASRA on O5, before a
Kenyan tenant uses such a transfer, and a tax adviser on O6, before the rates are published.

| # | Question | Options | Recommendation |
| --- | --- | --- | --- |
| O1 | Kenya forbids refunds. What happens to an exiting member's shares? | A: the exit waits until they are transferred or set off. B: the member exits and the shares stay in a holding account. C: refund anyway | A. B leaves a non-member owning capital; C breaks LN 95 and LN 82 |
| O2 | Tanzania's refund must come from a share transfer fund | A: require it, designed in #561. B: refund from share capital directly | A on 2026-12-23; replaced on 2026-12-26: no refund at all (S1) |
| O3 | A new society cannot meet the 20% cap | A: a holding up to the by-law minimum never breaches. B: start the cap after a number of members. C: always enforce | A: it needs no extra setting, and stops as soon as members hold more than the minimum |
| O4 | A member that is a co-operative society is exempt in law | A: apply the cap to everyone for now. B: add a society flag to the member register | A: stricter than the law, and safe. Revisit when a tenant has one |
| O5 | Kenyan transfers by a member who is *not* leaving | A: allow with approval (Rules r.10). B: only at exit (the narrow reading of LN 95 reg 21(3)) | A, and ask SASRA to confirm |
| O6 | Withholding tax: Tanzania 10%, Kenya 5% | A: accept as read, confirm with a tax adviser before publishing. B: keep the epic's 15% for Kenya | A |
| O7 | Tanzania's 50% and 24 months have no instrument read | A: leave out until TCDC's text is supplied. B: publish as an owner decision | A: monitoring is then off for Tanzania until the value exists. **Settled on 2026-12-25:** the Act's s.41 is the instrument, so both values may be published |
| O8 | Notice before a set-off in Tanzania; which dividend bases; approval to raise share terms in Tanzania and for deposit-taking Kenya | A: decide each before its issue publishes. B: adopt 14 days, both bases, and `false` as owner decisions | B: each is a safe, ordinary value, and unblocks product approval |
| O9 | May an approved applicant hold shares before admission? | A: no, the transfer waits for admission. B: yes, as the epic says, with a new port that tells an approved applicant apart, and a way back if they withdraw | A: no non-member ever owns capital, and admission is one step away |
| O10 | A member changes home branch. What happens to the share account? | A: it stays in the branch it opened in. B: it moves, with an inter-branch posting of the balance | A for now: no money moves and both ledgers agree. B can be added later without changing data |

| # | Question | Decided |
| --- | --- | --- |
| O11 | How is a wrong movement reversed? | By request and approval, or in one step, audited `HIGH`, where the tenant switched the second person off (S19, amended 2026-12-26) |
| O12 | How is an account numbered? | Member number and product code (S22) |
| O13 | What shows the committee's approval of a transfer? | A minute reference and date on every transfer (S20) |
| O14 | Tanzanian transfers without the prescribed procedure? | Built from the published Act, as pack values (S20); the owner's later answer replaces "kept off" |
| O15 | Which parts of a debt may an offset pay? | Principal, interest and fees (S10) |
| O16 | Who earns a dividend? | The by-laws decide (S21) |
| O17 | One dividend rate? | A rate for each product (S21) |
| O18 | The weighted average for a year partly in the system? | Refused for that year (S21) |
| O19 | What is left after rounding? | Rounded down; it stays in the reserve (S21) |
| O20 | A dividend posted in error? | Reversed whole until the first payout (S21) |
| O21 | Unpaid required shares? | The by-laws decide whether a dividend pays them (S21) |
| O22 | Members who live abroad? | The resident rate, recorded as a limit (S21) |
| O23 | How long is the build-up? | The by-laws, within the legal limit (S8) |
| O24 | What does a refund do to Tanzania's fund? | Not applicable since 2026-12-26: there is no refund and no fund (S1) |
| O25 | Who builds #547 and #549? | This epic's work does, when #561 and #563 need them |
| O26 | Voluntary shares a member can withdraw (GN 496 reg 61(2))? | No (owner, 2026-12-25): shares are never withdrawn, in either market |
| O27 | May shares be refunded at exit, in either market? | No (2026-12-26). They are transferred or set off; the exit waits (S1) |
| O28 | How do a dead member's shares reach the nominees? | One ordinary transfer each; the system works out each part (S1) |
| O29 | Does an imported file of opening shares need its own approval? | No (2026-12-26). The opening balance's second person approves the figures (S7) |

## Consequences

- One new module, thirteen tables, and small additive changes to `accounting`, `member` and
  `regulatory`.
- A product version is refused while a value its terms need is missing: a pack key of #553 for a
  refund at exit, seizable compulsory shares or raised terms, and the by-law
  `minimum_share_capital` for any compulsory product. That is fail-closed on purpose.
- E0's sign-off condition applies: no share posting in production until it is met.
- #554 builds on the real `MemberStandings` (#546), which is on `main`.
