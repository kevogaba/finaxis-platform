# ADR 0052: A Declarative Line-Count Key Replaces The Journal-Line Append Trigger

## Status

Accepted

Date: 2026-12-13

Amends [ADR 0024](0024-journal-line-append-guard-and-trigger-policy.md): the policy it sets for when
a trigger is admitted stands, and its `V13` trigger is dropped. Related to
[ADR 0025](0025-serializable-posting-and-the-covering-period-lock.md) (serializable posting) and
[ADR 0047](0047-commit-time-journal-balance-trigger.md) (the one remaining trigger). Issue #419.

## Context

The posting benchmark (#119) showed postings in **different tenants** aborting each other with
SQLSTATE `40001` under `SERIALIZABLE`: spread over many tenants at concurrency 8, the baseline
exhausted its retries on 62 postings per thousand with two legs and 74 with ten. Tenants share no
rows, so every abort is a predicate-lock false positive, and `PostingRetryPolicy` was being asked
to absorb a failure rate that has nothing to do with contention on a tenant's own data.

### Diagnosis

`CrossTenantSerializationDiagnostic` (an `ssi-diagnostic`-tagged class, run with `./gradlew
ssiDiagnostic`; see `docs/development/posting-benchmark.md`) posts once in tenant A and once in
tenant B in two open `SERIALIZABLE` transactions, both fully written before either commits. A jOOQ
execute listener diffs `pg_locks` for the backend after every statement, so each `SIREAD` lock is
attributed to the statement that took it (triggers and RI checks included); `pageinspect` gives each
transaction's write set down to the btree leaf pages; and each lock of one transaction is matched
against PostgreSQL's conflict-in rules for the other's writes. In the baseline, all eight rounds
(two and ten legs, four rounds each, both commit orders) ended with one of the two commits cancelled
"on identification as a pivot". Each transaction held exactly two **relation-level** locks that the
other's writes conflict with, and nothing else of one tenant's overlapped the other's:

1. **`journal_entry`, taken by `V13`'s trigger.** `fn_journal_line_append_guard` joins its
   transition table to `journal_entry`. Its plan reads the header table with a sequential scan, or
   with a full scan of `journal_entry_pkey` once the planner prefers an index, and either read is a
   relation-wide predicate lock. In the diagnostic it shows up on the `INSERT INTO journal_line`
   statement (`journal_entry(r) relation *`), a statement that never names `journal_entry`. Any
   other tenant's concurrent `INSERT INTO journal_entry` then has a read-write conflict into it.
2. **`reference_sequence`, taken by the journal-number allocator.** `UPDATE reference_sequence ...
   WHERE organisation_id = ? AND sequence_code = ?` is a sequential scan while the table is a few
   pages, which is `reference_sequence(r) relation *`; every other tenant's allocation writes the
   same relation.

With both present, any two concurrent postings form a two-way read-write cycle (A reads what B
writes, B reads what A writes), which is a dangerous structure whatever else they do.

### What was ruled out, and by what

Variants of the benchmark each changed one thing and were run in both orders (order effects in the
harness are real, see `posting-benchmark.md`). Spread at concurrency 8, exhausted postings per
thousand and postings per second, two legs / ten legs:

| Variant | What it changed | exhausted/1000 | posts/s | p99 ms |
| --- | --- | --- | --- | --- |
| baseline | nothing | 62 / 74 | 151 / 128 | 730 / 744 |
| guard rewritten as a row comparison, counter still a seq scan | removes lock 1 only | 47 / 68 | 177 / 127 | 711 / 679 |
| guard rewritten as a row comparison, counter padded so it is index-scanned | removes both locks | 0 / 0 | 662 / 496 | 105 / 28 |

(`journal_entry` sequential-scan counts in the same runs: 867 and 1,122 for the baseline, 0 for the
rewritten guard; the counter's `reference_sequence` index-scan count is the other half of the story:
58 and 0 in the baseline against 642 and 1,203 padded.) Removing either lock alone is not enough,
because one is enough to make the cycle; removing both makes the cross-tenant failures disappear
and the throughput rise by a factor of three to four.

A **secondary effect** was also seen and is not fixed here: two tenants provisioned back to back
have adjacent keys in every organisation-leading index, so their new entries can land on the same
btree leaf page, and a btree insert checks the leaf page it lands on. These edges are one-way in a
two-transaction test (they do not close a cycle by themselves), need three or more transactions to
form a pivot, and fade as tenants accumulate rows, because each tenant's entries then fill their own
pages. They are a property of small tables, not of the schema.

## Decision

1. **Replace `V13`'s trigger with a declarative constraint** (owner decision, migration `V50`).
   `journal_line` gains `entry_line_count`, a copy of its header's `line_count`;
   `chk_journal_line_number_within_count` bounds `line_number` to `1..entry_line_count`; and the
   agreement key `V40` built and `V48` rebuilt, `uq_journal_entry_line_agreement` and
   `fk_journal_line_entry_agreement`, keeps its names and gains the count as its seventh column.
   With `uq_journal_line_entry_number` a journal can never hold more lines than its header declares,
   and the header's `line_count` cannot be updated under its lines. `V46`'s deferred trigger still
   enforces the exact count and the sums at commit. `trg_journal_line_append_guard` and
   `fn_journal_line_append_guard` are dropped. The repository has one trigger, `V46`'s.

   The three ways an actor holding only `INSERT` can try to append are each refused by a different
   constraint, and `JournalLineCountConstraintIntegrationTests` pins each by name: the next line
   number fails the `CHECK` (`23514`), a repeated number fails the unique key (`23505`), and a line
   claiming a count of its own fails the agreement key (`23503`). That the `CHECK` is what refuses
   the first is shown by dropping it in a rolled-back owner transaction, where the same statement
   lands.

   This answers ADR 0024's first condition, *is a declarative alternative genuinely unable to state
   the property?*, the other way for this property. The count the guard compared against was the
   header's own declaration, so copying it onto the line and holding the copy equal with a foreign
   key states it. A key reads one row of the line's own tenant through that tenant's index (a leaf
   page and a tuple), never a relation.

   It also closes two limits `V13` recorded. Limit (a), that `line_count` is a plain column the
   owner can raise before appending, is gone for every role: the owner's `UPDATE` of the header is
   refused by the key. Limit (b), two concurrent appends to an under-count journal, is closed by
   construction: a journal can hold only the numbers 1 to its declared count (the `CHECK`), each
   once (`uq_journal_line_entry_number`), so two concurrent appends can never both land beyond the
   count whatever either one reads, with no lock and no count to race on. (`V46` had already made an
   under-count journal unreachable for the application, but that was not what closed it.) Limits (c)
   and (d) are unchanged: a new `journal_entry` is always insertable (a reversal is exactly that),
   and the key and `CHECK` fire on insert, so moving or deleting a line is `V42`'s privilege model's
   alone.

2. **Leave the `reference_sequence` allocator alone and let the optimiser decide** (owner decision).
   No planner override (`SET enable_seqscan`, a hint, a `FOR UPDATE` rewrite, a padded table). The
   allocator uses the unique index once the table is large, and it is large when there are many
   tenants, which is exactly when cross-tenant conflicts would matter.

   **Known residual, with its evidence.** While `reference_sequence` is a few pages, the planner
   chooses a sequential scan and every posting still takes a relation-level lock on it, so two
   tenants posting at the same moment can still abort each other. After `V50`, with the counter
   still seq-scanned, the spread cells at concurrency 8 still showed cross-tenant failures (50 and
   55 exhausted per thousand); with the counter index-scanned (the `reference-sequence-padded`
   variant, and the baseline once the table was large) they showed none. The tables under
   "Consequences" are the measurement, and the diagnostic's lock list shows the counter as the only
   relation lock left. This is a property of a small deployment (a handful of tenants), not of a
   production one, and is recorded rather than engineered around.

3. **Do not re-size `PostingRetryPolicy` yet.** Its attempt budget was being measured against a
   failure rate that was mostly the two relation locks above. Any re-sizing waits for the numbers
   from a representative tenant population, after this ADR's change, rather than being tuned
   against a small-table artefact in either direction.

4. **Recorded as a follow-up, not fixed here: the plan of `sumLines`.**
   `JooqJournalStore.sumLines`, the engine's verification read, filters on `organisation_id` and
   `journal_entry_id`, but in the diagnostic's `EXPLAIN` it is planned as an index scan of
   `idx_journal_line_branch_account_date` with `Index Cond: (organisation_id = ...)` and
   `Filter: (journal_entry_id = ...)`, so it reads every line of the tenant through that index. For
   a small tenant that is a few leaf pages. For a large tenant it is a scan of all its lines for a
   single journal, and past the promotion thresholds (`max_pred_locks_per_page` tuple locks to a
   page lock, and `max_pred_locks_per_relation`, here -2, meaning half of
   `max_pred_locks_per_transaction`, pages to a relation lock) PostgreSQL promotes the
   transaction's fine-grained locks on that index to a relation lock, which every other tenant's
   insert into the index conflicts with. It is latent: nothing measured it, because the
   benchmark's tenants are small. The remedy is a plan bounded by the journal
   (`uq_journal_line_entry_number` on `(organisation_id, journal_entry_id)`), which is a
   query-shape or statistics change to be measured with its own plan test, not a schema one. It is
   not trivially safe to fold into this change, so it is a follow-up.

## Consequences

- **Evidence (post-`V50`).** `-Pbenchmark.legs=2,10 -Pbenchmark.concurrency=1,8
  -Pbenchmark.fan-out=single,spread -Pbenchmark.overlap=disjoint`, run in both orders
  (`baseline,reference-sequence-padded` and the reverse) so the position effect is visible.
  Columns: exh/1000 is exhausted postings per thousand, att/ok the mean attempts per success.

  Order 1, `baseline,reference-sequence-padded` (`bench-v50-baseline-first`):

  | variant | conc | fan-out | legs | exh/1000 | att/ok | post/s | p99 ms | counter seq/idx scans |
  |---|---|---|---|---|---|---|---|---|
  | baseline | 1 | single | 2 | 0.0 | 1.00 | 134.7 | 10 | 100/0 |
  | baseline | 8 | single | 2 | 65.0 | 1.16 | 96.4 | 764 | 138/0 |
  | baseline | 1 | spread | 2 | 0.0 | 1.00 | 137.6 | 11 | 147/0 |
  | baseline | 8 | spread | 2 | 50.0 | 1.17 | 119.5 | 684 | 322/42 |
  | baseline | 1 | single | 10 | 0.0 | 1.00 | 126.2 | 11 | 121/0 |
  | baseline | 8 | single | 10 | 45.0 | 1.21 | 121.1 | 611 | 244/0 |
  | baseline | 1 | spread | 10 | 0.0 | 1.00 | 142.9 | 11 | 155/0 |
  | baseline | 8 | spread | 10 | 55.0 | 1.11 | 126.9 | 749 | 225/0 |
  | reference-sequence-padded | 1 | single | 2 | 0.0 | 1.00 | 195.6 | 6 | 15/196 |
  | reference-sequence-padded | 8 | single | 2 | 40.0 | 1.15 | 151.1 | 605 | 50/242 |
  | reference-sequence-padded | 1 | spread | 2 | 0.0 | 1.00 | 162.7 | 16 | 0/190 |
  | reference-sequence-padded | 8 | spread | 2 | 0.0 | 1.00 | 406.1 | 20 | 0/12 |
  | reference-sequence-padded | 1 | single | 10 | 0.0 | 1.00 | 140.1 | 10 | 0/165 |
  | reference-sequence-padded | 8 | single | 10 | 60.0 | 1.10 | 124.3 | 619 | 0/345 |
  | reference-sequence-padded | 1 | spread | 10 | 0.0 | 1.00 | 142.3 | 17 | 0/157 |
  | reference-sequence-padded | 8 | spread | 10 | 0.0 | 1.00 | 462.6 | 22 | 0/37 |

  Order 2, `reference-sequence-padded,baseline` (`bench-v50-reference-sequence-padded-first`):

  | variant | conc | fan-out | legs | exh/1000 | att/ok | post/s | p99 ms | counter seq/idx scans |
  |---|---|---|---|---|---|---|---|---|
  | reference-sequence-padded | 1 | single | 2 | 0.0 | 1.00 | 132.9 | 11 | 0/137 |
  | reference-sequence-padded | 8 | single | 2 | 65.0 | 1.15 | 89.6 | 838 | 0/156 |
  | reference-sequence-padded | 1 | spread | 2 | 0.0 | 1.00 | 136.2 | 10 | 0/143 |
  | reference-sequence-padded | 8 | spread | 2 | 0.0 | 1.00 | 451.2 | 30 | 0/102 |
  | reference-sequence-padded | 1 | single | 10 | 0.0 | 1.00 | 111.9 | 12 | 0/134 |
  | reference-sequence-padded | 8 | single | 10 | 75.0 | 1.14 | 89.3 | 708 | 0/319 |
  | reference-sequence-padded | 1 | spread | 10 | 0.0 | 1.00 | 114.6 | 10 | 0/255 |
  | reference-sequence-padded | 8 | spread | 10 | 0.0 | 1.00 | 375.5 | 33 | 0/112 |
  | baseline | 1 | single | 2 | 0.0 | 1.00 | 146.4 | 10 | 1/140 |
  | baseline | 8 | single | 2 | 40.0 | 1.18 | 136.8 | 653 | 0/283 |
  | baseline | 1 | spread | 2 | 0.0 | 1.00 | 148.6 | 10 | 0/98 |
  | baseline | 8 | spread | 2 | 0.0 | 1.00 | 548.9 | 23 | 0/82 |
  | baseline | 1 | single | 10 | 0.0 | 1.00 | 108.2 | 15 | 0/110 |
  | baseline | 8 | single | 10 | 65.0 | 1.16 | 94.0 | 741 | 0/344 |
  | baseline | 1 | spread | 10 | 0.0 | 1.00 | 115.3 | 12 | 0/200 |
  | baseline | 8 | spread | 10 | 0.0 | 1.00 | 387.7 | 33 | 0/106 |

  How to read them. `single` is one tenant for every worker: those cells are genuine same-tenant
  contention (the period lock, the counter row, the daily balance) and are not what this ADR is
  about; they fail at 40 to 75 per thousand in every variant and position. `spread` is one tenant
  per worker, so any exhausted posting there is a cross-tenant false positive. Spread at
  concurrency 8 with the counter **seq-scanned** (the counter's last column shows scans, not
  indexes): `baseline` in order 1, 50 and 55 per thousand at two and ten legs (322 and 225
  sequential scans of the counter against 42 and 0 index scans). Spread at concurrency 8 with the
  counter **index-scanned**: 0 per thousand in every cell, `reference-sequence-padded` in both
  orders and `baseline` in order 2 (0 sequential scans), at 375 to 549 postings per second and a p99
  of 20 to 33 ms, against 120 to 127 and 684 to 749 ms for the seq-scanned baseline. Before `V50`
  the same spread cells were 62 and 74 per thousand with the counter seq-scanned, and still 47 and
  68 with the guard fixed and the counter seq-scanned (the table above); so `V50` takes away the
  guard's half and what remains tracks the counter's plan exactly.

  The second order's `baseline` ran with the counter index-scanned because
  `reference-sequence-padded` had run first: the padding is deleted afterwards but the heap stays
  large until a vacuum, so the planner still prefers the index. That is the order effect
  `posting-benchmark.md` warns about, and here it is also the experiment: the failure follows the
  counter's plan, not the variant's name.


  The diagnostic, run once against the migrated schema (`legs=2` and `legs=10`, both commit
  orders), lists no `journal_entry` relation lock:

  - Locks the two transactions hold on tables the other writes: **one relation-level lock,
    `reference_sequence`** (16 of 16 overlaps in the relation class). `journal_entry` is read by
    page and tuple at most (the agreement key's index leaf, `uq_journal_entry_line_agreement`),
    never as a relation; before `V50` every round listed `journal_entry(r) relation *` on the
    `INSERT INTO journal_line` statement.
  - The page-level overlaps that remain are index leaves two small adjacent tenants share
    (`uq_journal_entry_line_agreement`, `idx_posting_request_source_entity`,
    `idx_journal_line_branch_account_date`, `uq_posting_request_organisation_id`). They are the
    secondary effect described under "Context": one-way edges that do not close a cycle on their
    own.
  - All eight rounds still ended with one commit cancelled, as before `V50`: the counter's relation
    lock alone is enough for the two-way cycle while the table is small, which is decision 2's
    residual, now shown to be the only relation lock left in a posting.

- **A fixture that writes a line sets `entry_line_count`.** `JournalSchemaFixture.insertJournalLine`
  reads it from the header unless a test passes one. A test that wants a refusal passes a count of
  its own. Any other raw `INSERT INTO journal_line` names the column.
- **A line must be numbered within its header's count.** The engine numbers lines from one in leg
  order and the header's count is the size of that list, so it holds by construction. A test that
  inserts a line before its header declares room for it is refused by the `CHECK` before any foreign
  key, which changed the order in which some schema tests see their refusals (and which `CHECK` a
  fixture meets first).
- **The migration is for a small ledger.** `V50` rewrites `journal_line` and rebuilds the key under
  `ACCESS EXCLUSIVE` with `lock_timeout` 5 s, as `V40` and `V48` did, and refuses, naming the first
  line, a ledger holding a line numbered above its header's count. It is one transaction and is
  not idempotent.
- **ADR 0024's guard sections** (its cost paragraph, its limits) describe the state between `V13`
  and `V50`, and say so at the top.
- **The rule for the next ledger invariant.** A property of one row and the header it names is a
  key or a `CHECK` first; a trigger that must read another table is checked against the lock it
  takes under `SERIALIZABLE` (use `CrossTenantSerializationDiagnostic` for it) before it is written.

## Amendment (#472): the allocator stays, and its retry contract is the documented cost

Date: 2026-12-16. Decided by the owner on #472, option 1 of the three the issue listed. This
confirms decision 2 above and adds no migration, no code and no planner override.

### What the readiness gate (#54) measured

`./gradlew postingBenchmark` on a 4-vCPU, 15 GB cloud sandbox, PostgreSQL 18.4, untuned, pool of 10,
`SERIALIZABLE`, five attempts with a 20-250 ms back-off, 10 legs, 8 workers, 8 tenants,
`-Pbenchmark.variants=baseline,reference-sequence-padded` (`posting-benchmark.md`, "Recorded
baseline"):

| Variant | Postings/s | p99 ms | Exhausted per 1,000 | Rollbacks |
| --- | --- | --- | --- | --- |
| `baseline` | 62.8 | 951 | 122 | 328 |
| `reference-sequence-padded` | 269.5 | 52.7 | 0 | 2 |

In the default matrix at 8 workers over 8 tenants the baseline exhausted 72, 108 and 202 postings
per thousand at 2, 10 and 50 legs. Padding is about 2,000 inert counters per tenant (roughly 20,000
rows). The gate's warm ledger held nine `reference_sequence` rows. The figures are a floor on a
small machine and an empty ledger, comparable only with the same command on the same machine.

### Decision

**Keep decision 2.** The allocator's `UPDATE reference_sequence` is left to the optimiser. While
the table is a few pages the planner reads it with a sequential scan, which is a relation-wide
`SIREAD` lock, so postings into different tenants at the same moment can abort each other
(`40001`). It stops once the table is large enough for the planner to prefer the unique index,
which is when there are many tenants.

**Caveat, stated plainly.** A deployment with few tenants is exactly where the table is smallest,
so it is where this is worst, and the owner's position ("a property of a small deployment") is the
position that deployment lives with. Whether production's table reaches the size at which the
planner switches is not known from this repository: the benchmark measured the extremes (nine rows
and about 20,000), not the threshold, and no production metric exists yet.

### The retry contract

This is what makes the position safe to keep, and it is the contract a product slice builds on:

1. A posting, reversal, manual-journal approval or reconciliation route that loses its
   serialization races on every attempt answers **409 `accounting.posting_retries_exhausted`**. The
   attempt budget is `PostingRetryPolicy`'s: five attempts, the original and four retries, with a
   uniform-random 20-250 ms back-off.
2. The refusal **rolls the whole transaction back**: no journal, no line, no number is consumed
   (the counter update rolls back with it, so numbering stays gapless), no product-side effect that
   joined the transaction. The atomicity suite proves it. It is lost availability, never a wrong
   balance.
3. **The idempotency key stays free.** The exhausted request stores no response, so the same
   request with the same `Idempotency-Key` is processed afresh, and a duplicate that did commit
   replays its stored response instead of posting twice.
4. **Retrying is therefore safe, and a product slice must do it**: on this code, wait with a
   jittered back-off and send the same request with the same key, a bounded number of times, then
   surface a retryable failure to its own caller. The gate's second condition (readiness report)
   is exactly this. A product slice must not treat the code as a business refusal, must not mint a
   new key for the retry, and must not retry on any other 409.
5. The 409 detail names no controller or method (#388), and the outcome is counted as
   `outcome=retries_exhausted` on `finaxis.accounting.posting.transactions`, which has an alert
   specified (`accounting-observability.md`), so an operator sees the rate.

### Options weighed and not taken

- **Option 2: read the counter by its key in a way the planner cannot answer with a sequential
  scan, without a session-level planner override.** Not taken. The owner ruled out `SET
  enable_seqscan`, a hint, a `FOR UPDATE` rewrite and a padded table in decision 2, and the
  options left (an index-forcing rewrite) depend on the planner's statistics for a table of a few
  pages, so they would be a guess measured on one machine. It would also change the allocator that
  gapless numbering rests on, for a condition that fades as the deployment grows.
- **Option 3: move the counter off a shared table so no tenant's allocation reads another's rows.**
  Not taken. It is a migration and a rewrite of the allocator for every tenant (`MEMBER` and
  `TRANSACTION` counters share the table and the `ReferenceSequences` upsert), with a backfill of
  live counters, to remove a conflict that the measurements attribute to small-table planning.
  It stays the remedy if the trigger below fires.

### When to revisit

Reopen this decision, with measurements, if any of these holds:

- a deployment has few tenants and sustained cross-tenant posting, and
  `accounting.posting_retries_exhausted` is seen at a rate that matters to its product (the
  `retries_exhausted` count, `accounting-observability.md`);
- the #119 baseline (a CI workflow publishing the benchmark) shows the exhausted rate on a
  representative tenant population, or a ledger that has outgrown the sandbox's;
- `PostingRetryPolicy` is to be re-sized: decision 3 defers that until the numbers from a
  representative tenant population exist, and this amendment does not change it.

The first remedy to measure would be option 3, then option 2 with a plan test.

### Documents changed with this amendment

The readiness report's known limit 1 now records the decision, and
`docs/architecture/accounting-foundation.md`, which said postings into different tenants never
contend, states the residual and points here.
