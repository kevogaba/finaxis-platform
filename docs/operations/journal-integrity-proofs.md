# Journal integrity proofs

PostgreSQL refuses some journal defects and cannot refuse others. Since `V40` it refuses a line
that disagrees with its header about period, posting date, functional currency or branch (`V48`
dropped the transaction currency from that key, so one journal may hold several currencies), and a
line in the functional currency that does not convert at par. It does **not** refuse a journal
whose lines do not sum to its header, a journal holding fewer lines than it declares, a rewritten
entry number or a gap in the numbering: the list, with who closes each, is under
["What the database does not enforce after
`V40`"](../database/accounting-erd.md#what-the-database-does-not-enforce-after-v40) in the
accounting schema. These read-only queries are the detectors for those. They answer the question an
auditor asks about **production data**, which a proof that lives only in a test suite cannot.

| File | Answers |
| --- | --- |
| [`sql/journal-header-vs-lines.sql`](sql/journal-header-vs-lines.sql) | Does every journal in this date range hold the lines its header says it does, and do they balance? |
| [`sql/journal-numbering-counter.sql`](sql/journal-numbering-counter.sql) | Do the number of journals, the highest entry number and the `JOURNAL` counter agree for this tenant? |
| [`sql/journal-numbering-gaps.sql`](sql/journal-numbering-gaps.sql) | Where, in this range of entry numbers, does the sequence stop being consecutive? |
| [`sql/share-capital-positions.sql`](sql/share-capital-positions.sql) | Do the members' share balances agree with their movements, with the total kept beside them and with the `SHARE_CAPITAL` control account? (#557) |
| [`sql/teller-cash.sql`](sql/teller-cash.sql) | Does each till and vault hold what its movements say, and each branch's tills the balance of the `TELLER_CASH` control account? (#574) |
| [`sql/deposit-positions.sql`](sql/deposit-positions.sql) | Do the members' deposit and savings balances agree with their movements, and each family with its control account? (#591) |
| [`sql/loan-positions.sql`](sql/loan-positions.sql) | Do the balances of the members' loans agree with their movements, the principal and the interest with their control accounts, and each journal of a loan with the movement that made it? (#609) |
| [`sql/posting-rule-version-window.sql`](sql/posting-rule-version-window.sql) | Does every posting in this date range lie inside the window of the rule version it cites, and is that version approved? (#365) |

Each returns **zero rows for a sound ledger** and one row per violation. An empty answer is the
goal; a row is a finding to investigate and never something to quietly fix.

`JournalProofQueriesIntegrationTests` runs the **text of these files** against a sound tenant (which
must return nothing) and then against tenants with injected violations (which must return exactly
the injected rows), and `JournalIntegrityAttackTests` pins each attack scenario as refused by the
database or reported by one of these queries. A proof that has only ever been run against a clean
ledger cannot be told from one that always returns nothing, so none of them is trusted on that
evidence.

## Running them

Run each as a read-only database role against the application database, once per tenant. The
queries take named parameters; with `psql`, pass the values quoted as the type needs:

```shell
psql "$DATABASE_URL" --csv \
  -v organisation_id="'<tenant uuid>'" -v from_date="'2026-08-01'" -v to_date="'2026-08-31'" \
  -f docs/operations/sql/journal-header-vs-lines.sql

psql "$DATABASE_URL" --csv -v organisation_id="'<tenant uuid>'" \
  -f docs/operations/sql/journal-numbering-counter.sql

psql "$DATABASE_URL" --csv -v organisation_id="'<tenant uuid>'" \
  -v from_entry_number=1 -v to_entry_number=9223372036854775807 \
  -f docs/operations/sql/journal-numbering-gaps.sql

psql "$DATABASE_URL" --csv \
  -v organisation_id="'<tenant uuid>'" -v from_date="'2026-08-01'" -v to_date="'2026-08-31'" \
  -f docs/operations/sql/posting-rule-version-window.sql
```

None of them writes, so they are safe on a replica or the primary. Run the header proof **per
period**: its date window is what keeps it an index range scan (`idx_journal_entry_posting_date`)
rather than a pass over the whole table, and it is never run unbounded. The numbering counter proof
is whole-tenant by nature (one index-only scan of `uq_journal_entry_number`); the gap proof takes a
window of entry numbers for the same reason as the header proof.

Run them after anything that touches the journal outside the posting path: a restore, a bulk load,
a repair script, a migration, and a deployment that ran with `session_replication_role = replica`.

**Since `V46` the application cannot commit what the header proof looks for** (#361, ADR 0047):
`trg_journal_entry_balanced` refuses at commit any new journal whose lines do not number
`line_count` or do not sum to its header. A row from the header proof therefore means a write that
bypassed the application role — the owner, a superuser, a restore, or a session with
`session_replication_role = replica` or the trigger disabled — or lines added later to a journal
the owner planted incomplete. Treat it as an incident, not as a posting defect.

**The header proof is also scheduled** (#361): the nightly
[`accounting-proof-sweep`](accounting-proof-sweep.md) runs the same query, clause for clause, over
each tenant's last `window-days` of posting dates and counts what it finds
(`journalOrganisationsUnsound`, `unsoundJournals`), which is what #53 alerts on.
`JournalIntegrityProofIntegrationTests` requires the scheduled query and this file to list the same
rows. **The numbering proofs and the posting-rule window proof are scheduled too** (#450), in the
same per-tenant transaction and bounded differently from these files: the counter proof compares
the highest entry number with the counter (it does not count the whole sequence), the gap proof
reads the newest `numbering-window-entries` numbers, and the window proof ranges over the journals
posted in the sweep's window and reaches each posting by its key (this file ranges over
`posting_request` by date, which has no date index, so it reads the tenant's whole history). What
is run by hand here and not by the sweep: a number missing older than the newest window, and the
count identity `count(*) = max(entry_number)` over the whole sequence. See
[accounting-proof-sweep.md](accounting-proof-sweep.md) for the measurements, and
[accounting-observability.md](accounting-observability.md) for the alerts (A3, W11). The realised
foreign-exchange proof (`sql/journal-realised-fx.sql`, #489) and the year-close zero-balance proof
(`sql/fiscal-year-close-zero-pnl.sql`, #370) are scheduled too, in the same transaction: the first
over the sweep's window, the second for each tenant's newest closed year only (alert W14). The
inter-branch request proof (`sql/inter-branch-net-zero.sql`, #519) is scheduled over the same
window, in the same transaction; its tenant total is read by the period close, not by the sweep.

## Reading a row

### Header versus lines

One row per journal that is wrong:

| Column | Meaning |
| --- | --- |
| `journal_entry_id`, `entry_number`, `posting_date` | The journal |
| `declared_lines`, `present_lines` | `line_count` on the header, and the lines actually stored. Differing counts are an under-count (including `present_lines` of `0`, a header with no lines) or an over-count |
| `header_debit`, `header_credit` | `total_debit_functional` and `total_credit_functional` |
| `lines_debit`, `lines_credit` | The sum of `functional_amount` over the debit and the credit lines |
| `divergent_lines` | Lines whose period, posting date, functional currency or branch differs from the header's, or, under a header whose currency is not the functional one, whose currency differs from the header's (ADR 0050 decision 7: a header is in the currency every line shares, or in the functional currency when they are mixed). Always `0` while `fk_journal_line_entry_agreement` holds and the engine wrote the header; a non-zero value means the key was dropped, left `NOT VALID` or bypassed, or a foreign-currency header was written over lines it does not describe |

A journal is listed when its totals differ from its lines, when its own lines do not balance, when
the counts differ, or when any line disagrees with its header. `lines_debit <> lines_credit` is
implied by the first condition while `chk_journal_entry_balanced` holds; it is stated separately so
`INV-4` is checked directly.

A journal that was incomplete when it committed and was **completed later** by another transaction
is indistinguishable from a sound one afterwards, so only the window in which it was short can be
reported (`V13`'s limit (a)).

### Numbering counter

One row for the tenant when `journal_count`, `highest_entry_number` and `counter_next_value - 1`
are not all equal, or when the tenant has no `JOURNAL` counter (`counter_next_value` is `NULL`,
and its first posting would have nothing to lock). Read it as:

| Shape | Likely cause |
| --- | --- |
| `highest_entry_number` above `journal_count` | A gap: a journal was deleted, or a number was rewritten. Run the gap proof to find where |
| `counter_next_value - 1` above `highest_entry_number` | The counter ran ahead of the journals: a number was allocated and not used, which the design says a rollback prevents |
| `counter_next_value - 1` below `highest_entry_number` | The counter fell behind: the next allocation would collide with a number in use |

### Gaps

One row per place the numbering breaks inside the window: `first_entry_after_gap`,
`expected_entry_number` (the first number that is missing) and `missing_numbers`. A window that does
not start at `1` is judged against its own first number. A gap **after** the window's last entry is
not seen here; the counter proof covers the tail.

### Posting-rule window

One row per posted `posting_request` that cites a rule version it should not: `posting_request_id`,
`source_module`, `source_reference`, `event_code` and `posting_date` identify the posting, and
`posting_rule_version_id`, `posting_rule_id`, `version_number`, `version_status`, `effective_from`
and `effective_to` the version. The posting is listed when its `posting_date` is before
`effective_from`, after a non-null `effective_to`, or when the version is not `ACTIVE`,
`SUPERSEDED` or `RETIRED`. `PostingRuleService.approve` refuses the approvals that would cause it
(a successor starting on or before the business date), so a row means the version was changed
outside the service or an old release approved one. The posting itself is correct; it is the
**rule configuration** that moved. Do not edit the version. Retire or supersede forward, and tell
the reviewer that dry runs and re-posts for the listed dates answer with the newer version.

### Realised FX

`journal-realised-fx.sql` (#489, ADR 0058): one row per journal whose net on the tenant's
`FX_REALISED` account is not what its restated settlement lines declare
(`market_functional_amount` against the carried `functional_amount`, on the line's side), or, for a
reversal, not the exact opposite of the journal it reverses. Columns: `journal_entry_id`,
`entry_number`, `entry_type`, `posting_date`, `expected_net` and `actual_net` (credit minus debit).
Same parameters and window as the header proof. The scheduled sweep does not run it yet
(ADR 0058 owner question 7, option A).

### Inter-branch net

`inter-branch-net-zero.sql` (#519, ADR 0061 A1 and R5): the net, debits minus credits, on the
tenant's `INTER_BRANCH` account, which a posting across branches balances through. Two scopes,
told apart by the `scope` column:

- `TENANT`: one row when the whole account does not net to zero. It is unbounded by date, so run
  it when the total is needed. The `posting_request_id` and `primary_entry_number` columns are null.
- `REQUEST`: one row per posting request posted from `:from_date` to `:to_date` (inclusive) whose
  journals' net is not zero, with the entry number of its primary journal (the lowest the request
  wrote). All of a request's journals share one posting date, so a date range holds whole requests.

Parameters: `:organisation_id`, `:from_date` and `:to_date`. A sound ledger returns no rows. The
scheduled sweep runs the `REQUEST` form over its window (`interBranchViolations`, at most 100 per
tenant). The period close reads the tenant total at the period's last day instead, and refuses
with 409 `accounting.inter_branch_not_zero`, naming no amount. A finding is a writer that bypassed
the engine, or a constraint that was off. Repair is an accounting decision: reverse the group
(which reverses every journal the request wrote) and post afresh; never edit a journal (ADR 0020).

**Known limit (review of #519, verdict e).** The close guard and the `TENANT` form see only the net,
so two imbalances of opposite sign, in different requests, net to zero and pass the close. Only the
`REQUEST` form sees them, one request at a time, and only for requests inside the window it runs
over. A period close therefore does not by itself prove the inter-branch books sound; the sweep must
cover the period's requests.

### Payments clearing

`payments-clearing.sql` (#573, ADR 0067 D2): one row per receipt and branch whose lines on the
receipts clearing account do not sum to zero, per receipt that is not wholly applied, and per branch
in which a clearing account holds something other than its uncleared cheques and unshared employers'
payments (receipts) or its unissued payouts (payouts). Parameters: `:organisation_id`, `:from_date`
and `:to_date`, the receipt's business date; the two account checks are of the whole account. The
scheduled sweep counts the same rows (`moduleLedgerViolations`). An account finding with no receipt
beside it is a posting that no receipt or payout made, such as a posting rule that names the account.
Undo it where it was made; never edit a journal.

### Year-end close

`fiscal-year-close-zero-pnl.sql` (#370, ADR 0059): one row per branch scope and `INCOME` or
`EXPENSE` account whose signed functional balance at the last day of one fiscal year is not zero,
**for a year whose final period is `CLOSED` or `LOCKED`** (a year still open returns nothing).
Parameters `:organisation_id` and `:fiscal_year_id`. Columns: `branch_id` (null is head office),
`gl_account_id`, `account_code`, `account_class` and `signed_balance`. A row is a close that went
stale (a period of the year was reopened and its status restored outside the service), a journal
dated inside the closed year past the close, or a `CLOSING` journal that was removed. Repair is an
accounting decision: reopen the final period and close it again, which posts only the difference.
The scheduled sweep does not run it yet.

## What to do with a finding

Do not edit the journal. A posted journal is corrected only by a reversal followed by a fresh
posting ([ADR 0020](../adr/0020-immutable-ledger-and-reversal-only-correction.md)), and which side
of a disagreement is wrong is an accounting decision. Preserve the evidence (the row, the query
and its parameters, the time), find what wrote outside the posting path, and raise it as an
incident: a non-empty answer means a writer bypassed `PostingEngine`, a constraint was off, or the
table was changed by hand.

## What they cannot see

They do not check that `posting_date` lies inside the period's dates or that the period was open,
that a journal agrees with its `posting_request`, that an account was eligible, or that a line in
another currency converted at `amount × rate`; none of those is a database property today. The
last is closed by the engine (#122, ADR 0050 decision 4), which refuses a declared functional amount
that is not the rounded product, except on a posting rule's residual leg and a reversal's mirror,
whose functional amounts are derived and copied rather than declared; nothing in the database
detects it. Nor
can the header proof see a journal whose header, lines and totals were all rewritten consistently.
That is immutability (#359), not a proof.
