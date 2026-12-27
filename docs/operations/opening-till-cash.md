# Opening the cash in the tills (runbook)

How a society that already keeps cash brings it into Finaxis (#574, ADR 0067 M10). It adds the cash
in the vaults and tills to the opening of the books in [`opening-balances.md`](opening-balances.md);
read that first.

**The order matters.** A tenant has one posted opening batch, and it is posted before any other
journal. Cash left out of it can only be brought in later as an excess, which is income, and that
is wrong for money the society already had.

## Before the batch

1. The chart holds one `ACTIVE` control account of class `TELLER_CASH`.
2. Each vault, and each till that holds cash, exists (`POST /api/v1/tills`).
3. One person for each opens a session and counts the cash
   (`POST /api/v1/till-sessions/{id}/count`). Finaxis expects nothing yet, so the whole count is an
   excess that waits. Give a reason such as "Opening cash".
4. **Do not approve that excess.** The approval of a till's difference posts it as cash over. The
   opening batch settles it instead.

It is simplest to put all cash in the vaults first and to count those alone.

## The batch

1. In each branch, state one debit on the `TELLER_CASH` account: the sum of what was counted there.
   `subledger_item_count`, when stated, is the number of tills counted.
2. Submit and approve the batch as usual. A line that is not the sum of the counts is refused
   (`accounting.opening_subledger_detail_mismatch`), and so is a batch with no such line while a
   count waits. Correct the count (resume and count again, on the same business date) or the line.
3. The approval makes each count its till's opening balance. Each person then closes their session;
   a teller's till is emptied into the vault first.

## Taking it back

Reversing the batch takes the cash back out of the tills. It is refused once a till holds something
else than the batch gave it (`payments.till_opening_cash_moved`). A count whose session is still
open then waits for the next batch. If the session was closed, open and count the till again.

## Checking

[`sql/teller-cash.sql`](sql/teller-cash.sql) returns no row when every till agrees with its
movements and each branch with the ledger. The daily sweep runs the same checks.
