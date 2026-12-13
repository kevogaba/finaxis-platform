# ADR 0047: A Journal Balances Against Its Lines At Commit, Enforced By A Deferred Trigger

## Status

Accepted and implemented by `V46__accounting_journal_entry_balanced_at_commit.sql`, with the
fixture change (`JournalSchemaFixture.inTransaction`, `plantBypassingTriggers`), the attack
scenarios turned into refusals (`JournalIntegrityAttackTests`) and
`JournalBalancedAtCommitIntegrationTests`. The scheduled detector (#361's first half,
`accounting-proof-sweep`) keeps running for what the owner can still plant.

Date: 2026-12-09

Amends [ADR 0020](0020-immutable-ledger-and-reversal-only-correction.md) (its rejection of a
deferred `CONSTRAINT TRIGGER` on cost) and
[ADR 0024](0024-journal-line-append-guard-and-trigger-policy.md) (condition four of the trigger
standard). Supersedes neither: every other decision in both stands, `V13`'s append guard included.

## Context

The double-entry guarantee has two halves. `chk_journal_entry_balanced` keeps a **header** balanced
(`total_debit_functional = total_credit_functional`), and `PostingEngine.verifyHeaderAgainstLines`
checks, inside the posting transaction, that the **lines** sum to the header. Nothing in the
database holds the lines to the header. A writer that bypasses the engine (a repair script, a
future adapter, a test fixture) can commit a header that declares 100.00 a side over lines that
sum to 90.00 and 100.00, or over no lines at all. `V40` lists this as "not enforced", and its
detector is the header-versus-lines proof. Since #361's first half, `accounting-proof-sweep` runs
that proof on every tenant's recent journals on a schedule. Detection is a day late and needs a
person to act. Issue #361 asked for a decision between three options, measured by #119:

- **(a)** detector only, recording the residual risk in #54 as "Partial" with an owner sign-off;
- **(b)** a deferred constraint trigger on the header, firing once per journal at commit;
- **(c)** both.

Two earlier records stood in the way of (b).

- **ADR 0020** rejected a deferred `CONSTRAINT TRIGGER` "on cost", for two reasons. It fires at
  `COMMIT` and so names the transaction, not the write. And every fixture that builds a journal
  as separate auto-commit statements would meet the commit-time check with a header and no lines.
- **ADR 0024**'s condition four says a trigger fires at the offending statement with a stated,
  bounded cost, and calls a deferred constraint trigger a failure "on both halves".

**Why no statement-level trigger can do this.** The property is not true at any single statement.
A journal is a header and its lines, written by separate statements in one transaction. After the
header and before the last line, the journal is legitimately unbalanced. The only moment at which
"the lines sum to the header" is both meaningful and required is the end of the transaction. A
check that fires per statement must either refuse correct postings or carry a weaker predicate.
`V13` carries the weaker one ("no more than declared"), and that is why it cannot see an under-count
or an unbalanced journal. The same reasoning ADR 0024 applies to declarative constraints (condition
one: show the default cannot state the property) applies here to *immediate* triggers. A deferred
check is the only form that can state this property.

## Measurement (#119, Part 1)

The candidate was measured with the posting-throughput harness, as the
`journal-balance-trigger` variant (`src/test/resources/benchmark/variants/`):

- **What ran:** the function and constraint trigger exactly as below, against the baseline.
- **Legs:** 2, 10 and 200.
- **Concurrency:** 1 and 8.
- **Tenants:** one shared tenant, and one tenant per worker.
- **Accounts:** disjoint per worker.
- **Postings:** 300 per cell, after a 1,000-posting warm-up.
- **Setup:** PostgreSQL 18.4, pool 10, a 4-vCPU sandbox.
- **Order:** the matrix ran twice, once baseline first and once trigger first, because the harness
  showed a strong order effect. Whichever variant ran first was slower at every leg count. That
  is JIT and cache warm-up the 1,000-posting warm-up does not exhaust.

Comparing the variants in the **same position** (both second, so both warm):

Each pair is baseline / trigger.

| legs | tenants | conc | post/s | p50 ms | out of retries per 1000 |
| ---: | --- | ---: | --- | --- | --- |
| 2 | one | 1 | 106.7 / 101.6 | 9.0 / 9.5 | 0 / 0 |
| 2 | one | 8 | 112.0 / 98.9 | 8.2 / 8.9 | 63.3 / 56.7 |
| 2 | spread | 8 | 118.6 / 121.0 | 7.8 / 7.6 | 70.0 / 63.3 |
| 10 | one | 1 | 93.8 / 89.3 | 10.4 / 10.9 | 0 / 0 |
| 10 | one | 8 | 88.8 / 88.9 | 10.6 / 10.4 | 80.0 / 76.7 |
| 200 | one | 1 | 14.4 / 15.4 | 67.9 / 64.2 | 0 / 0 |
| 200 | one | 8 | 11.3 / 12.8 | 106.6 / 89.2 | 366.7 / 360.0 |
| 200 | spread | 8 | 10.8 / 12.5 | 114.1 / 88.4 | 373.3 / 356.7 |

And in the **first** position (both cold): 2 legs, one tenant, concurrency 1 gave 84.6 / 83.4
post/s and p50 11.1 / 11.4 ms. 200 legs gave 9.8 / 8.7 post/s and p50 100.5 / 116.3 ms.

**Reading:**

- **The trigger's cost is below this harness's resolution at every leg count.** Differences go
  both ways and stay inside the run-to-run spread of the same variant: about ±5% warm, about ±15%
  cold at 200 legs.
- **That matches what it does.** Once per journal it runs one aggregate over that journal's own
  lines, through `uq_journal_line_entry_number` `(organisation_id, journal_entry_id, line_number)`.
  Those are pages the engine's verification read has just touched.
- **It adds no serialization conflicts.** Its read takes `SIREAD` locks on its own journal's index
  range, which no other transaction writes. The out-of-retries rates and `xact_rollback` counts
  are the same with and without it.
- **The cost #361 was blocked on is the posting path's own contention, not this trigger.** The
  harness's first run (PR #411) found high retry-exhaustion rates at concurrency 4 and 8 even
  across separate tenants. That is a separate finding, reported on #119, and it does not bear on
  this decision.

## Decision

**Option (c): the deferred trigger prevents, the scheduled sweep detects.**

1. **One migration, `V46`**, adds `fn_journal_entry_balanced()` and the constraint trigger
   `trg_journal_entry_balanced`. It is `AFTER INSERT ON public.journal_entry DEFERRABLE INITIALLY
   DEFERRED FOR EACH ROW`. At commit, for each journal inserted in the transaction, it counts the
   journal's lines and sums each side in functional currency. It refuses the commit when the
   count is not `line_count` or a side is not the header's total. The refusal is SQLSTATE `23514`
   (`check_violation`), naming the constraint `trg_journal_entry_balanced` and the journal id,
   never an amount. The function is `SECURITY INVOKER` with
   `search_path = pg_catalog, public, pg_temp`. It schema-qualifies every table and function,
   writes nothing and returns `NULL`. Before it creates the trigger, `V46` proves the existing
   ledger with the same predicate. If a journal already breaks it, `V46` refuses, naming the
   first one, as `V40` does, because a repair is an accounting decision.
2. **`INSERT` only**, not `UPDATE`. Since `V42` the application role cannot `UPDATE`
   `journal_entry` or `journal_line`, and an `UPDATE` by the owner is outside what any trigger can
   bind (point 5). Lines appended to a committed journal are `V13`'s job (over-count), and with
   this trigger no journal can commit under-counted, so `V13`'s residual window (b) has no
   starting state left.
3. **The scheduled detector stays.** It is the control for everything this trigger cannot see:
   journals committed before `V46` (which `V46`'s pre-check covers once, at upgrade), writes with
   triggers disabled, and divergent lines (which `V40` already prevents). The sweep is cheap and
   already runs, and a guard without a detector behind it is a guard whose failure nobody sees.
4. **Fixtures write a journal in one transaction.** This is ADR 0020's fixture cost, now accepted.
   - `JournalSchemaFixture` gains a transactional builder: the header and its lines, in one
     `dsl.transaction`. Every test that writes a journal around the engine goes through it.
     Today that is 24 test files and about 190 call sites, most through `insertBalancedJournal`.
   - A test that needs an unbalanced journal in the database, to prove a detector or a refusal,
     plants it as the owner with `SET LOCAL session_replication_role = replica`, as the
     detector's own integration tests already do. This is the only way to commit one, and it
     says so where it happens.
5. **What it cannot bind, stated.** The owner (Flyway's role) and any superuser can still commit
   an unbalanced journal. They can `ALTER TABLE ... DISABLE TRIGGER` as the owner, or run with
   `session_replication_role = replica` as a superuser, which skips every trigger, constraint
   triggers included. This is `V13`'s limit and `V42`'s too. The application never holds either.
   `SET CONSTRAINTS ALL IMMEDIATE` does not bypass it; it only moves the check earlier.
6. **How a refusal surfaces.** At commit, the application's `JdbcTransactionManager` translates
   the `23514` (SQLSTATE class 23) into a `DataIntegrityViolationException` from `commit()`. The
   migration pull request's tests pin this. It is not a
   `ConcurrencyFailureException`, so `PostingTransactionBoundary` does not retry it. No correct
   caller sees it: the engine's own verification read refuses the same journal earlier, at the
   statement, with an accounting error code. The trigger is the backstop for writers that skip
   the engine, which is why "it names the transaction and not the write" is acceptable here.

### Amendments

- **ADR 0020**: the paragraph rejecting a deferred `CONSTRAINT TRIGGER` "on cost" is superseded
  by this record. The cost was measured and is below resolution. The fixture cost is paid once,
  by the transactional builder in point 4.
- **ADR 0024, condition four**: a trigger fires at the offending statement, **unless the property
  is not true at any single statement**. In that case it may be a deferred constraint trigger
  that fires once per aggregate at commit, with the cost measured by the posting benchmark and
  recorded in the ADR that admits it. Conditions one, two, three and five are unchanged and this
  trigger meets them: no declarative or immediate form can state the property; the engine already
  enforces it, so the trigger is a safety net; it only refuses; and its limits are in point 5,
  repeated in `V46`'s header and the accounting ERD.

### `V13`'s limits, restated against this decision

- **(a)** `line_count` is mutable. Closed for the application role by `V42` (no `UPDATE`).
  Unchanged for the owner.
- **(b)** Two concurrent appends to an under-count journal. Its precondition, a committed
  under-count journal, can no longer be produced by any role triggers bind. Closed except for the
  owner and superusers.
- **(c)** A new `journal_entry` stays insertable. It still is, as a reversal must be, but it can no
  longer commit empty, under-counted or unbalanced against its lines. Narrowed.
- **(d)** `V13` fires on `INSERT` only. Unchanged. `UPDATE` and `DELETE` of lines are `V42`'s
  revoke, for the application role.

## Consequences

- An unbalanced journal can no longer be committed by the application role, by any path. #54's
  row for the balance invariant can move from "detected" to "prevented, and detected".
- The repository has two triggers. Both are guards that only refuse, each admitted against ADR
  0024's conditions, and the second under the amended condition four. (`V50`, ADR 0052, later
  dropped `V13`'s: this is the repository's one trigger now.)
- Every test that writes a journal outside the engine changes in the migration pull request. That
  is the price ADR 0020 named; it is paid once, by a shared helper.
- The posting benchmark gains a reusable `variants` mechanism. A future trigger or index on the
  ledger tables is measured the same way before its migration is written.
- **Order effects in the harness are real.** A comparison between variants runs both orders, or
  compares like positions, as this record does. `docs/development/posting-benchmark.md` says so.
