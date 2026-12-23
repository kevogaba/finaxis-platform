# Financial transaction atomicity

> A financial operation commits every durable effect it produces, or none of them. Core ledger
> consistency never depends on the outbox, JobRunr, or eventual reconstruction. See
> [ADR 0018](../adr/0018-financial-transaction-atomicity-invariant.md).

This is the implementer's guide to the accounting atomicity gate (GitHub issue #29): what is
guaranteed, how it is proven, and what a new financial write path must add.

## The invariant

For one balance-affecting operation, all of the following commit together or not at all:

- the source-domain mutation (the product module's own state);
- the subsidiary-ledger effect (the product-owned position);
- the general-ledger effect (posting request, journal entry, journal lines);
- the transition log;
- the audit row;
- the outbox record, when the change publishes an event.

There is exactly one documented exception: `AuditService.recordIndependently`, which uses
`REQUIRES_NEW` so a rejection or failure audit survives the rollback of the transaction that
produced it.

## How the wiring actually works

This repository has **no** custom jOOQ configuration, **no** custom `ConnectionProvider` or
`TransactionProvider`, and **no** explicit `@EnableTransactionManagement`. Everything comes from
Spring Boot's `JooqAutoConfiguration`:

```
@Transactional method
  └─ TransactionInterceptor          opens/commits via PlatformTransactionManager
       └─ DSLContext
            └─ DataSourceConnectionProvider
                 └─ TransactionAwareDataSourceProxy   ← binds the connection per thread
                      └─ HikariDataSource
```

The load-bearing property is the proxy: it hands a jOOQ statement the connection already bound to
the current thread's transaction, so jOOQ work joins that transaction instead of running on a
separate autocommit connection.

`JooqSpringTransactionWiringTests` asserts each layer, and — because type assertions alone cannot
prove behaviour — asserts that two jOOQ statements inside one `TransactionTemplate` report the same
`pg_current_xact_id()` while two statements outside any transaction report different ones.

## Connection affinity: the trap

**Assertions about durability must be made from a connection with no active transaction.**

`TransactionAwareDataSourceProxy` binds per thread. So:

| Where the assertion runs | What it sees |
| --- | --- |
| The thread holding the open transaction | That transaction's **uncommitted** state |
| A thread with no active transaction | Only **committed** state |

Reading through the same `DSLContext` on the thread that holds an open transaction therefore
returns the write you just made, whether or not it will ever commit. That reading proves nothing
about durability.

This is exactly what GitHub issue #12 hit. It reported a jOOQ write surviving a failing
`@Transactional` method across three "independent" mechanisms; the mechanisms were not independent,
they shared one ambient transaction and one connection.
`RollbackObservationArtifactIntegrationTests` keeps the explanation executable: three tests run the
identical failing operation and differ only in where the assertion's connection sits.

## The reusable fixture

`FinancialTransactionAtomicityFixture` is the harness every financial write path proves itself
against. Probes are supplied **per test**, so new accounting tables are covered by adding probes,
never by editing the harness.

```kotlin
data class AtomicityProbe(
    val name: String,
    val countRows: (DSLContext) -> Long,
)

class FinancialTransactionAtomicityFixture(
    dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
    probes: List<AtomicityProbe>,
) {
    fun snapshot(): Map<String, Long>

    fun <E : Throwable> assertRollsBackAtomically(
        expected: KClass<E>,
        operation: (TransactionStatus) -> Unit,
    ): E

    fun assertVisibleOnlyAfterCommit(
        expectedDeltas: Map<String, Long>,
        operation: () -> Unit,
    )

    fun assertLeavesNoTrace(
        expectedDeltas: Map<String, Long>,
        operation: () -> Unit,
    )

    fun assertDuplicateAppliesOnce(
        expectedDeltas: Map<String, Long>,
        operation: () -> PostingReceipt,
    ): Pair<PostingReceipt, PostingReceipt>
}
```

`assertDuplicateAppliesOnce` (#357) runs a boundary-owned operation twice, as a client retry would,
and asserts the probes move by `expectedDeltas` on the first attempt and not at all on the second,
with the second receipt the first one marked `replayed`. A product module registers its sub-ledger
probe and inherits the duplicate-request scenario: its own mutation must be conditional on its
durable source reference or on `!replayed`, or the second attempt moves it. The same holds for a
reversal (#398): a retried `reverseInTransaction` now returns the original receipt with
`replayed = true` instead of failing with `journal_already_reversed`, so a product gates its own
position change on `!replayed` or its durable reference exactly as it does for a posting.

`countRows` must run a single bounded query and must never open its own transaction: the fixture
evaluates it both inside the transaction under test and from a second, independent connection.

## Probes available today

`FoundationAtomicityProbes` covers the tables that exist now. An earlier revision of this table
listed only the first seven and described them as *"the tables that exist now"* while the source
already defined seventeen — every ledger and manual-journal probe issue #41 and issue #48 added was
missing, including the three this same document told the reader to expect.

Foundation:

| Probe | Covers |
| --- | --- |
| `organisationSettingRows(org, key)` | All rows for a setting key, effective or closed |
| `openOrganisationSettingRows(org, key)` | Only the currently effective row |
| `businessDateHistoryRows(org)` | Append-only business-date history |
| `advancedBusinessDateRows(org, expected)` | The business-date row itself, at an expected value |
| `auditEventRows(org, action, outcome)` | Audit rows for one action and outcome |
| `organisationTransitionLogRows(entityId)` | Append-only lifecycle transition log |
| `bootstrapSubmissionAttempts(org)` | The bootstrap row's attempt counter, which is updated rather than inserted |
| `outboxRecordRows(aggregateId)` | Namastack outbox rows mentioning an aggregate |
| `eventPublicationRows()` | Spring Modulith event publications |
| `branchRowVersion(branchId)` | A branch's `row_version`, bumped by every in-place write; the probe for the branch update (issue #165), a non-financial path that uses the fixture because its probes are generic |

Ledger, added by issue #41:

| Probe | Covers |
| --- | --- |
| `postingRequestRows(org)` | Posting requests |
| `journalEntryRows(org)` | Journal headers |
| `journalLineRows(org)` | Journal lines |
| `journalSequenceValue(org)` | The gapless `JOURNAL` counter — the one **UPDATE** the posting path performs, which counting appended rows cannot see roll back |

Manual journals, added by issue #48:

| Probe | Covers |
| --- | --- |
| `manualJournalRows(org)` | Draft headers |
| `manualJournalLineRows(org)` | Draft lines |
| `manualJournalTransitionLogRows(org)` | Append-only draft transition log |
| `manualJournalStatus(journalId)` | The draft's `POSTED` status, moved in the same transaction as the journal write |

HTTP idempotency, added by issue #358:

| Probe | Covers |
| --- | --- |
| `idempotencyRecordRows(org)` | `api_idempotency_record` rows in one organisation's scope: the `Idempotency-Key` row an `@IdempotentMutation(transaction = SERIALIZABLE)` route writes in the posting boundary's transaction, beside the journal and the product's sub-ledger |

Derived balances, added by issue #47:

| Probe | Covers |
| --- | --- |
| `glAccountDailyBalanceRows(org)` | Daily-balance projection rows — present so a test can assert the projection **does not move** inside a posting transaction, which is what keeps `INV-12` and the write-hotspot refusal honest |

Operator evidence, added by issue #387:

| Probe | Covers |
| --- | --- |
| `glAccountDailyBalanceRebuildRows(org)` | `gl_account_daily_balance_rebuild` rows, written in the rebuild's transaction beside the recomputed projection rows and the `daily_balance.rebuild` audit row (`DailyBalanceOperatorIntegrationTests`) |
| `manualJournalRevisionRows(org)` | `manual_journal_revision` rows, written in the amendment's transaction beside the replaced lines and the `journal.amend_manual` audit row (`ManualJournalRevisionIntegrationTests`) |

E1's writes, added by issues #518, #520 and #524:

| Probe | Covers |
| --- | --- |
| `accountMappingSetRows(org)` | Mapping sets, which a role posting reads and must never move |
| `openingBatchPosted(batchId)`, `openingBatchInStatus(batchId, status)` | The opening batch's status, moved with its `OPENING` journals |
| `openingBatchTransitionLogRows(org)` | The batch's append-only transition log |
| `appropriationInStatus(id, status)` | The appropriation's status, moved with its `APPROPRIATION` journal |
| `appropriationTransitionLogRows(org)` | The appropriation's append-only transition log |

`openOrganisationSettingRows` exists for a specific reason: a settings update **closes** the
previous time-effective row and inserts a replacement. Counting all rows for the key sees the
INSERT rolling back but cannot see the UPDATE rolling back. Both halves need a probe.

`outboxRecordRows` and `eventPublicationRows` use raw SQL deliberately — `outbox_record` and
`event_publication` are created by their starters outside Flyway and have no generated jOOQ
metadata.

## What the gate proves

`FinancialTransactionAtomicityIntegrationTests` covers the four failure modes issue #29 requires,
plus post-commit visibility:

| Case | Failure injected | Key assertion |
| --- | --- | --- |
| Application exception | Throw after a successful settings write | Both the INSERT and the closing UPDATE roll back; no audit row; no outbox row |
| Constraint violation | Duplicate `(organisation_id, setting_key, effective_from)` against `uq_organisation_setting_effective` | Earlier writes in the same transaction roll back |
| Failure after event registration | Throw after `BusinessDateService.advance` has written history, audit and the event | All three roll back; the business date is unchanged |
| Nested transactional services | Submit an already-submitted organisation, so the FSM rejects across two nested `@Transactional` proxies | Transition log and outbox unchanged; the `REQUIRES_NEW` rejection audit **survives** |
| Post-commit visibility | None — hold the transaction open | History, audit and outbox rows are invisible to a second connection until commit |

The branch update is not a financial path but proves itself on the same fixture
(`BranchUpdateAtomicityIntegrationTests`, issue #165): its row change and audit row roll back, and
become visible, together; two cycle-forming moves cannot both commit; and a close racing a move
under the branch being closed cannot leave a closed branch with an active child.

The accounting suites extend the same gate to the ledger's own write paths:

| Suite | What it proves atomic |
| --- | --- |
| `PostingEngineIntegrationTests` | Request, journal, lines and the gapless counter commit or roll back together |
| `PostingRetryEffectsIntegrationTests` | A serialization retry leaves no durable trace of the attempt that lost |
| `JournalReversalIntegrationTests` | A reversal's request, journal and lines, and the audit that records it |
| `ManualJournalIntegrationTests` | Approval's draft-status move and the journal it posts |
| `ManualJournalApiIntegrationTests` | Over HTTP: an approval failing at commit leaves the draft, journal, lines and idempotency row untouched, and the same-key retry then posts once; an approval that loses every serialization race is `409` and frees its key |
| `JournalApiIntegrationTests` | Over HTTP (#52): a reversal failing at commit leaves the idempotency row, request, journal, lines, gapless counter and `journal.reverse` audit row untouched and the same-key retry then reverses once; a replay of the key writes nothing; a reversal that loses every serialization race is `409 accounting.posting_retries_exhausted` and frees its key |
| `ReconciliationApiIntegrationTests` | Over HTTP (#52): a reconciliation run failing at commit leaves the evidence row and the idempotency row untouched and the same-key retry then records one run; a replay of the key records no second run. A run writes one append-only evidence row and moves no ledger state, so it registers those two probes, not the journal ones |
| `RollbackObservationArtifactIntegrationTests` | What a rolled-back posting leaves behind, observed rather than assumed |
| `SerializableIdempotentMutationIntegrationTests` | Over HTTP (#358): the idempotency row, the journal and a product sub-ledger probe commit or roll back together; a serialization retry re-acquires the key; concurrent same-key requests and replays of a posting, reversal, manual approval and reconciliation run move every probe once |
| `AccountMappingPostingIntegrationTests` | A role posting (#518): a duplicate applies once, and one refused after its claim leaves no trace |
| `InterBranchPostingIntegrationTests`, `InterBranchReversalIntegrationTests` | Linked journals (#519): a cross-branch posting or group reversal that fails after its journals were written leaves nothing, and a duplicate applies once |
| `OpeningBalanceApprovalAtomicityIntegrationTests` | Opening approval and reversal (#520): status, log, requests, journals, counter and audit row commit or roll back together |
| `YearEndCloseIntegrationTests` | The final period's close (#370): status, log row, audit row and closing journal together |
| `SurplusAppropriationAtomicityIntegrationTests` | Appropriation approval and reversal (#524): status, log, request, journal, counter and audit row together |

## Adding a probe for a new accounting table

1. Add a factory to `FoundationAtomicityProbes` returning an `AtomicityProbe` with a bounded,
   transaction-free `countRows`.
2. Include it in the probe list of the test that exercises the write path.
3. If the table is written by a closing-plus-inserting pattern, add **two** probes — one counting
   all rows, one counting only live rows — or the update half goes unproven.
4. For a table created outside Flyway, use raw SQL: there is no generated jOOQ metadata for it.

## Rules for new financial code

- Do not add an after-commit listener without an ADR. There is no `@TransactionalEventListener` or
  `@ApplicationModuleListener` in `src/main` today, and adding one changes this guarantee.
- Do not use `REQUIRES_NEW` in a posting path. The one legitimate use is an independent audit of a
  rejection, and it needs a stated reason.
- `recordIndependently` cannot reference rows created in the still-uncommitted enclosing
  transaction — `audit_event.organisation_id` is a `NOT NULL` foreign key, and the new transaction
  cannot see them. Use a pre-committed aggregate.
- After a constraint violation PostgreSQL aborts the whole transaction, so no compensating
  statement can run inside it. Assert from a fresh connection after rollback.

## Related documents

- [ADR 0018: Financial transaction atomicity invariant](../adr/0018-financial-transaction-atomicity-invariant.md)
- [ADR 0008: Namastack-only transactional outbox](../adr/0008-transactional-outbox-over-direct-amqp.md)
- [ADR 0007: Append-only audit log](../adr/0007-append-only-audit-log-and-redaction-policy.md)
- [Transactional outbox](transactional-outbox.md)
