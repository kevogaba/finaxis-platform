# Accounting gaps found by the frontend: design

Date: 2026-12-24. Status: approved by the owner on 2026-12-24. Source: the frontend's
`docs/backend-accounting-gaps.md` (AG-2, 3, 8, 9, 14, 15, 17, 18).

## Intent

An accountant finds an account by typing part of its name. An approver sees whose work it is before
approving it, and finds everything waiting for them in one place. The frontend stops making one
request per account, per type and per person.

**Goals:** the four gaps below. **Non-goals:** new permissions, a migration, approving from the
list, a status or class filter on the chart, changes to the frontend. **Anti-goal:** a list that
offers a record the caller plainly may not approve.

## Delivery: three stacked pull requests, after the sign-in one

1. `claude/accounting-account-search`: search, and account code and name on lines.
2. `claude/accounting-record-actors`: who made, submitted, approved and posted a record.
3. `claude/accounting-approvals`: the approvals list and its counts, and the ADR 0038 amendment.

## 1. Account search

`GET /api/v1/accounting/gl-accounts?q=cash`. `q` matches the start of a code or any part of a name,
ignoring case; `%` and `_` are ordinary characters. It is trimmed and is 1 to 100 characters
(otherwise 400 `invalid_parameter`). It combines with `control`, `cursor` and `size`, and results
stay in code order. Cancelled drafts stay hidden. The permission is the same `gl_account.view`. A
scan of one tenant's chart (hundreds of rows) needs no index.

## 2. Account code and name on journal lines

`account_code` and `account_name` join `account_id` on every posted-journal line (detail, by number,
lineage, reversal) and every manual-journal line (detail and revisions). Both are the account's
present name, not the name on the posting date. Whoever may view the journal sees them, without
`gl_account.view`. They are read in one statement for each journal, never one for each line.

## 3. Who did what

| Record | New fields |
| --- | --- |
| GL account (list, detail) | `created_by`, `submitted_by`, `approved_by` |
| Manual journal (list, detail) | `created_by`, `submitted_by`, `approved_by` |
| Posted journal (search, detail) | `posted_by`; `prepared_by` and `submitted_by` when it came from a manual journal |

Each is `{ "id", "display_name" }`, as branches already return, or null. The submitter and the
approver are the latest ones in the record's transition log, which is what the approval rule itself
reads. A tenant caller gets null for platform staff, as on branches, and null for the system. One
page costs one extra read for each kind of fact, never one for each row.

## 4. Approvals

`GET /api/v1/accounting/approvals?page=0&size=25&type=GL_ACCOUNT` returns an ordinary page with
totals, oldest submission first:

```json
{
  "type": "MANUAL_JOURNAL",
  "record_id": "01a2...",
  "label": "Rent accrual December",
  "submitted_by": { "id": "01a1...", "display_name": "Asha M." },
  "submitted_at": "2026-12-22T09:14:03Z",
  "branch_id": null
}
```

`GET /api/v1/accounting/approvals/pending-count` returns
`{ "total": 7, "by_type": { "MANUAL_JOURNAL": 5, "EXCHANGE_RATE": 2 } }`.

| Type | Permission | Label |
| --- | --- | --- |
| `GL_ACCOUNT` | `gl_account.approve` | code and name |
| `MANUAL_JOURNAL` | `journal.approve` | title |
| `FISCAL_PERIOD_CLOSE` | `fiscal_period.close` | period code |
| `POSTING_RULE_VERSION` | `posting_rule.approve` | rule code and version |
| `EXCHANGE_RATE` | `exchange_rate.approve` | currency, type and date |
| `EXCHANGE_RATE_TOLERANCE` | `exchange_rate_tolerance.approve` | currency, or "Default" |
| `ACCOUNT_MAPPING_SET` | `account_mapping.approve` | code and name |
| `OPENING_BALANCE` | `opening_balance.approve` | opening date |
| `CHART_TEMPLATE_ADOPTION` | `chart_template.approve` | template code and version |
| `SURPLUS_APPROPRIATION` | `appropriation.approve` | year end |
| `BALANCE_WATCH_THRESHOLD` | `balance_watch_threshold.approve` | suspense or clearing |

- A type the caller may not approve is absent from both routes. A caller who may approve none of
  them gets the named 403. Asking for a `type` one may not approve is also the named 403.
- The caller's own work is left out: records they made or last submitted.
- A label never holds an amount. Approving still uses each record's own route.
- Both routes share one definition of "pending for this caller", so they cannot disagree.
- The number is an upper bound: an approval limit, or being on another branch, can still refuse an
  approval. ADR 0038 already accepts that for its counts.
- ADR 0038 says "not an inbox" and excludes accounting. An amendment records why accounting now has
  one: eleven types, and no single list that reaches them. `GET /tenant/approvals/pending-count`
  is unchanged.

## Approaches considered

1. **One bounded `UNION ALL` read over the eleven tables (chosen).** Correct paging and totals,
   always current, no new state. One long query to maintain, pinned by a test for each type.
2. **A pending-approvals table each service writes to.** Faster reads, but new state that eleven
   services must keep in step, and a migration. ADR 0038 rejected this shape.
3. **Call the eleven existing lists and merge them.** Little new SQL, but it cannot page or count
   correctly, and several of them have no pending filter.

## Verification

Each pull request has unit tests and integration tests on PostgreSQL: every type appears, one's own
work does not, another tenant's never does (the segregation suite), a missing permission removes a
type, and the count equals the list's total. `docs/api/foundation-api.md` is updated in each.

## Calls I made

- Page numbers with a total for approvals, not a cursor: the list is short and changes as people
  work, and the frontend asked for a total.
- `type` is the only filter on the approvals list.
- Close requests, rates and the other types that return a bare user id on their own routes keep it;
  changing those would break callers. The approvals list shows names for all of them.
