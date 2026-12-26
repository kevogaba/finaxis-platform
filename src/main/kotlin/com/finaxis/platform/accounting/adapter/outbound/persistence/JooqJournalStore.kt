package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.ledger.DivergentLineCounts
import com.finaxis.platform.accounting.application.ledger.ExistingPostingRequest
import com.finaxis.platform.accounting.application.ledger.JournalEntryView
import com.finaxis.platform.accounting.application.ledger.JournalLineDimensions
import com.finaxis.platform.accounting.application.ledger.JournalLineView
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.JournalSearchCursor
import com.finaxis.platform.accounting.application.ledger.JournalSearchStore
import com.finaxis.platform.accounting.application.ledger.JournalStore
import com.finaxis.platform.accounting.application.ledger.JournalTotals
import com.finaxis.platform.accounting.application.ledger.NewJournalEntry
import com.finaxis.platform.accounting.application.ledger.NewJournalLine
import com.finaxis.platform.accounting.application.ledger.NewPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingRequestClaim
import com.finaxis.platform.accounting.application.ledger.PostingRequestView
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingRequestStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.jooq.keys.UQ_POSTING_REQUEST_SOURCE
import com.finaxis.platform.jooq.tables.records.JournalEntryRecord
import com.finaxis.platform.jooq.tables.records.PostingRequestRecord
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Select
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The `posting_request`, `journal_entry` and `journal_line` adapter behind [JournalStore] and
 * [JournalReadStore].
 *
 * Every statement carries the tenant predicate, and the two journal tables are only ever
 * **inserted**: there is no `UPDATE` or `DELETE` here for them to be written by, which is the
 * application-level half of `INV-5` until issue #54's `REVOKE` makes it physical. The one row
 * this class updates is the mutable `posting_request`, and only to flip it to `POSTED`.
 */
@Component
@Suppress("TooManyFunctions")
class JooqJournalStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : JournalStore,
    JournalReadStore,
    JournalSearchStore {
    /**
     * `INSERT … ON CONFLICT DO NOTHING RETURNING id`, then `FOR UPDATE` on the loser's row.
     *
     * When the row already exists - committed by an earlier transaction, or by a concurrent one
     * that the conflict check waited for - the insert returns nothing and the existing row is read
     * under an exclusive lock, so the engine's replay-or-conflict decision is made against a state
     * that cannot change until this transaction ends. A bare insert would raise a unique violation
     * and abort the caller's whole transaction instead.
     *
     * That replay is the `READ COMMITTED` account of it. The posting path now runs at
     * `SERIALIZABLE`, where a conflict with a row committed *after* this transaction's snapshot
     * aborts the insert with `40001` rather than quietly doing nothing, so the locking read below
     * never runs and there is no receipt to replay. A duplicate whose row was already committed
     * when this transaction took its snapshot still replays exactly as described. The retried
     * attempt is what restores the rest: it opens on a fresh snapshot that includes the winner, and
     * takes the replay branch.
     */
    override fun claimPostingRequest(request: NewPostingRequest): PostingRequestClaim {
        requireActiveTransaction("Claiming a posting request")
        val now = OffsetDateTime.now(clock)
        val claimed = insertClaim(request, now)
        if (claimed != null) {
            return PostingRequestClaim.Claimed(claimed)
        }
        val existing =
            dsl
                .select(
                    POSTING_REQUEST.ID,
                    POSTING_REQUEST.STATUS,
                    POSTING_REQUEST.REQUEST_FINGERPRINT,
                ).from(POSTING_REQUEST)
                .where(POSTING_REQUEST.ORGANISATION_ID.eq(request.organisationId))
                .and(POSTING_REQUEST.SOURCE_MODULE.eq(request.sourceModule))
                .and(POSTING_REQUEST.SOURCE_REFERENCE.eq(request.sourceReference))
                .forUpdate()
                .fetchOne()
        checkNotNull(existing) {
            "the claim inserted nothing yet no row holds the source reference; ON CONFLICT and " +
                "the locking read disagree. A defect, not a race - see this method's KDoc"
        }
        return PostingRequestClaim.Existing(
            ExistingPostingRequest(
                id = existing.value1().requireValue(),
                status = PostingRequestStatus.valueOf(existing.value2().requireValue()),
                fingerprint = existing.value3().requireValue(),
            ),
        )
    }

    /** Inserts the pending claim, returning its id, or null when the source reference is taken. */
    private fun insertClaim(
        request: NewPostingRequest,
        now: OffsetDateTime,
    ): UUID? =
        dsl
            .insertInto(POSTING_REQUEST)
            .set(POSTING_REQUEST.ORGANISATION_ID, request.organisationId)
            .set(POSTING_REQUEST.BRANCH_ID, request.branchId)
            .set(POSTING_REQUEST.SOURCE_MODULE, request.sourceModule)
            .set(POSTING_REQUEST.SOURCE_ENTITY_TYPE, request.sourceEntityType)
            .set(POSTING_REQUEST.SOURCE_ENTITY_ID, request.sourceEntityId)
            .set(POSTING_REQUEST.SOURCE_REFERENCE, request.sourceReference)
            .set(POSTING_REQUEST.EVENT_CODE, request.eventCode)
            .set(POSTING_REQUEST.REQUEST_FINGERPRINT, request.fingerprint)
            .set(POSTING_REQUEST.CORRECTS_POSTING_REQUEST_ID, request.correctsPostingRequestId)
            .set(POSTING_REQUEST.GL_ACCOUNT_MAPPING_SET_ID, request.mappingSetId)
            .set(POSTING_REQUEST.BUSINESS_DATE, request.dates.businessDate)
            .set(POSTING_REQUEST.TRANSACTION_DATE, request.dates.transactionDate)
            .set(POSTING_REQUEST.VALUE_DATE, request.dates.valueDate)
            .set(POSTING_REQUEST.POSTING_DATE, request.dates.postingDate)
            .set(POSTING_REQUEST.CURRENCY_CODE, request.currencyCode)
            .set(POSTING_REQUEST.NARRATIVE, request.narrative)
            .set(POSTING_REQUEST.STATUS, PostingRequestStatus.PENDING.name)
            .set(POSTING_REQUEST.CORRELATION_ID, request.correlationId)
            .set(POSTING_REQUEST.REQUEST_ID, request.requestId)
            .set(POSTING_REQUEST.CREATED_AT, now)
            .set(POSTING_REQUEST.CREATED_BY, request.actorId)
            .set(POSTING_REQUEST.UPDATED_AT, now)
            .set(POSTING_REQUEST.UPDATED_BY, request.actorId)
            .onConflictOnConstraint(UQ_POSTING_REQUEST_SOURCE)
            .doNothing()
            .returning(POSTING_REQUEST.ID)
            .fetchOne()
            ?.id

    override fun insertJournalEntry(entry: NewJournalEntry): UUID {
        requireActiveTransaction("Writing a journal entry")
        return dsl
            .insertInto(JOURNAL_ENTRY)
            .set(JOURNAL_ENTRY.ORGANISATION_ID, entry.organisationId)
            .set(JOURNAL_ENTRY.BRANCH_ID, entry.branchId)
            .set(JOURNAL_ENTRY.POSTING_REQUEST_ID, entry.postingRequestId)
            .set(JOURNAL_ENTRY.FISCAL_PERIOD_ID, entry.fiscalPeriodId)
            .set(JOURNAL_ENTRY.ENTRY_NUMBER, entry.entryNumber)
            .set(JOURNAL_ENTRY.ENTRY_TYPE, entry.entryType.name)
            .set(JOURNAL_ENTRY.REVERSES_JOURNAL_ENTRY_ID, entry.reversesJournalEntryId)
            .set(JOURNAL_ENTRY.BUSINESS_DATE, entry.dates.businessDate)
            .set(JOURNAL_ENTRY.TRANSACTION_DATE, entry.dates.transactionDate)
            .set(JOURNAL_ENTRY.VALUE_DATE, entry.dates.valueDate)
            .set(JOURNAL_ENTRY.POSTING_DATE, entry.dates.postingDate)
            .set(JOURNAL_ENTRY.CURRENCY_CODE, entry.currencyCode)
            .set(JOURNAL_ENTRY.FUNCTIONAL_CURRENCY_CODE, entry.functionalCurrencyCode)
            .set(JOURNAL_ENTRY.TOTAL_DEBIT_FUNCTIONAL, entry.totalDebitFunctional)
            .set(JOURNAL_ENTRY.TOTAL_CREDIT_FUNCTIONAL, entry.totalCreditFunctional)
            .set(JOURNAL_ENTRY.LINE_COUNT, entry.lineCount)
            .set(JOURNAL_ENTRY.NARRATIVE, entry.narrative)
            .set(JOURNAL_ENTRY.POSTED_AT, entry.postedAt.atOffset(ZoneOffset.UTC))
            .set(JOURNAL_ENTRY.CREATED_AT, OffsetDateTime.now(clock))
            .set(JOURNAL_ENTRY.CREATED_BY, entry.actorId)
            .returning(JOURNAL_ENTRY.ID)
            .fetchOne()
            .requireValue()
            .id
            .requireValue()
    }

    override fun insertJournalLines(lines: List<NewJournalLine>) {
        requireActiveTransaction("Writing journal lines")
        if (lines.isEmpty()) {
            return
        }
        val now = OffsetDateTime.now(clock)
        val insert =
            dsl.insertInto(
                JOURNAL_LINE,
                JOURNAL_LINE.ORGANISATION_ID,
                JOURNAL_LINE.JOURNAL_ENTRY_ID,
                JOURNAL_LINE.LINE_NUMBER,
                JOURNAL_LINE.ENTRY_LINE_COUNT,
                JOURNAL_LINE.GL_ACCOUNT_ID,
                JOURNAL_LINE.BRANCH_ID,
                JOURNAL_LINE.FISCAL_PERIOD_ID,
                JOURNAL_LINE.POSTING_DATE,
                JOURNAL_LINE.DIRECTION,
                JOURNAL_LINE.CURRENCY_CODE,
                JOURNAL_LINE.AMOUNT,
                JOURNAL_LINE.FUNCTIONAL_CURRENCY_CODE,
                JOURNAL_LINE.FUNCTIONAL_AMOUNT,
                JOURNAL_LINE.EXCHANGE_RATE,
                JOURNAL_LINE.MARKET_FUNCTIONAL_AMOUNT,
                JOURNAL_LINE.SOURCE_MODULE,
                JOURNAL_LINE.SUBLEDGER_REFERENCE,
                JOURNAL_LINE.NARRATIVE,
                JOURNAL_LINE.CREATED_AT,
                JOURNAL_LINE.CREATED_BY,
            )
        lines
            .fold(insert) { step, line ->
                step.values(
                    line.organisationId,
                    line.journalEntryId,
                    line.lineNumber,
                    line.entryLineCount,
                    line.leg.accountId,
                    line.branchId,
                    line.fiscalPeriodId,
                    line.postingDate,
                    line.leg.side.name,
                    line.leg.amount.currency,
                    line.leg.amount.amount,
                    line.functionalCurrencyCode,
                    line.functionalAmount,
                    line.exchangeRate,
                    line.leg.marketFunctionalAmount,
                    line.sourceModule,
                    line.leg.subledgerReference,
                    line.leg.narrative,
                    now,
                    line.actorId,
                )
            }.execute()
    }

    /**
     * The `INV-4` verification read: what the database holds, not what the engine believes it
     * wrote. `FILTER` aggregates in one statement, so the totals, the count and the per-dimension
     * divergence counts all come from the same snapshot.
     *
     * Each dimension is counted with `IS DISTINCT FROM`, which is NULL-safe in both directions:
     * `branch_id` is nullable, so a plain `<>` would let a NULL line pass against a non-NULL
     * header and vice versa - exactly the mismatch worth catching.
     *
     * The transaction currency is the exception (ADR 0050 decision 7): a header in the functional
     * currency admits lines in any mix, so only a header in a foreign currency counts the lines
     * outside it.
     */
    override fun sumLines(
        organisationId: UUID,
        journalEntryId: UUID,
        header: JournalLineDimensions,
    ): JournalTotals {
        val debit =
            DSL
                .sum(JOURNAL_LINE.FUNCTIONAL_AMOUNT)
                .filterWhere(JOURNAL_LINE.DIRECTION.eq(PostingSide.DEBIT.name))
        val credit =
            DSL
                .sum(JOURNAL_LINE.FUNCTIONAL_AMOUNT)
                .filterWhere(JOURNAL_LINE.DIRECTION.eq(PostingSide.CREDIT.name))
        val divergentBranch = countDiverging(JOURNAL_LINE.BRANCH_ID, header.branchId)
        val divergentPeriod = countDiverging(JOURNAL_LINE.FISCAL_PERIOD_ID, header.fiscalPeriodId)
        val divergentDate = countDiverging(JOURNAL_LINE.POSTING_DATE, header.postingDate)
        val divergentCurrency =
            if (header.currencyCode == header.functionalCurrencyCode) {
                DSL.count().filterWhere(DSL.falseCondition())
            } else {
                countDiverging(JOURNAL_LINE.CURRENCY_CODE, header.currencyCode)
            }
        val divergentFunctional =
            countDiverging(JOURNAL_LINE.FUNCTIONAL_CURRENCY_CODE, header.functionalCurrencyCode)
        val row =
            dsl
                .select(
                    debit,
                    credit,
                    DSL.count(),
                    divergentBranch,
                    divergentPeriod,
                    divergentDate,
                    divergentCurrency,
                    divergentFunctional,
                ).from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
                .and(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
                .fetchOne()
                .requireValue()
        return JournalTotals(
            debitFunctional = row.value1() ?: BigDecimal.ZERO,
            creditFunctional = row.value2() ?: BigDecimal.ZERO,
            lineCount = row.value3(),
            divergentLines =
                DivergentLineCounts(
                    branch = row.value4(),
                    fiscalPeriod = row.value5(),
                    postingDate = row.value6(),
                    currency = row.value7(),
                    functionalCurrency = row.value8(),
                ),
        )
    }

    /** `count(*) FILTER (WHERE field IS DISTINCT FROM expected)`, NULL-safe on both sides. */
    private fun <T> countDiverging(
        field: Field<T>,
        expected: T?,
    ) = DSL.count().filterWhere(field.isDistinctFrom(expected))

    override fun markPosted(
        organisationId: UUID,
        postingRequestId: UUID,
        postedAt: Instant,
        postingRuleVersionId: UUID?,
        actorId: UUID,
    ) {
        requireActiveTransaction("Marking a posting request posted")
        val updated =
            dsl
                .update(POSTING_REQUEST)
                .set(POSTING_REQUEST.STATUS, PostingRequestStatus.POSTED.name)
                .set(POSTING_REQUEST.POSTED_AT, postedAt.atOffset(ZoneOffset.UTC))
                .set(POSTING_REQUEST.POSTING_RULE_VERSION_ID, postingRuleVersionId)
                .set(POSTING_REQUEST.UPDATED_AT, OffsetDateTime.now(clock))
                .set(POSTING_REQUEST.UPDATED_BY, actorId)
                .set(POSTING_REQUEST.ROW_VERSION, POSTING_REQUEST.ROW_VERSION.plus(1))
                .where(POSTING_REQUEST.ORGANISATION_ID.eq(organisationId))
                .and(POSTING_REQUEST.ID.eq(postingRequestId))
                .and(POSTING_REQUEST.STATUS.eq(PostingRequestStatus.PENDING.name))
                .execute()
        check(updated == 1) {
            "posting_request $postingRequestId was not PENDING when the journal was written"
        }
    }

    override fun findJournalEntry(
        organisationId: UUID,
        journalEntryId: UUID,
    ): JournalEntryView? =
        dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.ID.eq(journalEntryId))
            .fetchOne()
            ?.let(::toView)

    /**
     * The primary of a request's journals, which is the lowest entry number: a posting across
     * branches writes several, and `fetchOne` would refuse two rows (#519, ADR 0061 D3).
     */
    override fun findJournalEntryForRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): JournalEntryView? =
        dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.POSTING_REQUEST_ID.eq(postingRequestId))
            .orderBy(JOURNAL_ENTRY.ENTRY_NUMBER)
            .limit(1)
            .fetchOne()
            ?.let(::toView)

    /**
     * Every journal a request wrote, lowest entry number first. Served by
     * `uq_journal_entry_posting_request_branch`, whose leading columns are the predicate.
     */
    override fun findJournalEntriesForRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): List<JournalEntryView> =
        dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.POSTING_REQUEST_ID.eq(postingRequestId))
            .orderBy(JOURNAL_ENTRY.ENTRY_NUMBER)
            .fetch()
            .map(::toView)

    override fun findVisibleJournal(
        organisationId: UUID,
        journalEntryId: UUID,
        visibleBranchIds: Set<UUID>?,
    ): JournalEntryView? =
        dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.ID.eq(journalEntryId))
            .and(visibleTo(visibleBranchIds))
            .fetchOne()
            ?.let(::toView)

    /** Served by `uq_journal_entry_number`, which also makes the answer at most one row. */
    override fun findVisibleJournalByNumber(
        organisationId: UUID,
        entryNumber: Long,
        visibleBranchIds: Set<UUID>?,
    ): JournalEntryView? =
        dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.ENTRY_NUMBER.eq(entryNumber))
            .and(visibleTo(visibleBranchIds))
            .fetchOne()
            ?.let(::toView)

    /** Null is every branch; a set admits only those branches, so a branchless row never. */
    private fun visibleTo(visibleBranchIds: Set<UUID>?): Condition =
        visibleBranchIds?.let { JOURNAL_ENTRY.BRANCH_ID.`in`(it) } ?: DSL.noCondition()

    @Suppress("LongParameterList")
    override fun search(
        organisationId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
        branchId: UUID?,
        fiscalPeriodId: UUID?,
        entryType: JournalEntryType?,
        after: JournalSearchCursor?,
        limit: Int,
    ): List<JournalEntryView> =
        searchQuery(
            organisationId,
            fromDate,
            toDate,
            branchId,
            fiscalPeriodId,
            entryType,
            after,
            limit,
        ).fetch()
            .map(::toView)

    /**
     * The search statement itself, exposed so a plan test can `EXPLAIN` exactly what runs.
     *
     * The window and the keyset ride `idx_journal_entry_posting_date` (`organisation_id,
     * posting_date, id`): a range on the date, read backwards in index order, so no sort, and the
     * `(posting_date, id) < (cursor)` row comparison resumes where the last page stopped. A
     * branch, a fiscal period or an entry type is a residual predicate over the rows the window
     * already bounds (at most a fiscal year and a day of them). Rendered by jOOQ, so every table
     * is the generated, schema-qualified one.
     */
    @Suppress("LongParameterList")
    internal fun searchQuery(
        organisationId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
        branchId: UUID?,
        fiscalPeriodId: UUID?,
        entryType: JournalEntryType?,
        after: JournalSearchCursor?,
        limit: Int,
    ): Select<JournalEntryRecord> =
        dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.POSTING_DATE.between(fromDate, toDate))
            .and(branchId?.let { JOURNAL_ENTRY.BRANCH_ID.eq(it) } ?: DSL.noCondition())
            .and(
                fiscalPeriodId?.let { JOURNAL_ENTRY.FISCAL_PERIOD_ID.eq(it) } ?: DSL.noCondition(),
            ).and(entryType?.let { JOURNAL_ENTRY.ENTRY_TYPE.eq(it.name) } ?: DSL.noCondition())
            .and(
                after?.let {
                    DSL
                        .row(JOURNAL_ENTRY.POSTING_DATE, JOURNAL_ENTRY.ID)
                        .lt(DSL.row(it.postingDate, it.id))
                } ?: DSL.noCondition(),
            ).orderBy(JOURNAL_ENTRY.POSTING_DATE.desc(), JOURNAL_ENTRY.ID.desc())
            .limit(limit)

    /** Served by `uq_journal_entry_reversal_once`, which also makes the answer at most one row. */
    override fun findReversalOf(
        organisationId: UUID,
        journalEntryId: UUID,
    ): JournalEntryView? =
        dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.REVERSES_JOURNAL_ENTRY_ID.eq(journalEntryId))
            .fetchOne()
            ?.let(::toView)

    override fun findPostingRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): PostingRequestView? =
        dsl
            .selectFrom(POSTING_REQUEST)
            .where(POSTING_REQUEST.ORGANISATION_ID.eq(organisationId))
            .and(POSTING_REQUEST.ID.eq(postingRequestId))
            .fetchOne()
            ?.let(::toRequestView)

    /**
     * Served by `uq_posting_request_corrects`, which is also what makes the answer at most one row.
     * Plain, not locking: the engine asks before its claim, and the claim's own insert into that
     * unique index is what decides a race the read could not see.
     */
    override fun findReplacementOf(
        organisationId: UUID,
        postingRequestId: UUID,
    ): PostingRequestView? =
        dsl
            .selectFrom(POSTING_REQUEST)
            .where(POSTING_REQUEST.ORGANISATION_ID.eq(organisationId))
            .and(POSTING_REQUEST.CORRECTS_POSTING_REQUEST_ID.eq(postingRequestId))
            .fetchOne()
            ?.let(::toRequestView)

    override fun mappingSetExists(
        organisationId: UUID,
        mappingSetId: UUID,
    ): Boolean =
        dsl.fetchExists(
            GL_ACCOUNT_MAPPING_SET,
            GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID
                .eq(organisationId)
                .and(GL_ACCOUNT_MAPPING_SET.ID.eq(mappingSetId)),
        )

    override fun findPostingRequestBySource(
        organisationId: UUID,
        sourceModule: String,
        sourceReference: String,
    ): PostingRequestView? =
        dsl
            .selectFrom(POSTING_REQUEST)
            .where(POSTING_REQUEST.ORGANISATION_ID.eq(organisationId))
            .and(POSTING_REQUEST.SOURCE_MODULE.eq(sourceModule))
            .and(POSTING_REQUEST.SOURCE_REFERENCE.eq(sourceReference))
            .fetchOne()
            ?.let(::toRequestView)

    /**
     * Served by `idx_posting_request_source_entity`; the `id < cursor` predicate walks the
     * time-ordered primary key backwards, so page fifty costs what page one costs.
     */
    @Suppress("LongParameterList")
    override fun listPostingRequestsForEntity(
        organisationId: UUID,
        sourceModule: String,
        sourceEntityType: String,
        sourceEntityId: UUID,
        beforeId: UUID?,
        pageSize: Int,
    ): List<PostingRequestView> =
        dsl
            .selectFrom(POSTING_REQUEST)
            .where(POSTING_REQUEST.ORGANISATION_ID.eq(organisationId))
            .and(POSTING_REQUEST.SOURCE_MODULE.eq(sourceModule))
            .and(POSTING_REQUEST.SOURCE_ENTITY_TYPE.eq(sourceEntityType))
            .and(POSTING_REQUEST.SOURCE_ENTITY_ID.eq(sourceEntityId))
            .and(beforeId?.let { POSTING_REQUEST.ID.lt(it) } ?: DSL.noCondition())
            .orderBy(POSTING_REQUEST.ID.desc())
            .limit(pageSize)
            .fetch(::toRequestView)

    /** One journal is the one-element case of the batch, so there is one query shape, not two. */
    override fun findJournalLines(
        organisationId: UUID,
        journalEntryId: UUID,
    ): List<JournalLineView> =
        findJournalLinesForEntries(organisationId, listOf(journalEntryId))[journalEntryId].orEmpty()

    /**
     * One entry per request: its primary, the lowest entry number (V70 allows one journal per
     * branch, so a request may have more than one).
     */
    override fun findJournalEntriesForRequests(
        organisationId: UUID,
        postingRequestIds: Collection<UUID>,
    ): Map<UUID, JournalEntryView> {
        if (postingRequestIds.isEmpty()) {
            return emptyMap()
        }
        // Lowest entry number last, so `associateBy` keeps the primary of a request that wrote
        // several journals (#519).
        return dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.POSTING_REQUEST_ID.`in`(postingRequestIds))
            .orderBy(JOURNAL_ENTRY.ENTRY_NUMBER.desc())
            .fetch()
            .associateBy({ it.postingRequestId.requireValue() }, ::toView)
    }

    /**
     * Ordered by journal then line so each group arrives in line order, which `groupBy` keeps.
     *
     * Served by `uq_journal_line_entry_number`, whose leading `(organisation_id, journal_entry_id)`
     * is exactly the predicate, so the batch is one index scan rather than one per journal.
     */
    override fun findJournalLinesForEntries(
        organisationId: UUID,
        journalEntryIds: Collection<UUID>,
    ): Map<UUID, List<JournalLineView>> {
        if (journalEntryIds.isEmpty()) {
            return emptyMap()
        }
        return dsl
            .select(
                JOURNAL_LINE.JOURNAL_ENTRY_ID,
                JOURNAL_LINE.LINE_NUMBER,
                JOURNAL_LINE.GL_ACCOUNT_ID,
                JOURNAL_LINE.DIRECTION,
                JOURNAL_LINE.AMOUNT,
                JOURNAL_LINE.CURRENCY_CODE,
                JOURNAL_LINE.FUNCTIONAL_AMOUNT,
                JOURNAL_LINE.NARRATIVE,
                JOURNAL_LINE.SUBLEDGER_REFERENCE,
                JOURNAL_LINE.SOURCE_MODULE,
                JOURNAL_LINE.EXCHANGE_RATE,
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.JOURNAL_ENTRY_ID.`in`(journalEntryIds))
            .orderBy(JOURNAL_LINE.JOURNAL_ENTRY_ID, JOURNAL_LINE.LINE_NUMBER)
            .fetch()
            .groupBy({ row -> row.value1().requireValue() }) { row ->
                JournalLineView(
                    lineNumber = row.value2().requireValue(),
                    accountId = row.value3().requireValue(),
                    side = PostingSide.valueOf(row.value4().requireValue()),
                    amount = row.value5().requireValue(),
                    currencyCode = row.value6().requireValue(),
                    functionalAmount = row.value7().requireValue(),
                    narrative = row.value8(),
                    subledgerReference = row.value9(),
                    sourceModule = row.value10().requireValue(),
                    exchangeRate = row.value11().requireValue(),
                )
            }
    }

    /**
     * `corrects_posting_request_id IN (...)` implies the column is not null, so the planner
     * proves `uq_posting_request_corrects`' partial predicate and the read is one index probe per
     * id (`AccountingQueryPlanTests` asserts the plan): no index of its own is needed.
     */
    override fun findReplacementIds(
        organisationId: UUID,
        postingRequestIds: Collection<UUID>,
    ): Map<UUID, UUID> {
        if (postingRequestIds.isEmpty()) {
            return emptyMap()
        }
        return dsl
            .select(POSTING_REQUEST.CORRECTS_POSTING_REQUEST_ID, POSTING_REQUEST.ID)
            .from(POSTING_REQUEST)
            .where(POSTING_REQUEST.ORGANISATION_ID.eq(organisationId))
            .and(POSTING_REQUEST.CORRECTS_POSTING_REQUEST_ID.`in`(postingRequestIds))
            .fetch()
            .associate { row -> row.value1().requireValue() to row.value2().requireValue() }
    }

    /** The same shape over `uq_journal_entry_reversal_once`. */
    override fun existsOutsideOpenings(organisationId: UUID): Boolean {
        val reversed = JOURNAL_ENTRY.`as`("reversed")
        val opening = JournalEntryType.OPENING.name
        return dsl.fetchExists(
            DSL
                .selectOne()
                .from(JOURNAL_ENTRY)
                .leftJoin(reversed)
                .on(reversed.ORGANISATION_ID.eq(JOURNAL_ENTRY.ORGANISATION_ID))
                .and(reversed.ID.eq(JOURNAL_ENTRY.REVERSES_JOURNAL_ENTRY_ID))
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
                .and(JOURNAL_ENTRY.ENTRY_TYPE.ne(opening))
                .andNot(
                    JOURNAL_ENTRY.ENTRY_TYPE
                        .eq(JournalEntryType.REVERSAL.name)
                        .and(reversed.ENTRY_TYPE.isNotDistinctFrom(opening)),
                ),
        )
    }

    override fun findReversalIds(
        organisationId: UUID,
        journalEntryIds: Collection<UUID>,
    ): Map<UUID, UUID> {
        if (journalEntryIds.isEmpty()) {
            return emptyMap()
        }
        return dsl
            .select(JOURNAL_ENTRY.REVERSES_JOURNAL_ENTRY_ID, JOURNAL_ENTRY.ID)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.REVERSES_JOURNAL_ENTRY_ID.`in`(journalEntryIds))
            .fetch()
            .associate { row -> row.value1().requireValue() to row.value2().requireValue() }
    }

    private fun toRequestView(record: PostingRequestRecord) =
        PostingRequestView(
            id = record.id.requireValue(),
            organisationId = record.organisationId.requireValue(),
            branchId = record.branchId,
            sourceModule = record.sourceModule.requireValue(),
            sourceEntityType = record.sourceEntityType.requireValue(),
            sourceEntityId = record.sourceEntityId.requireValue(),
            sourceReference = record.sourceReference.requireValue(),
            eventCode = record.eventCode.requireValue(),
            status = PostingRequestStatus.valueOf(record.status.requireValue()),
            postingRuleVersionId = record.postingRuleVersionId,
            correctsPostingRequestId = record.correctsPostingRequestId,
            postingDate = record.postingDate.requireValue(),
            businessDate = record.businessDate.requireValue(),
            narrative = record.narrative,
            postedAt = record.postedAt?.toInstant(),
            requestedBy = record.createdBy,
            correlationId = record.correlationId,
            requestId = record.requestId,
        )

    private fun toView(record: JournalEntryRecord) =
        JournalEntryView(
            id = record.id.requireValue(),
            organisationId = record.organisationId.requireValue(),
            branchId = record.branchId,
            postingRequestId = record.postingRequestId.requireValue(),
            fiscalPeriodId = record.fiscalPeriodId.requireValue(),
            entryNumber = record.entryNumber.requireValue(),
            entryType = JournalEntryType.valueOf(record.entryType.requireValue()),
            reversesJournalEntryId = record.reversesJournalEntryId,
            postingDate = record.postingDate.requireValue(),
            businessDate = record.businessDate.requireValue(),
            currencyCode = record.currencyCode.requireValue(),
            functionalCurrencyCode = record.functionalCurrencyCode.requireValue(),
            totalDebitFunctional = record.totalDebitFunctional.requireValue(),
            lineCount = record.lineCount.requireValue(),
            narrative = record.narrative,
            postedAt = record.postedAt.requireValue().toInstant(),
            postedBy = record.createdBy,
        )

    private fun requireActiveTransaction(operation: String) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "$operation must run inside the posting transaction."
        }
    }
}
