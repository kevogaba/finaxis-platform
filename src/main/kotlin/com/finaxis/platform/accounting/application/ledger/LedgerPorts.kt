package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.domain.AccountingDates
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRequestStatus
import com.finaxis.platform.accounting.domain.PostingSide
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * A posting request before the database has given it an identity: the durable source lineage and
 * the dates the engine resolved. Never carries an `id`; the database default generates it.
 *
 * Carries no `postingRuleVersionId`. Issue #89 moved the idempotency claim ahead of leg
 * resolution, so the exact rule version - which the legs alone determine - is not yet known when
 * this is built; [JournalStore.markPosted] writes it once resolution has happened, for a request
 * this transaction actually claimed.
 */
data class NewPostingRequest(
    val organisationId: UUID,
    val branchId: UUID?,
    val sourceModule: String,
    val sourceEntityType: String,
    val sourceEntityId: UUID,
    val sourceReference: String,
    val eventCode: String,
    val fingerprint: String,
    val correctsPostingRequestId: UUID?,
    val dates: AccountingDates,
    val currencyCode: String,
    val narrative: String?,
    val actorId: UUID,
    val correlationId: String?,
    val requestId: String?,
    /** The mapping set the request names, or null (`posting_request.gl_account_mapping_set_id`). */
    val mappingSetId: UUID? = null,
)

/** A previously claimed request, read under `FOR UPDATE`. */
data class ExistingPostingRequest(
    val id: UUID,
    val status: PostingRequestStatus,
    val fingerprint: String,
)

/**
 * The outcome of the idempotency claim.
 *
 * [Claimed] means this transaction inserted the row and owns the posting. [Existing] means another
 * transaction already committed a row for the same source reference; it is returned locked, so the
 * caller decides between replay and conflict against a row that cannot change underneath it.
 */
sealed interface PostingRequestClaim {
    /** The row was inserted by this transaction. */
    data class Claimed(
        val postingRequestId: UUID,
    ) : PostingRequestClaim

    /** A committed row already existed for the source reference. */
    data class Existing(
        val request: ExistingPostingRequest,
    ) : PostingRequestClaim
}

/** A journal header before the database has given it an identity. */
data class NewJournalEntry(
    val organisationId: UUID,
    val branchId: UUID?,
    val postingRequestId: UUID,
    val fiscalPeriodId: UUID,
    val entryNumber: Long,
    val entryType: JournalEntryType,
    val reversesJournalEntryId: UUID?,
    val dates: AccountingDates,
    val currencyCode: String,
    val functionalCurrencyCode: String,
    val totalDebitFunctional: BigDecimal,
    val totalCreditFunctional: BigDecimal,
    val lineCount: Int,
    val narrative: String?,
    val postedAt: Instant,
    val actorId: UUID,
)

/** One journal line before insertion; the engine numbers lines from one in leg order. */
data class NewJournalLine(
    val organisationId: UUID,
    val journalEntryId: UUID,
    val lineNumber: Int,
    /** The header's declared `line_count`, which `fk_journal_line_entry_agreement` holds equal. */
    val entryLineCount: Int,
    val leg: PostingLeg,
    val branchId: UUID?,
    val fiscalPeriodId: UUID,
    val postingDate: java.time.LocalDate,
    val functionalCurrencyCode: String,
    val functionalAmount: BigDecimal,
    val exchangeRate: BigDecimal,
    val sourceModule: String,
    val actorId: UUID,
)

/**
 * The dimensions every line of a journal copies from the header it belongs to.
 *
 * `journal_line` denormalises branch, fiscal period, posting date and the functional currency so
 * the reporting reads can filter and group on the line alone, without joining the header back in.
 * That duplication is only safe while the copies agree. Since `V40` the database enforces it:
 * `fk_journal_line_entry_agreement` refuses a line whose copies differ from its header's, so the
 * verification read that compares them is the second line of defence, reached only when that key is
 * bypassed (a bulk load or a repair script run with triggers off).
 *
 * [currencyCode] is not a copy since `V48` (ADR 0050 decision 7): the header's transaction currency
 * is the one every line shares, or the functional currency when they are mixed. So a header in a
 * foreign currency requires every line to be in it, and a header in [functionalCurrencyCode]
 * admits any mix; that is the rule the verification read applies, and no key enforces it.
 */
data class JournalLineDimensions(
    val branchId: UUID?,
    val fiscalPeriodId: UUID,
    val postingDate: java.time.LocalDate,
    val currencyCode: String,
    val functionalCurrencyCode: String,
)

/**
 * How many stored lines disagree with their header, one count per denormalised dimension.
 *
 * [currency] counts the lines outside a header's **foreign** transaction currency, and is always
 * zero under a header in the functional currency, which admits a mix (ADR 0050 decision 7).
 *
 * Counted per dimension rather than as a single flag so a failure can name what diverged, which is
 * the difference between a diagnosable defect and a rolled-back transaction with no explanation.
 */
data class DivergentLineCounts(
    val branch: Int,
    val fiscalPeriod: Int,
    val postingDate: Int,
    val currency: Int,
    val functionalCurrency: Int,
) {
    /** The dimensions at least one line got wrong, named for a failure message. */
    val mismatched: List<String>
        get() =
            buildList {
                if (branch > 0) add("branch")
                if (fiscalPeriod > 0) add("fiscal period")
                if (postingDate > 0) add("posting date")
                if (currency > 0) add("currency")
                if (functionalCurrency > 0) add("functional currency")
            }
}

/** What the database says a journal's lines sum to, read back inside the posting transaction. */
data class JournalTotals(
    val debitFunctional: BigDecimal,
    val creditFunctional: BigDecimal,
    val lineCount: Int,
    val divergentLines: DivergentLineCounts,
)

/** A posting request as its callers see it: the durable lineage and where it got to. */
data class PostingRequestView(
    val id: UUID,
    val organisationId: UUID,
    val branchId: UUID?,
    val sourceModule: String,
    val sourceEntityType: String,
    val sourceEntityId: UUID,
    val sourceReference: String,
    val eventCode: String,
    val status: PostingRequestStatus,
    val postingRuleVersionId: UUID?,
    val correctsPostingRequestId: UUID?,
    val postingDate: java.time.LocalDate,
    val businessDate: java.time.LocalDate,
    val narrative: String?,
    val postedAt: Instant?,
    val requestedBy: UUID?,
    val correlationId: String?,
    val requestId: String?,
)

/** A posted journal as the engine and its callers see it. */
data class JournalEntryView(
    val id: UUID,
    val organisationId: UUID,
    val branchId: UUID?,
    val postingRequestId: UUID,
    val fiscalPeriodId: UUID,
    val entryNumber: Long,
    val entryType: JournalEntryType,
    val reversesJournalEntryId: UUID?,
    val postingDate: java.time.LocalDate,
    val businessDate: java.time.LocalDate,
    val currencyCode: String,
    val functionalCurrencyCode: String,
    val totalDebitFunctional: BigDecimal,
    val lineCount: Int,
    val narrative: String?,
    val postedAt: Instant,
    val postedBy: UUID?,
)

/**
 * A posted journal line as the engine and its callers see it.
 *
 * [exchangeRate] is the rate the line was posted at (`journal_line.exchange_rate`), functional
 * units per one unit of [currencyCode]; `1` for a line in the functional currency. A reversal
 * mirrors it with [amount] and [functionalAmount], so it negates the original in both currencies
 * at the original's rate (ADR 0050 decision 9).
 */
data class JournalLineView(
    val lineNumber: Int,
    val accountId: UUID,
    val side: PostingSide,
    val amount: BigDecimal,
    val currencyCode: String,
    val functionalAmount: BigDecimal,
    val exchangeRate: BigDecimal,
    val narrative: String?,
    val subledgerReference: String?,
    val sourceModule: String,
)

/**
 * Write port over `posting_request`, `journal_entry` and `journal_line`, plus the one read the
 * engine's replay needs.
 *
 * The only accounting code allowed to touch those generated tables is its persistence adapter, so
 * everything the engine needs is stated here in domain terms. Every method is organisation-scoped
 * by parameter rather than by ambient context, so a caller cannot forget the tenant.
 *
 * Every write requires an active transaction: a claim taken on an autocommit connection is a lock
 * released before the caller can use it.
 */
interface JournalStore {
    /**
     * Claims the source reference with `INSERT … ON CONFLICT DO NOTHING`, and when the row already
     * exists locks it `FOR UPDATE` and returns it.
     *
     * Never a bare insert: a unique violation aborts the whole transaction, including the product
     * module's own writes, so a duplicate could never be answered with the existing receipt.
     */
    fun claimPostingRequest(request: NewPostingRequest): PostingRequestClaim

    /** Inserts the header and returns its generated id. */
    fun insertJournalEntry(entry: NewJournalEntry): UUID

    /** Inserts every line in one statement. */
    fun insertJournalLines(lines: List<NewJournalLine>)

    /**
     * Re-reads the lines of a journal for the `INV-4` verification read: sums them, counts them,
     * and counts those whose denormalised dimensions disagree with [header].
     *
     * The header is passed in rather than its dimensions being read back out, because the
     * comparison is `IS DISTINCT FROM` and belongs in the same statement as the aggregates: a
     * nullable branch makes a value-by-value comparison in Kotlin get NULL wrong, and comparing
     * every line against one expected value detects lines disagreeing with *each other* as a
     * by-product. Answering it in the aggregate the read already performs costs one extra column
     * per dimension - no extra statement, no extra scan, and the same snapshot.
     */
    fun sumLines(
        organisationId: UUID,
        journalEntryId: UUID,
        header: JournalLineDimensions,
    ): JournalTotals

    /**
     * Moves the request to `POSTED`, stamps `posted_at`, and records the rule version that
     * resolved its legs.
     *
     * [postingRuleVersionId] is written here rather than at the claim, because the claim happens
     * before legs - and therefore the rule version - are resolved (issue #89). Null for a
     * reversal or a manual journal, exactly as the column has always documented.
     */
    fun markPosted(
        organisationId: UUID,
        postingRequestId: UUID,
        postedAt: Instant,
        postingRuleVersionId: UUID?,
        actorId: UUID,
    )

    /** Finds the journal a request produced, or null while it has none. */
    fun findJournalEntryForRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): JournalEntryView?

    /**
     * Every journal a request produced, in entry-number order, so the first is the primary (#519,
     * ADR 0061 D3). Empty while the request has none; a single-branch posting has one.
     */
    fun findJournalEntriesForRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): List<JournalEntryView>
}

/**
 * Read port over the journal tables for callers that only look: lineage, reversal, and later the
 * read models. Separate from [JournalStore] so the write port stays small enough to reason about
 * and a reader can be handed nothing that writes.
 *
 * Twelve reads against Detekt's eight-per-interface ceiling, suppressed rather than split: the
 * last four are the batched forms of four of the others, and a port that separated "read one" from
 * "read a page of the same thing" would hand an adapter two interfaces over one table for no reason
 * a caller could act on.
 */
@Suppress("TooManyFunctions")
interface JournalReadStore {
    /**
     * Whether the tenant holds an account mapping set with this id, in any state (#518, R7). Sets
     * are never deleted, so the answer is stable across a posting's transaction.
     */
    fun mappingSetExists(
        organisationId: UUID,
        mappingSetId: UUID,
    ): Boolean

    /** Finds a journal by id within a tenant, or null. */
    fun findJournalEntry(
        organisationId: UUID,
        journalEntryId: UUID,
    ): JournalEntryView?

    /**
     * Finds the journal a request produced, or null while it has none. Declared on both ports on
     * purpose: the engine's replay and every reader need it, and one adapter method serves both.
     */
    fun findJournalEntryForRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): JournalEntryView?

    /**
     * Every journal a request produced, in entry-number order: the first is the primary, the one
     * the request's source reference names (#519, ADR 0061 D3).
     */
    fun findJournalEntriesForRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): List<JournalEntryView>

    /** Finds the reversal of [journalEntryId], or null when it has not been reversed. */
    fun findReversalOf(
        organisationId: UUID,
        journalEntryId: UUID,
    ): JournalEntryView?

    /** Finds one request by id within a tenant, or null. */
    fun findPostingRequest(
        organisationId: UUID,
        postingRequestId: UUID,
    ): PostingRequestView?

    /**
     * Finds the request that replaces [postingRequestId] - the one naming it in
     * `corrects_posting_request_id` - or null while nothing has. At most one can exist.
     */
    fun findReplacementOf(
        organisationId: UUID,
        postingRequestId: UUID,
    ): PostingRequestView?

    /** Finds the request holding a source module's durable reference, or null. */
    fun findPostingRequestBySource(
        organisationId: UUID,
        sourceModule: String,
        sourceReference: String,
    ): PostingRequestView?

    // Port signature shared with the persistence adapter; a parameter object is a separate change.

    /**
     * The requests one business entity produced, newest first, from [beforeId] exclusive, at most
     * [pageSize] rows. Keyset over the time-ordered `id`, never `OFFSET` (`INV-15`).
     */
    @Suppress("LongParameterList")
    fun listPostingRequestsForEntity(
        organisationId: UUID,
        sourceModule: String,
        sourceEntityType: String,
        sourceEntityId: UUID,
        beforeId: UUID?,
        pageSize: Int,
    ): List<PostingRequestView>

    /**
     * Whether the tenant has posted any journal that is not an opening or the reversal of one
     * (`V71`, #520, ADR 0061 B2): an approved opening batch may be reversed only while nothing
     * else has moved the books. A tenant with none is answered `false`.
     */
    fun existsOutsideOpenings(organisationId: UUID): Boolean

    /** The lines of one journal in line order. Bounded by construction: a journal has few lines. */
    fun findJournalLines(
        organisationId: UUID,
        journalEntryId: UUID,
    ): List<JournalLineView>

    /**
     * The journals [postingRequestIds] produced, keyed by the request that produced each.
     *
     * The batched [findJournalEntryForRequest], for a reader hydrating a whole page of requests at
     * once. A request that wrote one journal per branch (V70) is keyed by its primary, the lowest
     * entry number, which is the origin's, so the key is total and nothing is silently dropped; a
     * request with no journal is simply absent.
     * Bounded by the caller's page size, which is where the ceiling of `INV-15` is checked.
     */
    fun findJournalEntriesForRequests(
        organisationId: UUID,
        postingRequestIds: Collection<UUID>,
    ): Map<UUID, JournalEntryView>

    /**
     * The lines of [journalEntryIds], grouped by journal and in line order within each.
     *
     * The batched [findJournalLines], and bounded the same way it is: a page of journals carries
     * the lines those journals carry, which a reader was going to fetch either way. Batching
     * changes how many round trips that costs, never how many rows come back.
     */
    fun findJournalLinesForEntries(
        organisationId: UUID,
        journalEntryIds: Collection<UUID>,
    ): Map<UUID, List<JournalLineView>>

    /**
     * The forward half of [findReplacementOf], batched (PST-21, #398): each of
     * [postingRequestIds] that another request names in `corrects_posting_request_id`, mapped to
     * that replacement's id. Served by `uq_posting_request_corrects`, which also makes each answer
     * at most one row; a request nothing replaces is absent.
     */
    fun findReplacementIds(
        organisationId: UUID,
        postingRequestIds: Collection<UUID>,
    ): Map<UUID, UUID>

    /**
     * The forward half of [findReversalOf], batched (PST-21, #398): each of [journalEntryIds] that
     * has been reversed, mapped to its reversal's id. Served by `uq_journal_entry_reversal_once`,
     * which also makes each answer at most one row; a journal not reversed is absent.
     */
    fun findReversalIds(
        organisationId: UUID,
        journalEntryIds: Collection<UUID>,
    ): Map<UUID, UUID>
}

/**
 * Allocates the gapless, tenant-scoped journal number from `reference_sequence`.
 *
 * `UPDATE … RETURNING` under the row lock, never a PostgreSQL sequence: auditors require gapless
 * numbering and a sequence loses it on every rollback. The lock serialises journal creation per
 * tenant, which is the design envelope's accepted cost.
 */
fun interface JournalNumberAllocator {
    /** Returns the next number, or null when the tenant has no `JOURNAL` counter at all. */
    fun nextEntryNumber(organisationId: UUID): Long?
}
