# Opening members' deposits and savings (runbook)

How a society that already holds members' deposits (BOSA) and savings (FOSA) brings them into
Finaxis (#591, ADR 0068 N14). It adds the members' accounts to the opening of the books in
[`opening-balances.md`](opening-balances.md); read that first, and
[`opening-member-shares.md`](opening-member-shares.md), which does the same for shares.

**The order matters.** A tenant has one posted opening batch, and it must be posted before any
other journal. Money left out of it cannot be opened later, so do not approve the batch, and do not
post an ordinary journal or a manual one, until every step below is done.

## Before the batch

1. **The market's deposit settings are published** for the tenant's regulatory pack
   ([`publish-deposit-keys.md`](publish-deposit-keys.md)).
2. **The chart holds both control accounts**, one of class `MEMBER_DEPOSITS` and one of class
   `SAVINGS_DEPOSITS` ([`bosa-control-account.md`](bosa-control-account.md)).
3. **The products exist** (`/api/v1/tenant/bosa-products`, `/api/v1/tenant/savings-products`).
   The opening needs the product only, so its terms may start later than the opening date, but for
   a fixed or call product, whose running term is held under them.
4. **The members are admitted.** An applicant, or a member who is leaving, has no account to open.

## The batch

1. Create the `DRAFT` batch and state its general-ledger lines as usual. In each branch the
   `MEMBER_DEPOSITS` line is one credit, the total of the BOSA deposits, and the
   `SAVINGS_DEPOSITS` line another, the total of the savings. If the old books owed savings
   accounts interest that was not paid yet, its total is one credit on the control account of
   class `ACCRUED_INTEREST_PAYABLE`.
2. As the same person, state what each account held, up to 500 accounts a call and one family at a
   time:

   ```http
   PUT /api/v1/deposits/bosa-openings/{opening_balance_batch_id}/lines

   {"lines": [{"member_id": "...", "bosa_product_id": "...", "amount": "48000.00",
               "monthly_amount": "2000.00"}]}
   ```

   ```http
   PUT /api/v1/deposits/savings-openings/{opening_balance_batch_id}/lines

   {"lines": [{"member_id": "...", "savings_product_id": "...", "amount": "1500.00",
               "old_account_number": "SAV-000417", "last_activity_on": "14-02-2026"}]}
   ```

   - The answer totals the family's whole detail by branch; `GET .../totals` reads it again later.
     An account counts in its member's home branch.
   - A member has one BOSA account of a product. They may have several savings accounts of one,
     told apart by the old account number, which names the line.
   - To correct an account, state it again. An amount of `0` takes it out.
   - One bad line refuses the whole call and names itself (`lines[1]`). Nothing of it is kept.
   - `monthly_amount` is what the member agreed to pay each month. It applies from the month of the
     day after the opening date. Books opened at a month's end start asking the next month.
   - `accrued_interest` is what the old books owed the savings account in interest, up to and with
     the opening date and to the cent. The daily interest goes on from it, and the first payment
     after the opening pays both.
   - `last_activity_on` is when the member last used the savings account, if known. Without it the
     opening date counts, so nobody turns dormant for want of history.

   **Or load a file for each family**, which finds members by their number and products by their
   code (#601):

   ```http
   POST /api/v1/deposits/bosa-openings/{opening_balance_batch_id}/import
   POST /api/v1/deposits/savings-openings/{opening_balance_batch_id}/import

   {"check_only": true, "csv": "member_number,product_code,amount,monthly_amount\n..."}
   ```

   - The file is CSV text whose first line is exactly the family's header, with at most 2,000 rows,
     plain numbers without thousands separators, dates as `dd-MM-yyyy` and no quotes. For BOSA the
     header is the one above. For savings it is
     `member_number,product_code,old_account_number,amount,last_activity_on,accrued_interest,rate_percent,placed_on,matures_on,instruction`,
     whose last four cells state the term of a fixed or call deposit and are empty for others.
   - Check it first with `check_only`. The answer lists every row at fault (`problems`) and what the
     file totals by branch (`file_totals`).
   - Then send it with `check_only` `false`. It loads whole or, if a row is at fault, not at all:
     read `loaded`. Send several files for more accounts. Sending a corrected file again replaces
     what it stated before.

   | Code | What to do |
   | --- | --- |
   | `header_invalid`, `no_rows`, `too_many_rows` | Correct the file; it was not read |
   | `column_count`, `quote_not_supported`, `value_missing` | Correct the row's form; a term states its rate and the day it was placed |
   | `amount_invalid`, `rate_invalid`, `date_invalid`, `old_number_invalid`, `instruction_invalid` | Correct the cell |
   | `member_unknown` | No admitted member who is staying has the number: admit them, or fix it |
   | `product_unknown` | The family has no product of the code |
   | `deposits.…` | The refusal the `lines` route gives the same line |

   **Loans that savings or deposits are pledged for** come with the loan books. Until then a
   pledged account shows no hold.
3. Read each family back with `GET .../lines`.
4. Submit. A branch whose detail and control line differ is refused.
5. A second person approves. The journals post, and every account opens with its balance, in one
   transaction. It is refused (`deposits.member_not_eligible`) once a member of the batch has asked
   to leave: return the batch and take their line out.

## After approval

- Each account shows its `OPENING` movement
  (`GET /api/v1/deposits/{bosa|savings}-accounts/{id}/movements`).
- **A children's savings account opens without its child.** Name the child with
  `PUT /api/v1/deposits/savings-accounts/{id}/details`; a target account's goal is stated the same
  way.
- An opening balance is not a contribution: it settles nothing a member owes for a month.
- The `accounting-proof-sweep` proves each family against its control account every day
  ([`accounting-proof-sweep.md`](accounting-proof-sweep.md)).
- A wrong batch is reversed whole, before any other journal, and prepared again. The reversal is
  refused once an account no longer has the money the batch gave it, or has it pledged. A
  `monthly_amount` it stated no longer holds; the one agreed before it does.

## Interest and fixed deposits

- Interest that was earned and not paid is stated as the line's `accrued_interest`, against the
  `ACCRUED_INTEREST_PAYABLE` line of the batch.
- A fixed or call deposit states the `term` it is in: its rate, the day it was placed and, if fixed,
  the day it ends and whether its interest is placed again with it (`ROLL_ALL`) or stays in the
  account (`ROLL_PRINCIPAL`). It goes on under that rate to that day. Its product needs approved
  terms first. A deposit that ends on or before the opening date is stated as ordinary savings.
- A member who wants the money moved or paid at the end says so once the account is open
  (`PUT /api/v1/deposits/savings-accounts/{id}/running-term/maturity`).
