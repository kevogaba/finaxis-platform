# Opening members' loans (runbook)

How a society whose members already owe it loans brings them into Finaxis (#618, ADR 0069 N17). It
adds the loans to the opening of the books in [`opening-balances.md`](opening-balances.md); read
that first, and [`opening-member-deposits.md`](opening-member-deposits.md), because deposits that
secure a loan are opened in the same batch.

**The order matters.** A tenant has one posted opening batch, and it must be posted before any
other journal. A loan left out of it cannot be opened later, so do not approve the batch until every
loan is in it.

## Before the batch

1. **The market's loan settings are published** for the tenant's regulatory pack
   ([`publish-loan-keys.md`](publish-loan-keys.md)).
2. **The chart holds the control accounts** of classes `LOAN_PRINCIPAL` and
   `ACCRUED_INTEREST_RECEIVABLE`, and the account for charges that are due.
3. **The loan products exist and their terms are approved** (`/api/v1/tenant/loan-products`). A loan
   goes on under the terms in force on the opening date or, if none were yet, the approved ones: how
   interest is worked out, how often it is repaid, its charges and its penalty. It keeps its own rate
   and its own number of instalments, so one product serves loans of many ages.
4. **The members are admitted.** An applicant, or a member who is leaving, has no loan to open.

## The batch

1. Create the `DRAFT` batch and state its general-ledger lines. In each branch the `LOAN_PRINCIPAL`
   line is one debit, all principal that is still owed, overdue or not. The
   `ACCRUED_INTEREST_RECEIVABLE` line is another, the interest earned up to and with the opening date
   and not paid. Charges and penalties that are due are a debit on their own account.
2. As the same person, state the loans, up to 500 a call:

   ```http
   PUT /api/v1/loan-openings/{opening_balance_batch_id}/lines

   {"lines": [{"member_id": "...", "loan_product_id": "...", "old_loan_number": "LN-000417",
               "paid_out_on": "30-11-2025", "original_principal": "12000.00",
               "principal": "8000.00", "accrued_interest": "70.00", "principal_overdue": "1000.00",
               "interest_overdue": "40.00", "overdue_since": "30-04-2026", "annual_rate": "12",
               "instalments_left": 7, "next_due_on": "30-06-2026"}]}
   ```

   - `principal` is all that is owed of it, and `principal_overdue` the part of it that is late;
     likewise `accrued_interest` and `interest_overdue`.
   - `overdue_since` is when the oldest instalment that is not fully paid was due. Everything overdue
     counts from it, so it decides the days past due.
   - `instalments_left` counts the instalments that are not due yet, and `next_due_on` is when the
     first of them is. Later ones keep the loan's day of the month.
   - `pledged_amount` is what the member's own deposits secure. It is held on their BOSA deposits
     when the batch posts, so those deposits must be in the same batch or already there.
   - `times_restructured` is how often the old books gave the loan new terms.
   - The answer totals the whole detail by branch; `GET .../totals` reads it again later. A loan
     counts in its member's home branch.
   - To correct a loan, state it again. A `principal` of `0` takes it out. One bad line refuses the
     whole call and names itself (`lines[1]`).

   **Or load a file**, which finds members by their number and products by their code:

   ```http
   POST /api/v1/loan-openings/{opening_balance_batch_id}/import

   {"check_only": true, "csv": "member_number,product_code,old_loan_number,...\n..."}
   ```

   - The first line is exactly
     `member_number,product_code,old_loan_number,paid_out_on,original_principal,principal,accrued_interest,fees,penalties,principal_overdue,interest_overdue,overdue_since,annual_rate,instalments_left,next_due_on,times_restructured,pledged_amount`.
     At most 2,000 rows, plain numbers, dates as `dd-MM-yyyy` and no quotes. An empty amount or count
     is zero.
   - Check it first with `check_only`: the answer lists every row at fault and what the file totals.
     Then send it with `false`. It loads whole or not at all: read `loaded`. Send several files for
     more loans.

   | Code | What to do |
   | --- | --- |
   | `header_invalid`, `no_rows`, `too_many_rows` | Correct the file; it was not read |
   | `column_count`, `quote_not_supported`, `value_missing` | Correct the row's form |
   | `amount_invalid`, `rate_invalid`, `count_invalid`, `date_invalid`, `old_number_invalid` | Correct the cell |
   | `member_unknown` | No admitted member who is staying has the number |
   | `product_unknown` | No loan product has the code |
   | `lending.…` | The refusal the `lines` route gives the same line |

3. Read the loans back with `GET .../lines`.
4. Submit. A branch whose principal or interest differs from its control line is refused.
5. A second person approves. The journals post and every loan opens in one transaction. It is refused
   when the charges and penalties differ from the batch's lines (`lending.opening_fees_differ`), when
   a member asked to leave meanwhile (`lending.opening_member_not_eligible`) and when their deposits
   do not cover what is pledged (`lending.opening_pledge_too_high`): return the batch and correct it.
   It is also refused when a loan has a rate and its product's mapping set or rules can't post
   `LOAN_INTEREST_ACCRUED` from the day after the opening date (`accounting.mapping_role_missing`,
   `accounting.posting_rule_not_found`), which a product at zero percent may lack: complete them.

## After approval

- Each loan keeps its old number and shows its `OPENING` movement (`GET /api/v1/loans/{id}/movements`)
  and its schedule, which starts with one line for all that is overdue.
- It earns interest from the day after the opening date and is repaid like any other.
- The penalties it came with count towards the product's most for one instalment, that of all that
  was overdue. Where they reached it already, that instalment costs no more.
- Its statement (`GET /api/v1/loans/{id}/statement`) is of the principal only.
- The `accounting-proof-sweep` proves principal and interest against their control accounts every day
  ([`accounting-proof-sweep.md`](accounting-proof-sweep.md)).
- A wrong batch is reversed whole, before any other journal, and prepared again under the same
  numbers. The reversal cancels the loans and frees their pledges. It is refused once anything
  happened to a loan (`lending.opening_loan_moved`) and once any other journal is posted, a day's
  interest included (`accounting.opening_after_first_journal`), so check the loans on the day of the
  approval.
