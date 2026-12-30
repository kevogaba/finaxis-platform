# ADR 0067: Payments, Teller And Check-Off

## Status

**Accepted** (2026-12-27, #567, epic #566): the owner merged it. Decisions D1-D15,
workflows W1-W6 and the epic's seven open decisions (option A each) were signed off by the owner on
2026-12-17. They are recorded here unchanged, except where a design point below amends one and says
so. The [owner decisions](#owner-decisions) O1-O10 were made on 2026-12-26.

It is built by #568 to #583 (`V113` to `V124`, and `V137`). The column-level design is [the payment
schema](../database/payments-erd.md), which every E4 migration implements.

Date: 2026-12-26

Amends: [ADR 0038](0038-cob-readiness-and-approval-counts.md), whose readiness becomes a
gate with #582 (M14).

Builds on: ADR 0018 (atomic financial writes), ADR 0030 (gated reads, mutation implies view),
ADR 0060 (regulatory packs), ADR 0061 (account roles, inter-branch), ADR 0062 (member register and
by-laws), ADR 0063 (external calls and jobs), ADR 0064 (shares), ADR 0066 (a switch for every
maker-checker decision).

## Context

Members' money reaches a SACCO in cash, by bank, by mobile money, by cheque and from an employer's
payroll. Today an officer types each payment into the product it is for, and nothing compares what
was typed with what the bank received. E4 records the money once, splits it across what the member
owes, and proves every channel against the ledger each day. It has no live connection to a bank, a
mobile-money provider or a payroll: files and people carry the data, behind ports a later epic can
serve.

## Decisions from the epic

| # | Decision | Amended by |
| --- | --- | --- |
| D1 | Payments moves money; products own obligations. Module `payments` owns settlement accounts, receipts, payouts, tills, statements and check-off, and never posts a product's entries. | M1, M6 |
| D2 | Money passes through clearing accounts. A receipt debits settlement and credits `RECEIPTS_CLEARING`; each allocation posts its product's rule, which debits clearing. Payouts run the other way through `PAYOUTS_CLEARING`. A receipt's journals commit in one transaction, and a proof checks that clearing nets to zero. | M2, M3, M12 |
| D3 | One obligation port: it lists expected and due amounts, applies an allocation in the caller's transaction, and reverses one. | M1 |
| D4 | An explicit split wins; otherwise the by-law priority. Excess goes to default savings once E5 exists, until then to a refund payable. | M5, M6 |
| D5 | Unidentified money waits in `SUSPENSE`, ages against the pack's days, escalates, and is identified or refunded under maker-checker. | M8 |
| D6 | Nothing is credited or paid twice. | M7 |
| D7 | No live integrations; the ports are ready for them. | |
| D8 | Statement formats are profiles, not code: CSV column profiles, `camt.053` and MT940. One malformed line refuses the file. | M9 |
| D9 | Tills are the teller-cash sub-ledger, with one session per teller per business date, counted by denomination and closed under supervision. | M10, O5 |
| D10 | Teller limits are authority limits: `TELLER_RECEIPT`, `TELLER_PAYOUT`, `CASH_TRANSFER`. | M11 |
| D11 | End of day really blocks, with a two-person override. | M14, O6 |
| D12 | The reconciler is someone else. | M13 |
| D13 | Cheques clear before they count. | M12 |
| D14 | Check-off is a monthly cycle per employer. | M15, O2, O9 |
| D15 | Module `payments`; permission block `45000000-`. | M17 |

The seven open decisions, all option A: clearing accounts; by-law priority with an override per
receipt; excess to savings, else payable; CSV, `camt.053` and MT940; 2 and 7 days as pack values in
both markets; cheques are in E4; end of day blocks.

## Owner decisions

Made by the owner on 2026-12-26, each the recommended option.

| # | Question | Decision |
| --- | --- | --- |
| O1 | When must payments come through receipts? | A switch each SACCO turns on. Direct entry works until then; afterwards every payment comes through a receipt (M16). |
| O2 | The employer sends less than the list. | Staff mark who is unpaid, a second person approves, and everyone else is credited at once (M15). |
| O3 | An entrance fee is paid before admission. | It is held until admission (M6). |
| O4 | A statement shows money in that nobody recorded. | It is credited when the member number matches exactly, otherwise it goes to suspense (M8). |
| O5 | A member's cash takes a till over its limit. | The cash is accepted, then a transfer to the vault is required (M10). |
| O6 | Does the end-of-day block also stop moving the date by hand? | Yes, both (M14). |
| O7 | Where do a member's payout details come from? | They are saved on the member, encrypted, and changed with a second approval (M4). |
| O8 | How is a receipt entered by mistake undone? | A second person approves. Cash is undone only in the same open session (M7). |
| O9 | What does the deduction list ask for, for shares? | The balance spread over the months left; what is overdue is asked in full (M15). |
| O10 | How is E4 delivered? | Stacked pull requests, one branch for each sub-issue. |

## Market facts

The controls come from Kenya's draft *Guidelines on ICT for Regulated SACCOs* (SASRA), read in full
for this record. It is a draft, so its figures are pack values and not code. No Tanzanian text read
states a teller, float or reconciliation rule; the same controls apply there as good practice.

| Requirement | Clause | Handling |
| --- | --- | --- |
| Teller limits by user and branch, vault, counts, excess and shortage, end-of-day balancing | 3.e | M10, M11 |
| Employer profiles, schedules, remittance import, member-level matching by priority, variances | 6.a-d | M15 |
| A financial transaction log with the fields of Appendix 8 | 7.a | [Appendix 8](../database/payments-erd.md#sasra-appendix-8) |
| Suspense and clearing accounts reviewed | 7.d | M2, M8 |
| Daily reconciliation of every channel | 8.c, 11.5.1.a | M9, M13 |
| Unreconciled items resolved in 2 working days, escalated after 7 and reported to the Board | 11.5.1.b | M13 |
| The reconciler is independent of initiators and float managers | 11.5.1.c | M13 |
| Minimum and maximum float, top-ups and sweeps under maker-checker | 11.2.4.b, 11.5.2 | M10 |
| No double crediting or paying | 11.4.4.d | M7 |
| Nobody approves their own transaction | 12.a, 12.c | M18 |
| End of day blocks until tills, vault and channels are settled or carried forward with reasons; any override needs a second authoriser | 13.b | M14 |

Clause 13.b also wants no other user signed in when the day ends. The platform does not enforce
that: it closes the day to postings instead, which is what the clause protects.

### File formats

What could be read in public sources on 2026-12-26. None of it is a specification the platform may
rely on, so a tenant's profile is always checked against a real file before go-live.

| File | What was found | Status |
| --- | --- | --- |
| Kenyan mobile-money business statement | Receipt number, completion and initiation times, details, status, paid in, withdrawn, balance, reason type, other party, account number. Amounts use thousands separators, a charge is a line of its own, and a reversal is told by its reason type | Third-party description |
| Kenyan mobile-money bulk payment | Mobile number, optional document type and number, amount, purpose, name; at most 20,000 records; the uploader never approves | Provider's own guide |
| Tanzanian government-gateway bank statement | Control number, signed amount, currency, time, receipts, remarks, channel, account, provider code; XLS or CSV | Government template |
| Kenyan bank internet banking | One bank's manual: statements in CSV, XML and PDF; bulk files in the bank's own template | Bank's own manual |
| `camt.053`, MT940 | Published standards | Standard |
| Other Kenyan and Tanzanian banks; government and employer payroll files | No public layout was found | **Unverified**; the owner was asked for samples |

## Design points

### M1. The ports live in `common`, so nothing depends on `payments` (amends D1, D3)

If `payments` declared the obligation port, products would depend on it, while it depends on
`member`; and `shares` already declares `DividendPayout` for whoever pays cash. Both together make
a cycle, which Modulith refuses.

- `common::payments` declares `ObligationProvider` (implemented by each product, called by
  `payments`) and `PayoutDispatcher` (implemented by `payments`, called by each product). This
  follows `common::authority`. The ports carry ids, amounts and journal ids, never a type of
  accounting.
- `payments` depends on `accounting`, `member` and `regulatory::policy`, and on no product. An
  ArchUnit rule holds that, and that no product depends on `payments`.
- Each product serves its own side: `member` provides the entrance fee, `shares` the contribution,
  and `shares` implements its own `DividendPayout` by posting its debit and calling the dispatcher
  (#583).
- A provider trusts its caller. `payments` has authorised the act under `receipt.record`, so a
  teller does not need `share_movement.post`. The rule that only `payments` calls a provider is an
  ArchUnit rule too.

### M2. Every account is reached through an approved mapping set (settles D2)

A posting names an event, facts and a mapping set, never a GL account. So:

- Each settlement account names its own approved mapping set, whose `SETTLEMENT` role is that bank
  or float account. The GL account is copied onto the row at approval, and no two settlement
  accounts share one.
- The tenant names one more set for its tills and holdings (`payments_mapping_set_id`, chosen like
  `member_fee_mapping_set_id`).
- `AccountRole.CASH` starts to admit a control account, because `TELLER_CASH` is one. New roles,
  with no migration: `PAYOUTS_CLEARING`, `SUSPENSE` (admits a control account), `CASH_OVER_SHORT`
  and `TRANSIT`. `CLEARING` keeps its name and means receipts clearing, which `SHARE_CONTRIBUTION`
  already debits.
- The designations `RECEIPTS_CLEARING`, `PAYOUTS_CLEARING` and `CASH_OVER_SHORT` name the one
  account of each kind. A set is accepted here only if its roles resolve to the designated accounts,
  or money would clear in one account and be proven in another.

| Event | Debit | Credit |
| --- | --- | --- |
| `RECEIPT_RECORDED` | `SETTLEMENT` | `CLEARING` |
| `CASH_RECEIVED` | `CASH` | `CLEARING` |
| `CLEARING_MOVED` | `CLEARING` | `CLEARING` (another branch) |
| `EXCESS_HELD` | `CLEARING` | `MEMBER_PAYABLE` |
| `HELD_MONEY_APPLIED` | `MEMBER_PAYABLE` | `CLEARING` |
| `SUSPENSE_OPENED` | `CLEARING` | `SUSPENSE` |
| `SUSPENSE_RELEASED` | `SUSPENSE` | `CLEARING` |
| `SUSPENSE_REFUNDED` | `SUSPENSE` | `SETTLEMENT` |
| `HELD_MONEY_PAYOUT` | `MEMBER_PAYABLE` | `PAYOUTS_CLEARING` |
| `PAYOUT_ISSUED` | `PAYOUTS_CLEARING` | `SETTLEMENT` |
| `CASH_PAID` | `PAYOUTS_CLEARING` | `CASH` |
| `CASH_TRANSFERRED` | `CASH` | `CASH` (another till) |
| `TRANSFER_SENT` | `TRANSIT` | `SETTLEMENT` |
| `TRANSFER_RECEIVED` | `SETTLEMENT` | `TRANSIT` |
| `VAULT_CASH_SENT` | `TRANSIT` | `CASH` |
| `VAULT_CASH_RECEIVED` | `CASH` | `TRANSIT` |
| `CASH_OVER` | `CASH` | `CASH_OVER_SHORT` |
| `CASH_SHORT` | `CASH_OVER_SHORT` | `CASH` |
| `CHEQUE_BOUNCE_FEE` | `CLEARING` | `FEES` |

The posting rules are tenant data, as every product's are. An event with two facts states each with
its own till, account or branch, as a share transfer does (ADR 0064 S10).

### M3. Branches

A posting across branches is made from a branch, never from the head office's null branch
(`InterBranchGate`), and a journal's branch is the session's.

- Every settlement account belongs to a branch (often the head-office branch), and every till sits
  in one. A receipt is posted there.
- When an obligation is in another branch, `CLEARING_MOVED` moves its part to that branch first, so
  clearing nets to zero for each receipt **and** each branch. The product then posts in its own
  branch as it does today, under a context for that branch, which `payments` installs and removes.
- The person recording it needs `journal.post_inter_branch` at the settlement account's branch, as
  for every posting across branches, and the tenant needs an `INTER_BRANCH` account. Both are
  set-up steps. E4 adds no exception to the gate.

### M4. Payout details are the member's, held by `payments` (O7)

No member record holds a bank or mobile-money account today. `member_payout_account` holds them as
an envelope with a masked form for display. An addition or a change is proposed by one person and
approved by another; until then the old details stay in use. `payments` keeps the table because it
alone decrypts them, for a batch file. It registers a `TenantCiphertextSource`, a `MemberDataEraser`
and the access export (`MemberHoldings`). A payout copies the details in force when it is approved,
so a later change never redirects it.

### M5. Allocation

- An explicit split is applied exactly: every part names an obligation, no part exceeds what it can
  take, and one refusal rolls the receipt back.
- Without one, the engine asks every provider what is due and pays in the order of the optional
  by-law `payment_allocation_priority`, oldest due date first within a type, then by reference. The
  order is total, so the same inputs give the same split. Without the by-law the order is fees,
  loans, shares, deposits.
- What is left goes where the optional by-law `excess_money_route` says: `SAVINGS`, once a module
  provides it, or `PAYABLE`, which is also the default.
- A split by priority never fails on a product's own rule: a part a provider refuses for the
  member's own circumstances (the ownership cap, a closed account) becomes excess.
- The parts always sum to the receipt, exactly, in the currency's minor unit.

### M6. Money the society holds for a member (O3; amends D1, D4)

Excess, and money from an applicant, is credited to `MEMBER_PAYABLE` with the member as its
position. It is the one liability `payments` keeps itself.

- What `payments` holds for a member is the sum of its own rows (held, applied, paid out), read
  under the member's lock. A dividend left payable is `shares`' and is not counted.
- An `INTERNAL` receipt applies held money to obligations (`HELD_MONEY_APPLIED`), or a payout
  returns it (`HELD_MONEY_PAYOUT`).
- An applicant may pay before admission. The receipt names them, all of it is held, and admission
  takes the entrance fee from it in the admission's own transaction, through a port `member`
  declares. After the cut-over, admission asks for enough held money in place of a typed payment
  reference. If the application is rejected or withdrawn, the money is paid back.
- Held money, an open suspense resolution, an undecided payout and an uncleared cheque hold a
  member's exit (`MemberExitClearance`).

### M7. Duplicates and undoing (O8)

- A receipt is unique by settlement account and normalised external reference; cash by its session
  and slip number. A repeat with the same member, amount and split replays. One that differs is
  refused. A reversed receipt keeps its reference, so it never pays again.
- A posting is on the current business date. The bank's own date is stored as `value_date`, and
  nothing is backdated through E4.
- Reversal is asked for with a reason and approved by a second person. It undoes the allocations
  through their providers in reverse order, then the settlement journal, in one transaction. A
  provider that cannot undo its part (the shares have moved on) refuses the whole reversal.
- Cash is reversed only while the session that took it is `OPEN`. Later, the cash is in someone
  else's count: the correction is a payout.
- Money a statement proves did arrive cannot be reversed away. Reversing a **matched** receipt
  undoes the allocations and moves the money to suspense, to be identified again.
- Whoever posted a journal never reverses it. Accounting refuses that whatever a switch says.

### M8. Suspense and unrecorded money (O4)

- A statement line of money in that matches no receipt creates one, also when it repeats the
  reference of a payment another line matched: two lines are two payments. When the profile maps a
  column to the member number and the whole normalised value **equals** one admitted member's
  number, the receipt is theirs and is allocated by priority. Part of a value, a name or a phone
  number is never a match. Everything else opens a suspense item.
- The number is a claim by the payer. A wrong but valid number credits the wrong member, and it is
  undone as a matched receipt is (M7).
- A resolution names a member (and may state a split) or a refund, and is approved by a second
  person. An identified item returns to clearing (`SUSPENSE_RELEASED`) and is allocated in the same
  transaction. A refund is money the bank or provider sends back to a payer nobody knows, so it is
  not a payout: it posts `SUSPENSE_REFUNDED` and waits for its statement line.
- **As built (#579).** A statement is matched in the name of whoever uploaded it, each line in its
  own posting transaction. When a product, or a missing permission to post between branches, refuses
  a member's money, that money goes to suspense. A deposit equal to a transfer under way waits for
  the transfer, and one equal to a payout that failed is an exception, not a receipt.
- Items reconcile to the `SUSPENSE` control account through a `SubledgerProofProvider`.

### M9. Files

- A `file_profile` describes one layout: statement, payout batch, deduction schedule or remittance.
  It is tenant data and never changes; a new layout is a new profile. So an old import can always be
  read as it was. No profile names a provider in code, and the documentation gives worked examples.
- A statement profile states the delimiter, encoding, header, columns, date and number formats, how
  a direction is told (two columns, a sign, or a code), which statuses count, and which column holds
  the member number.
- A file is stored encrypted first and parsed by a job, at most 10 MiB and 150,000 lines (5 MiB and
  50,000 until `V137`), so one employer may have 98,000 people. A bad line
  refuses the file and is reported by line number and code, never by its text. XML is read with
  external entities and document types off.
- **Two lines may be the same.** A provider gives a payment and its charge one receipt number, and a
  bank may show two equal deposits with no reference. So a line is known by its account, date,
  direction, amount, normalised reference **and its occurrence** among equal lines of the file. An
  overlapping import skips what is known and keeps a genuine second one. This replaces the epic's
  "reference unique per account".
- A debit no payout or transfer explains (a bank charge) is an exception. It is resolved by naming
  the ordinary journal that records it: `payments` posts no expense.

### M10. Tills, vault and float (O5; amends D9)

- `till_movement` is the sub-ledger: every cash receipt, payout, transfer and variance is one signed
  row with its journal, and one service writes it and the till's balance. The epic had no table for
  it. The proof compares the tills with `TELLER_CASH` for each branch, and each till with its own
  movements.
- A vault is a till of kind `VAULT`, with sessions of its own, so "the vault is closed" means what
  "the till is closed" means.
- A till closes empty. Its cash is counted, any variance is approved and posted, the vault takes the
  cash, and then the session closes. So the tills close before the vault does.
- **A till over its limit** takes the member's cash. It then takes no further receipt until a
  transfer to the vault brings it to the limit. Payouts stay possible, since they lower it.
- A till-to-vault transfer is requested, approved, and posted once, when the destination confirms
  what it counted. Until then the cash is the sender's.
- A transfer to or from a bank or float account passes through `TRANSIT`: posted when sent and again
  when it arrives, which a statement line confirms. One that has not arrived by its expected date
  opens an exception.
- A float outside its minimum and maximum is shown on the account and warns in the readiness checks.
  No message is sent: no staff alert channel exists.

### M11. Above a teller's limit (amends D10)

`AuthorityLimits` answers for one actor and does not remember a second one. So a transaction above
the teller's limit is stored as a `teller_approval`: what was asked, decided by a person whose own
limit covers it, and used once, in the same session, for exactly that transaction. #578 therefore
needs a migration. With no limit configured the act proceeds, as everywhere (ADR 0060 Q11), and the
operations guide says to set limits first.

### M12. Cheques

- A cheque is received into a settlement account of kind `CHEQUE_CLEARING`. The receipt is
  `UNCLEARED` and its money stays in receipts clearing, so the clearing proof expects exactly the
  uncleared receipts there, and zero for every other receipt.
- When it clears, the money moves from cheque clearing to the bank through `TRANSIT`, and the
  receipt is allocated, in one transaction.
- When it bounces, the settlement journal is reversed. Nothing else was posted. The optional by-law
  `cheque_bounce_fee` is then due from the member: `payments` is the provider of that one
  obligation, and earns it when it is paid.
- An issued cheque belongs to a payout. It is cancelled only before it is presented, which reverses
  the issue.
- **As built (#580).** Clearing, bouncing and presenting are said by a person, or by an imported
  statement that shows the number and the amount. Whoever recorded a cheque does not bounce it, and
  whoever drew one does not cancel it: this has no switch. A cheque recorded in error costs no fee.
  An unpaid fee holds no exit. A cheque that comes back after it cleared is undone like any receipt.

### M13. Exceptions and independence (settles D12)

- The pack keys `reconciliation_resolve_days` (the draft's 2) and `reconciliation_escalate_days`
  (its 7) count business days, through a port `lifecycle` answers from its `BusinessCalendar`. They
  are in no pack version yet, and a platform pair publishes them. Without a value an item ages but
  is never late.
- A resolver is not the person who recorded, approved or imported what the item is about, nor the
  holder of the till, nor a person who moved that float since the last reconciliation.
- **As built (#579).** "Since the last reconciliation" is after the last day of the newest matched
  statement that ended before what the exception is about. Nothing is posted by settling one. A
  payout of another amount than its line is settled by a journal or accepted, never as undone.
- **Limit.** The platform does not know which staff user is also a member, so it cannot refuse a
  person who handles their own account.

### M14. The end-of-day gate (O6; amends ADR 0038)

- A module contributes its checks through a port in `common`, which `lifecycle` reads, for the same
  reason as M1. `payments` adds blocking checks: sessions closed and balanced, vault closed,
  clearing at zero except uncleared cheques, no transfer or batch undecided, no check-off being
  credited, statements due imported, and no suspense item or exception past its resolve days. The
  last two pass when carried forward with a reason.
- `cob/start` refuses while **any** blocking check fails, the existing ones included, and so does
  moving the date by hand while the day is `OPEN`. The scheduled advance already does. The checks
  are read again under the business-date row's lock. Every act that can make a blocking check fail
  takes that row `FOR SHARE` and needs an `OPEN` day: each payment act, and in accounting the
  submission of a manual journal, which today takes only its own header's lock (#582 adds the
  other). So nothing slips in after the check, and `cob/complete` checks nothing more. A new
  blocking check names the acts that can fail it, and they take the lock too.
- **Override.** One person asks, naming the reason; another authorises it for that business date and
  for the checks that failed then. A check that fails later is not covered. It needs a table, so
  #582 has a migration.
- A tenant that has no active till, settlement account or check-off cycle passes every payments
  check, so a SACCO that does not use E4 is not held up by it.
- **What changes for live tenants:** a journal waiting for approval, or a next day with no open
  period, now stops the day until it is settled or overridden. Until #582 it only advises. A manual
  journal is then submitted only while the day is `OPEN`; a draft is written and amended at any
  time.

### M15. Check-off (O2, O9)

- `member::check-off` returns member ids only. It gains the payroll number for one employer, for
  the export and the match, and no other module may use it. The number is matched by blind index.
- **The list.** Each provider says what to expect in the month. For shares it is what is overdue, in
  full, plus the balance divided by the months left to the by-laws' deadline, rounded up to the
  minor unit, the last month taking the rest. A member who left the employer is excluded and listed.
- **The money.** The employer's payment is one receipt, naming the employer. Each member's part is a
  `CHECK_OFF` receipt under it, so the parts can never exceed it.
- **An exact match** is credited without another approval. **A shortfall** is not: staff mark who is
  unpaid until the rest equals the payment, and a second person approves. The members left out
  become `SHORT` variances.
- Money for a payroll number nobody has goes to suspense. Money for a member who left, or more than
  expected, is theirs and is allocated as any receipt.
- Members are credited by a job, each in a transaction of their own, and it resumes where it
  stopped. One transaction for a thousand members would hold their rows for minutes and retry as a
  whole. The employer's money stays in clearing until the last is done, and the gate blocks until
  then. This amends W5.
- A closed cycle takes no more. A late payment belongs to the next one.
- **As built (#581).** The file and the payment are joined by a person, never guessed. Part of a
  member's line may stay unpaid, not only all of it. A month may have several files, one after
  another, each with its own payment. The second person is the tenant's switch
  `require_maker_checker_for_checkoff_shortfalls` (ADR 0066). A month closes once it is over and no
  file of it waits.

### M16. The cut-over (O1)

- The tenant setting `payments_through_receipts` is off until the SACCO turns it on. It cannot be
  turned off again: two ways in would mean two sets of references, and a payment could be credited
  twice.
- Turning it on is refused until a dry run of each product's event debits the designated clearing
  account, because until then its set may name a bank account there.
- From then on `POST /share-contributions` is refused, and admission takes its fee from held money.
  What was recorded before stays as it is.
- **As built (#583).** A by-law fee of zero, or a rule that debits the clearing account, makes the
  entrance fee ready; every share product in force must debit it too. An application then needs no
  proof of payment. Admission books one internal receipt from the member's held money: the fee
  first, whole or not at all, then what is left by the allocation order. The payout of a dividend
  has the reference `dividend-payout:<allocation>:<version>`, so one that failed can be paid again.

### M17. Module, BIAN and permissions (amends D15)

- BIAN 14.0.0 has no `PaymentOrder` and no `PaymentExecution`. The published names that fit are
  **Payment Order Initiation**, **Branch Currency Management**, **Account Reconciliation** and
  **Cheque Processing**, each checked on 2026-12-26 and each adapted.
- The permissions are listed in [the payment schema](../database/payments-erd.md#permissions). Only
  the administrators get them (`V23`'s rule), and a tenant composes its teller and reconciler roles.

### M18. Every second person has a switch (ADR 0066)

Each is on unless a tenant turns it off, which itself takes two people. Off, the person who asked
may approve if they hold the approval permission, and the row and a `HIGH` audit row say so.

| Setting `require_maker_checker_for_…` | Act | Added by |
| --- | --- | --- |
| `settlement_accounts` | A new settlement account | #568 |
| `cash_transfers` | A transfer between tills, vault, banks and floats | #570 |
| `till_variances` | An excess or a shortage | #574 |
| `payout_batches` | A payout or a batch file | #572 |
| `member_payout_accounts` | A member's payout details | #572 |
| `receipt_reversals` | Undoing a receipt | #573 |
| `suspense_resolutions` | Identifying or refunding suspense | #577 |
| `teller_limits` | A transaction above the teller's limit | #578 |
| `payment_exceptions` | The independence of the resolver | #579 |
| `checkoff_shortfalls` | Who is left unpaid | #581 |
| `end_of_day_overrides` | Overriding the end-of-day gate | #582 |

Turning off `payment_exceptions` or `end_of_day_overrides` departs from SASRA 11.5.1.c and 13.b, and
`teller_limits`, `payout_batches` and `receipt_reversals` from 12.a. The setting's own description
says so.

### M19. Order of locks

1. The members, in ascending id (`MemberStandings.lockForAct` or the member row).
2. The payment's own rows: the request being decided, then the session, then the till, tills in
   ascending id. A `teller_approval` is the exception: it is locked after the session and the till,
   and when a teller uses it, after the business date (#578).
3. The receipt, the payout, or the suspense item.
4. The product's own locks.
5. The business date and the posting's own locks.

A decision that names only its own row reads it without a lock to learn its members, locks them,
then locks the row and reads it again (ADR 0064 S12). A till's row is taken by every cash act on it,
and one teller works a till, so nothing else waits there.

## Sub-issues and migrations

The epic planned ten migrations and sixteen tables. The points above add nine tables, two migrations
(#578 and #582) and no sub-issue.

| Sub-issue | Migration creates |
| --- | --- |
| #568 | `file_profile`, `settlement_account`, three designations |
| #570 | `till`, `till_session`, `till_movement`, `cash_transfer` |
| #571 | `statement_import`, `statement_line` |
| #572 | `member_payout_account`, `payout_batch`, `payout_instruction` |
| #573 | `receipt`, `receipt_allocation`, `receipt_reversal` |
| #575 | `checkoff_cycle`, `checkoff_schedule_line` |
| #577 | `suspense_item`, `suspense_resolution` |
| #578 | `teller_approval` |
| #579 | `reconciliation_exception` |
| #580 | `cheque` |
| #581 | `checkoff_remittance`, `checkoff_remittance_line` |
| #582 | `day_end_carry_forward`, `business_date_override` |

#569, #574, #576, #583 and #584 have none. #583 connects the entrance fee, share contributions and
dividend payouts. Its share refunds are dropped, because shares are never refunded (ADR 0064 S1).

## Consequences

- One payment is recorded once, whatever it pays for, and each channel is compared with the ledger.
- A tenant has more to set up before it uses E4: designated accounts, mapping sets, posting rules,
  profiles, tills and roles. #584 ships the guide.
- Close of business can now be refused, for a reason the readiness list names.
- Live connections later implement `PayoutDispatcher`'s delivery and feed the receipt path. Nothing
  here assumes a file.

## Not covered

- Live mobile-money, bank or payroll connections; cards, USSD and agents.
- Printing, and messages to staff.
- Paying several currencies in one receipt. A settlement account is in the functional currency until
  a tenant needs another.
