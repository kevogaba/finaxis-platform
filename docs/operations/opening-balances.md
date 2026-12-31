# Opening balances (runbook)

This runbook covers opening a tenant's books at go-live: the batch, the two people who act on it,
the CSV import, the checks an operator runs, and the one way back, a reversal before trading.
The design is ADR 0061 (D4, W3, B4, B5, A8); the API is `docs/api/foundation-api.md` ("Opening
balances (#520)"); the permissions and their separation are `docs/security/accounting-
authorization.md`
("Opening balances (#520)"); the audit rows are `docs/architecture/audit-logging.md`.

## Before the first batch

1. **The fiscal calendar must cover the opening date.** The batch's date defaults to the business
   date minus one day, and it must be strictly before the business date. The period holding that
   date must exist and be `OPEN`. If go-live is 1 January, create a stub fiscal year ending on the
   day before go-live, so that the calendar has a period for the opening date.
2. **The chart must hold what the batch touches.** Every line names an `ACTIVE`, postable account
   that admits the `OPENING` entry type. A control account (receivables, payables, or any class
   with a sub-ledger) is refused until the owning product module has implemented its
   `OpeningSubledgerDetail` provider (ADR 0061 B5). Share capital has one (#557): the batch's
   `SHARE_CAPITAL` line in each branch must equal the members' lines of the batch, which its maker
   states ([`opening-member-shares.md`](opening-member-shares.md)), and a reversal is refused once a
   member holds less than the batch gave them. Cash in tills and vaults (`TELLER_CASH`) has one too
   (#574): count it before the batch, see [`opening-till-cash.md`](opening-till-cash.md). So have
   members' deposits and savings (`MEMBER_DEPOSITS` and `SAVINGS_DEPOSITS`, #591), see
   [`opening-member-deposits.md`](opening-member-deposits.md), and the loans that are running
   (`LOAN_PRINCIPAL` and `ACCRUED_INTEREST_RECEIVABLE`, #618), see
   [`opening-loans.md`](opening-loans.md). No other control class can be opened yet.
3. **A multi-branch batch needs the tenant's `INTER_BRANCH` account.** The batch's lines span more
   than one branch, head office counting as one. Each branch may net to any amount: the engine posts
   a balancing line for a branch whose net is not zero on the `INTER_BRANCH` account. Without that
   account, submission refuses with `accounting.inter_branch_account_missing`. The account must be
   on the chart before the batch is prepared.
4. **The functional currency is fixed.** A foreign line needs its exchange rate. An empty rate is
   one, which is the functional currency only. A residue under half a minor unit posts as one
   `FX_ROUNDING` line; a larger residue is refused at submission.
5. **No other journal may exist for the tenant.** A batch is refused once any other journal exists
   (`accounting.opening_after_first_journal`, 409), and it is judged again at approval. Open the
   books before the first ordinary posting. The same refusal stops a reversal of the batch.
6. **A legacy balance on `FX_ROUNDING` cannot be opened in general.** The rounding bound judges the
   batch's `FX_ROUNDING` line against its other lines, so only a residue under half a minor unit
   passes. Open each balance on the account it belongs to.

**Accounts that must stay empty on the seeded Tanzanian chart (#525).** Put no opening balance on
`100010`, `100011`, `100012` (loans by term), `200016`, `200017`, `200018`, `200019` (savings by
type) or `300006` (voluntary share capital). The loans, savings or shares such a balance stands for
belong on the control accounts `100902`, `200901` and `300005`, and would be counted twice once
products post there. Nothing in code refuses it. If it happens before any other journal is posted,
reverse the batch (below) and prepare a correct one. After that, move the balance off by manual
journal: these eight accounts allow it. A manual journal cannot post to a control account, so it
cannot move the balance onto one.

## The roles

| Act | Who | Permission |
| --- | --- | --- |
| Create, amend, replace lines, import, submit, withdraw | The maker, one person | `opening_balance.prepare` |
| Approve or reject | A second person, never the maker or the submitter | `opening_balance.approve` |
| Cancel a stranded draft | An administrator, break-glass, with a reason | `accounting_draft.cancel`, `opening_balance.view` |
| Reverse a posted batch | An administrator, break-glass, with a reason; never the approver | `opening_balance.reverse` |

No amount limit applies to an opening: `opening_balance.approve` alone authorises it.

## Preparing a batch

1. `POST /api/v1/accounting/opening-balances` creates the `DRAFT`. Its body may name the date and
   description. The response carries the `row_version` the next act must echo.
2. Fill the lines in one of two ways:
   - `PUT .../{id}/lines` with the lines as JSON (1 to 2,000 lines); or
   - `POST .../{id}/import` with a CSV in the `csv` field.
3. The CSV's first line is exactly
   `account_code,branch_code,currency,direction,amount,exchange_rate,subledger_item_count`.
   An empty `branch_code` is head office, and an empty rate is one. A double quote anywhere is
   refused, so the file has no quoted fields. The file may begin with a byte-order mark and may use
   CRLF line endings. Row 1 is the header. Any row error refuses the whole file, and the error names
   the row numbers and the codes, never the cell. The lines stored from a file are numbered from 1
   without the header, so stored line `n` is CSV row `n + 1`. A later refusal at submission or
   approval (`Row n`) names the stored line, not the CSV row.
4. Check the totals on `GET .../{id}`: `total_debit` must equal `total_credit`, in the functional
   currency. Re-read the batch if the `row_version` has moved.
5. `GET .../{id}/readiness` lists everything a submission would refuse, so the maker corrects it all
   at once. It changes nothing.
6. `POST .../{id}/submit` by the maker. The batch is judged now, and a refusal leaves it a `DRAFT`.

## Approving

1. A second person calls `POST .../{id}/approve`. The approval posts one `OPENING` journal per
   branch, dated the batch's `opening_date`, and the batch becomes `POSTED`. The response lists the
   journals (`journal_entry_id`, `entry_number`, `branch_id`).
2. The approval is one `SERIALIZABLE` transaction under the batch's lock. A refused approval posts
   nothing and consumes no journal number.
3. If the checker rejects instead, `POST .../{id}/reject` requires a reason and returns the batch to
   `DRAFT`. The maker amends and resubmits.
4. While it waits, the maker may take it back with `POST .../{id}/withdraw`. It is a `DRAFT` again.

## Checks after approval

Run these on the trial balance (`GET /api/v1/accounting/reports/trial-balance`) for the opening
date:

- total debits equal total credits, for the tenant and for each branch;
- each opening account's closing balance equals the batch's line for it, in its own currency and in
  the functional currency;
- the `OPENING` journals are the only journals on the opening date, and `GET .../{id}` shows
  `status = POSTED` with the journal ids.

A difference is an accounting question, not a retry: reverse the batch (below) and prepare it
again. Do not edit posted journals.

## Reversing before trading

Reversal is the only way back, and it is for use before the tenant trades.

1. An administrator calls `POST .../{id}/reverse` with a reason of 1 to 500 characters. The
   approver of the batch may not reverse it (`accounting.opening_batch_self_reversal`, 403).
2. The reversal posts a `REVERSAL` journal for each opening journal, using the break-glass waiver
   that only this path has. The batch becomes `REVERSED`.
3. The generic reversal route refuses an `OPENING` journal on its own
   (`accounting.opening_journal_not_reversible`). Reverse the whole batch.
4. After reversal the batch is `REVERSED` and a new batch may be prepared for the same tenant.

Reversal is refused (`accounting.opening_after_first_journal`, 409) once the tenant holds any
journal that is not an opening: an ordinary, manual or year-end journal. There is no reversal after
trading. Correct an error in the opening with ordinary manual journals (ADR 0061 W3).

## Stranded drafts

If a maker leaves the company with a `DRAFT` open, the tenant cannot prepare another batch until
the draft is gone (`accounting.opening_batch_exists`, 409). An administrator calls
`POST .../{id}/cancel-stranded` with a reason. The draft becomes `CANCELLED`.

## Audit

Every act writes one audit row: `opening_balance.create`, `.amend`, `.replace_lines`, `.submit`,
`.withdraw`, `.approve`, `.reject`, `.cancel`, `.cancel_stranded` and `.reverse`. Each row holds the
status and the posting date, plus the line count (`replace_lines`), the journal id (`approve`) or
the reason's length (`reject`, `cancel`, `cancel_stranded`, `reverse`). None holds an amount or the
reason's text. The configuration change log is not written: approval is not a configuration change
(ADR 0061 ruling 8).

## What this runbook does not cover

- Control-account openings of a class whose product module does not provide its
  `OpeningSubledgerDetail` yet (ADR 0061 B5); share capital's, the tills' and the deposits' do. The port's contract is in `docs/architecture/accounting-module-boundary.md`.
- A second opening for the same tenant. There is no route for one after a batch is `POSTED`, except
  by reversal.
