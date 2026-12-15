# Posting-throughput benchmark

The harness of #119, Part 1: real postings through `PostingTransactionBoundary` and the
`PostingEngine` against real PostgreSQL, at real concurrency. Its numbers include the `SERIALIZABLE`
transaction, the retry loop, every lock the engine takes and every trigger on the ledger tables,
which is what a functional test cannot see: the tests still pass when a tenant's posting rate
halves.

It measures; it does not verify. It is **not** part of `test`, `check` or `qualityGate` (the class
is tagged `benchmark` and `tasks.test` excludes the tag), so it costs the quality gate nothing.

The JMH microbenchmark (Part 2) and the CI workflow with a PR baseline comment (Part 3) are not
built yet; #119 stays open for them.

## Running it

Docker must be up (`docker ps` answers), as for any integration test.

```bash
./gradlew postingBenchmark
```

It writes `build/benchmark-results/posting-throughput.json` and prints a table. The default matrix
finishes in a few minutes. Every `-Pbenchmark.<key>=<value>` reaches the test JVM as a system
property:

| Key | Default | Meaning |
| --- | --- | --- |
| `benchmark.concurrency` | `1,4,8` | Workers posting at once (virtual threads) |
| `benchmark.fan-out` | `single,spread` | One tenant for all workers, or one per worker |
| `benchmark.overlap` | `shared,disjoint` | Single tenant: one account set, or one per worker |
| `benchmark.legs` | `2,10,50` | Legs per journal: even, half debit, half credit, 1.00 each |
| `benchmark.postings-per-cell` | `200` | Postings measured per cell, shared by the workers |
| `benchmark.warmup-postings` | `1000` | Postings before the first cell, discarded |
| `benchmark.warmup-legs` | `10` | Legs per warm-up posting |
| `benchmark.pool-size` | `10` | Hikari `maximum-pool-size`, reported as `pool_size` |
| `benchmark.variants` | `baseline` | Database variants to repeat the matrix under, see below |
| `benchmark.sampler-interval-millis` | `10` | How often lock waits are sampled |

For example, the leg-count question of #119 (question 6):

```bash
./gradlew postingBenchmark -Pbenchmark.legs=2,200 -Pbenchmark.concurrency=1,8
```

## What a cell records

Per cell: throughput (successful postings per second of wall time), latency p50/p95/p99/max over
every posting (an exhausted one included), mean and max attempts per successful posting, the number
of postings that exhausted the retry budget (`accounting.posting_retries_exhausted`) and that per
thousand, the lock-wait samples, and before/after deltas of `pg_stat_database` (`xact_commit`,
`xact_rollback`, `deadlocks`) and of `pg_stat_user_tables` (`n_tup_ins`, `n_tup_upd`, `seq_scan`,
`idx_scan`) for `journal_entry`, `journal_line`, `posting_request` and `reference_sequence`, and of
`pg_stat_wal` (`wal_records`, `wal_bytes`, cluster-wide, so only meaningful because the task has the
shared server to itself). After the last cell the report adds `storage_after` (#54): per table the
heap and index bytes and each index by name, which is what the write-amplification reading in
[the readiness report](../architecture/accounting-readiness-report.md) divides by.

Read them with these limits in mind:

- **Lock waits are sampled, not measured.** A sampler counts backends of the database with
  `wait_event_type = 'Lock'` every interval; `estimated_wait_millis` is waiting backends times the
  interval. A serialization failure never blocks, so SSI conflicts show up as `xact_rollback` and as
  attempts above 1, not as lock waits.
- **`xact_commit` is the database's, not only the postings'.** The sampler's own statements are
  subtracted. JobRunr's pollers are not, so compare it between cells rather than reading it as a
  count of postings. The outbox poller is set to one hour for the run, because provisioning leaves
  outbox records no broker here will take.
- **Plans depend on table size.** The warm-up gives the ledger tables rows and then `ANALYZE`s them,
  and the report records the row counts the cells start from (`warmup.table_rows`). On a
  near-empty table the planner prefers a sequential scan, and at `SERIALIZABLE` a sequential scan
  takes a relation-wide predicate lock, so postings into *different* tenants conflict. A small table
  stays small in production too: `reference_sequence` holds a few rows per tenant.
- **The database is the suite's shared PostgreSQL container**, which this task has to itself because
  it runs alone. It is untuned: compare numbers from one machine, never across machines.
- Each posting is timed from before `PostingTransactionBoundary.execute` to its return, retries and
  back-off included; the request-context setup around it is not.

Every successful posting must be exactly one journal: the harness counts the journals each cell
wrote and fails if the number differs, because numbers from a harness that miscounts are worse than
none.

## Variants

A variant is a database change to measure against the baseline, such as a candidate trigger or
index. `src/test/resources/benchmark/variants/<name>/install.sql` runs as the schema owner before
that variant's cells and `remove.sql` after them; `-Pbenchmark.variants=baseline,<name>` runs the
matrix under both. `baseline` changes nothing and needs no files.

Every variant after the first starts from the state the warm-up left. The journals, lines and
posting requests written since the warm-up are deleted as the owner, and `VACUUM ANALYZE` runs,
so a later variant does not post against bigger tables and other statistics than an earlier one
did. Tenants, accounts and their counters are kept. The report's `variant_starts` holds the row
counts each variant began from: the three ledger tables match. `reference_sequence` can be higher
for a later variant, because the first variant provisions the cells' tenants and later ones reuse
them. The JIT and the connection pool stay warm, so the first variant can still differ from the
rest: for a decision, run both orders (`baseline,<name>` and `<name>,baseline`) and compare the
variants in the same position, as ADR 0047 did.

The `journal-balance-trigger` variant is the #361 candidate that ADR 0047 measured: a deferred
constraint trigger holding each journal to its lines at commit.

## Cross-tenant serialization failures (#419)

Postings in different tenants aborted each other (`40001`) under `SERIALIZABLE`. The harness found
it: spread over many tenants at concurrency 8, the baseline exhausted its retries on 62 to 74
postings per thousand while the same load in one tenant per cell did not conflict across tenants
at all. The cause was two relation-level `SIREAD` locks, and
[ADR 0052](../adr/0052-journal-line-count-constraint-replaces-append-guard.md) records the
diagnosis, the evidence and the decisions: `V50` replaced `V13`'s append-guard trigger with a
declarative key (the trigger's join to `journal_entry` read the whole table's worth of every
tenant's headers), and the journal-number allocator's `UPDATE reference_sequence` is left to the
optimiser (a sequential scan while the table is a few pages).

The `reference-sequence-padded` variant is the experiment that isolates the second lock: it pads
`reference_sequence` with inert counters until the planner prefers the unique index for the
allocator, then `remove.sql` takes them away. On a migrated database (`V50` or later) the
comparison `baseline,reference-sequence-padded` (and, for order effects, the reverse) with
`-Pbenchmark.fan-out=single,spread -Pbenchmark.overlap=disjoint -Pbenchmark.concurrency=1,8` shows
the counter's share of what is left: `baseline` still conflicts across tenants in `spread`, the
padded variant does not.

`CrossTenantSerializationDiagnostic` is the instrument that finds such a lock rather than inferring
it from a failure rate. It is tagged `ssi-diagnostic` (so neither `test` nor `postingBenchmark` runs
it) and not a pass/fail test: it posts once in tenant A and once in tenant B in two open
`SERIALIZABLE` transactions, lists every `SIREAD` lock each statement added (diffing `pg_locks` per
statement, trigger and RI-check locks included), the write set of each transaction, which of one's
locks the other's writes conflict with, and which commit fails. Run it with

```
./gradlew ssiDiagnostic
```

and read `build/benchmark-results/cross-tenant-ssi.txt`. A relation-level lock (`(r) relation *`) on
a table another tenant writes to is the finding; after `V50` the only one left in a posting is
`reference_sequence` while it is small. `-Pbenchmark.diag-variants=<name>` installs variants before
the rounds and `-Pbenchmark.diag-filler-postings=<n>` puts a tenant with rows between A and B.

## Recorded baseline (#54)

The first recorded run, for the readiness gate. **Machine: a 4-vCPU, 15 GB cloud sandbox, PostgreSQL
18.4 in Testcontainers, untuned, pool of 10, `SERIALIZABLE`, five attempts, 20-250 ms back-off.**
Warm start: 1,000 journals, 10,000 lines, nine `reference_sequence` rows. 500 postings per cell,
default matrix. It is a floor measured on a small machine and an empty ledger, not a capacity
figure: compare it only with a run of the same command on the same machine.

```bash
./gradlew postingBenchmark -Pbenchmark.postings-per-cell=500
```

Postings per second, with p50 and p99 latency in milliseconds, and postings per thousand that
exhausted their retries (`exh/1k`):

| Legs | One worker, one tenant | 8 workers, 8 tenants | 8 workers, one tenant, one account set |
| --- | --- | --- | --- |
| 2 | 114.5/s, p50 8.4, p99 14.3 | 101.4/s, p99 702, exh 72 | 88.6/s, p99 707, exh 72 |
| 10 | 80.8/s, p50 11.9, p99 20.7 | 75.6/s, p99 810, exh 108 | 73.2/s, p99 793, exh 100 |
| 50 | 35.4/s, p50 27.6, p99 43.6 | 35.0/s, p99 875, exh 202 | 31.9/s, p99 920, exh 212 |

How to read it:

- **A single worker's cost is linear in the lines**: about 9 ms a posting at two lines, 12 ms at
  ten, 28 ms at fifty, with no retries and no rollbacks.
- **Concurrency adds nothing in this run, and it is not the lines.** Throughput stays flat from one
  worker to eight and the tail is 0.7 to 1 second, which is the retry back-off (20-250 ms, up to
  five attempts). Postings *to the same tenant* are meant to serialise (gapless journal numbers,
  one counter row), but the 8-tenant column conflicts too: that is the `reference_sequence`
  sequential scan [ADR 0052](../adr/0052-journal-line-count-constraint-replaces-append-guard.md)
  left to the optimiser, which takes a relation-wide `SIREAD` lock while the table is nine rows.
- **The padded variant confirms it and sizes the effect.** 10 legs, 8 workers, 8 tenants,
  `-Pbenchmark.variants=baseline,reference-sequence-padded -Pbenchmark.fan-out=spread
  -Pbenchmark.overlap=disjoint -Pbenchmark.concurrency=1,8 -Pbenchmark.legs=10`:

  | Variant | Workers | Postings/s | p99 ms | Exhausted per 1,000 | Rollbacks |
  | --- | --- | --- | --- | --- | --- |
  | `baseline` | 8 | 62.8 | 951 | 122 | 328 |
  | `reference-sequence-padded` | 8 | **269.5** | **52.7** | **0** | 2 |

  Padding is about 2,000 inert counters per tenant (roughly 20,000 rows, until the planner prefers
  the unique index). A posting that exhausts its retries is refused with 409
  `accounting.posting_retries_exhausted` and has no effect (the atomicity suite proves the
  rollback); it is lost availability, never a wrong balance. Whether production's table reaches the
  size at which the planner switches, and so when this stops mattering, is not known here and is
  in the readiness report's known limits.

### Write amplification

Measured at one worker, one tenant, as `wal_bytes` and `wal_records` over the cell divided by its
successful postings:

| Legs | WAL bytes a posting | WAL records a posting |
| --- | --- | --- |
| 2 | 3,949 | 35.6 |
| 10 | 14,508 | 107.5 |
| 50 | 52,200 | 370.9 |

A posting costs about 2 KB of WAL before its lines and about 1 KB for each line: the row and its
entries in the five indexes every line lands in. `storage_after` lists them; the ones a posting
touches are in [the readiness report](../architecture/accounting-readiness-report.md#write-amplification).

## When the numbers move

Until the CI workflow (#119, Part 3) publishes a baseline, compare against a run of the base branch
on the same machine, or against the table above when the machine and the command are the same.
A change to the posting path, a migration touching the ledger tables or a
trigger on them should be run both ways and the two tables put in the pull request. A lower
throughput, a higher p99, more attempts per posting or any exhausted posting where there were none
is a regression to explain before merging.
