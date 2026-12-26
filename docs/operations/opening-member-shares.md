# Opening members' shares (runbook)

How a society that already holds share capital brings it into Finaxis (#557, ADR 0064 S7). It adds
the members' shares to the opening of the books in [`opening-balances.md`](opening-balances.md);
read that first.

**The order matters.** A tenant has one posted opening batch, and it must be posted before any
other journal. Shares left out of it cannot be opened later, so do not approve the batch, and do
not post an ordinary journal or a manual one, until every step below is done.

## Before the batch

1. **The market's share settings are published** for the tenant's regulatory pack
   ([`publish-share-keys.md`](publish-share-keys.md)). This is a platform act, once for each pack.
2. **The by-laws state `minimum_share_capital`** if the product is compulsory. By-laws may leave the
   value out, and by-laws approved before #553 do, so such a society proposes a new version
   (`/api/v1/tenant/bylaws`) before its compulsory product can be approved.
3. **The chart holds the accounts.** One `ACTIVE` control account of class `SHARE_CAPITAL`, and an
   account for each other role the rules use.
4. **An approved account mapping set** maps the roles in the table below, and **an approved posting
   rule** exists for each event the product needs:

   | Event | Needed by | Debits | Credits |
   | --- | --- | --- | --- |
   | `SHARE_CONTRIBUTION` | Every product | `CLEARING` | `SHARE_CAPITAL` |
   | `SHARE_OFFSET_PRINCIPAL` | Every product | `SHARE_CAPITAL` | `PRINCIPAL` |
   | `SHARE_OFFSET_INTEREST` | Every product | `SHARE_CAPITAL` | `INTEREST_RECEIVABLE` |
   | `SHARE_OFFSET_FEES` | Every product | `SHARE_CAPITAL` | `FEES_RECEIVABLE` |
   | `SHARE_TRANSFER` | One whose shares may be transferred | `SHARE_CAPITAL` | `SHARE_CAPITAL` |

5. **The share product exists and its terms are approved** (`/api/v1/tenant/share-products`). The
   opening needs the product only, so its terms may start later than the opening date.
6. **The members are admitted.** An applicant, or a member who is leaving, has no shares to open.
   With an entrance fee above zero, admission posts a journal, and a posted journal ends the chance
   to open the books. Admit existing members under by-laws whose `entrance_fee` is `0`, and state
   the society's fee in a later version.

## The batch

1. Create the `DRAFT` batch and state its general-ledger lines as usual. In each branch the
   `SHARE_CAPITAL` line is one credit: the total its members had paid.
2. As the same person, state what each member had paid, up to 500 members a call:

   ```http
   PUT /api/v1/share-openings/{opening_balance_batch_id}/lines

   {"lines": [{"member_id": "...", "share_product_id": "...", "amount": "1500.00",
               "first_paid_on": "14-02-2019"}]}
   ```

   - The answer totals the whole detail by branch. A member counts in their home branch.
     `GET /api/v1/share-openings/{opening_balance_batch_id}/totals` reads the same totals later.
   - To correct a member, state them again. An amount of `0` takes them out.
   - One bad line refuses the whole call and names itself (`lines[1]`). Nothing of it is kept.
   - `first_paid_on` is when the member first paid, if known. Without it, the time they have held
     shares counts from the opening date.

   **Or load a file**, which finds members by their number:

   ```http
   POST /api/v1/share-openings/{opening_balance_batch_id}/import

   {"check_only": true, "csv": "member_number,product_code,amount,first_paid_on\n..."}
   ```

   - The file is CSV text whose first line is exactly that header, with at most 2,000 rows, plain
     numbers without thousands separators, dates as `dd-MM-yyyy` and no quotes. Send several files
     for more members.
   - Check it first with `check_only`. The answer lists every row at fault (`problems`), the rows of
     members who would hold more than the law allows (`over_cap_rows`, a warning that does not stop
     the load, and too long until the last file is in) and the totals by branch.
   - Then send it with `check_only` `false`. It loads whole or, if a row is at fault, not at all:
     read `loaded`. Sending a corrected file again replaces what it stated before.

   | Code | What to do |
   | --- | --- |
   | `header_invalid`, `no_rows`, `too_many_rows` | Correct the file; it was not read |
   | `column_count`, `quote_not_supported`, `value_missing` | Correct the row's form |
   | `amount_invalid`, `date_invalid` | Correct the cell; an amount has the currency's decimals |
   | `member_unknown` | No admitted member who is staying has the number: admit them, or fix it |
   | `product_unknown` | No share product has the code |
   | `first_paid_after_opening` | The date is after the opening date |
   | `row_repeated` | The member and product stand in an earlier row |
3. Read it back with `GET` on the same path, by account number.
4. Submit. A branch whose detail and `SHARE_CAPITAL` line differ is refused.
5. A second person approves. The journals post and every member's balance opens in one transaction.

## After approval

- Each member's share account shows its `OPENING` movement
  (`GET /api/v1/members/{member_id}/share-accounts`).
- The `accounting-proof-sweep` proves the members' balances against the control account every day
  ([`accounting-proof-sweep.md`](accounting-proof-sweep.md)).
- A wrong batch is reversed whole, before any other journal, and prepared again. The reversal is
  refused once a member holds less than the batch gave them.
