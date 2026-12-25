package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.GlAccountNameLookup
import com.finaxis.platform.accounting.application.JournalActors
import com.finaxis.platform.accounting.application.RecordActorLookup
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * A posting request together with the journal it produced, read in either direction.
 *
 * [journal] is null only for a request that is `PENDING` inside another, still-open transaction -
 * which a reader outside that transaction never observes - so in practice a lineage always
 * carries its journal. The type keeps the null because the store cannot promise otherwise.
 *
 * The two forward pointers (PST-21, #398) answer "what happened to this posting since":
 * [reversedByJournalEntryId] is the reversal of [journal], and [correctedByPostingRequestId] is the
 * request that replaced [request] after that reversal (the one naming it in
 * `corrects_posting_request_id`). Each is null until it happens, and each is read through the
 * unique index on its backward column, so a lineage is complete in both directions without a
 * scan. [PostingRequestView.correctsPostingRequestId] remains the backward pointer.
 *
 * [accountNames] holds the code and present name of every account [lines] are on, and [actors] the
 * people behind the journal. Only [PostingLineageService.findByJournal], the read people see, fills
 * them.
 */
data class PostingLineage(
    val request: PostingRequestView,
    val journal: JournalEntryView?,
    val lines: List<JournalLineView>,
    val reversedByJournalEntryId: UUID? = null,
    val correctedByPostingRequestId: UUID? = null,
    val accountNames: Map<UUID, GlAccountName> = emptyMap(),
    val actors: JournalActors? = null,
)

/** One bounded page of lineages for a business entity, newest request first. */
data class PostingLineagePage(
    val items: List<PostingLineage>,
    val nextCursor: UUID?,
)

/**
 * Source lineage, answered in both directions through the public application layer.
 *
 * *Forward*: from the durable source identity a product module holds - its module and reference,
 * or its business entity - to the request and journal accounting recorded for it. *Backward*: from
 * a journal an accountant is looking at to the business transaction that caused it. Both are what
 * issue #42 means by *"queryable in both directions"*, and both stop at the descriptive
 * `source_entity_id`: accounting holds no foreign key into a product module (`INV-16`), so the
 * last hop into the product's own records is the product module's to make.
 *
 * Every read is permission-gated on `journal.view`, tenant-scoped by parameter, and bounded: a
 * business entity may have produced many postings, so that listing is keyset-paginated over the
 * request id and capped at the platform page-size ceiling (`INV-15`).
 */
@Service
class PostingLineageService(
    private val journals: JournalReadStore,
    private val permissions: AccountingPermissionGuard,
    private val pagination: PaginationProperties,
    private val access: JournalAccess,
    private val accountNames: GlAccountNameLookup,
    private val actors: RecordActorLookup,
) {
    /** The lineage recorded for a source module's durable reference, or null. */
    @Transactional(readOnly = true)
    fun findBySource(query: SourceLineageQuery): PostingLineage? {
        requireView(query.actorId, query.organisationId)
        return journals
            .findPostingRequestBySource(
                query.organisationId,
                query.sourceModule,
                query.sourceReference,
            )?.let { lineage(query.organisationId, it) }
    }

    /**
     * The lineage of one journal, back to the business transaction that produced it, or null when
     * a tenant-wide reader asks for a journal that does not exist.
     *
     * Branch-aware (ADR 0051 decision 9): the journal is opened through [JournalAccess], so a
     * branch-scoped reader sees the lineage of its own branch's journals only and is refused with
     * the same 403 for any other journal, an unknown id included.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun findByJournal(query: JournalLineageQuery): PostingLineage? {
        val journal =
            access.visibleById(query.organisationId, query.actorId, query.journalEntryId)
                ?: return null
        val request =
            checkNotNull(
                journals.findPostingRequest(query.organisationId, journal.postingRequestId),
            ) {
                "journal_entry ${journal.id} references posting_request " +
                    "${journal.postingRequestId}, which does not exist; the foreign key forbids this"
            }
        val lines = journals.findJournalLines(query.organisationId, journal.id)
        return forward(
            query.organisationId,
            PostingLineage(
                request = request,
                journal = journal,
                lines = lines,
                accountNames =
                    accountNames.find(query.organisationId, lines.map { it.accountId }),
                actors =
                    actors.ofJournals(query.organisationId, listOf(journal.id))[journal.id],
            ),
        )
    }

    /** Every posting a business entity produced, newest first, one bounded page at a time. */
    @Transactional(readOnly = true)
    fun listForSourceEntity(query: SourceEntityLineageQuery): PostingLineagePage {
        requireView(query.actorId, query.organisationId)
        val pageSize = query.pageSize ?: pagination.defaultPageSize
        if (pageSize < 1 || pageSize > pagination.maxPageSize) {
            throw InvalidOperationException(
                code = PAGE_SIZE_OUT_OF_RANGE,
                safeDetail = "The page size must be between 1 and ${pagination.maxPageSize}.",
            )
        }
        val requests =
            journals.listPostingRequestsForEntity(
                organisationId = query.organisationId,
                sourceModule = query.sourceModule,
                sourceEntityType = query.sourceEntityType,
                sourceEntityId = query.sourceEntityId,
                beforeId = query.cursor,
                pageSize = pageSize,
            )
        return PostingLineagePage(
            items = hydrate(query.organisationId, requests),
            nextCursor = if (requests.size < pageSize) null else requests.last().id,
        )
    }

    /**
     * Joins a page of requests to their journals and lines in two queries, not two per request.
     *
     * The per-item path this replaces cost `1 + 2N` round trips, so a full page at the platform
     * ceiling of a hundred was two hundred and one (issue #96). The rows fetched are the same rows
     * either way - a page's requests, their journals, and those journals' lines - so the bound is
     * unchanged and only the number of round trips moves. Order is the page's own: requests stay in
     * the order the keyset query returned them, and lines stay in line order within each journal.
     */
    private fun hydrate(
        organisationId: UUID,
        requests: List<PostingRequestView>,
    ): List<PostingLineage> {
        if (requests.isEmpty()) {
            return emptyList()
        }
        val entries = journals.findJournalEntriesForRequests(organisationId, requests.map { it.id })
        val lines =
            journals.findJournalLinesForEntries(organisationId, entries.values.map { it.id })
        val replacements = journals.findReplacementIds(organisationId, requests.map { it.id })
        val reversals = journals.findReversalIds(organisationId, entries.values.map { it.id })
        return requests.map { request ->
            val journal = entries[request.id]
            PostingLineage(
                request = request,
                journal = journal,
                lines = journal?.let { lines[it.id] }.orEmpty(),
                reversedByJournalEntryId = journal?.let { reversals[it.id] },
                correctedByPostingRequestId = replacements[request.id],
            )
        }
    }

    /** One lineage's forward pointers, through the same two batched reads a page uses. */
    private fun forward(
        organisationId: UUID,
        lineage: PostingLineage,
    ): PostingLineage {
        val journalId = lineage.journal?.id
        return lineage.copy(
            reversedByJournalEntryId =
                journalId?.let { journals.findReversalIds(organisationId, listOf(it))[it] },
            correctedByPostingRequestId =
                lineage.request.id.let {
                    journals.findReplacementIds(organisationId, listOf(it))[it]
                },
        )
    }

    private fun lineage(
        organisationId: UUID,
        request: PostingRequestView,
    ): PostingLineage {
        val journal = journals.findJournalEntryForRequest(organisationId, request.id)
        return forward(
            organisationId,
            PostingLineage(
                request = request,
                journal = journal,
                lines =
                    journal?.let { journals.findJournalLines(organisationId, it.id) }.orEmpty(),
            ),
        )
    }

    private fun requireView(
        actorId: UUID,
        organisationId: UUID,
    ) = permissions.requireTenantPermission(
        actorId,
        organisationId,
        AccountingPermissions.JOURNAL_VIEW,
    )

    private companion object {
        const val PAGE_SIZE_OUT_OF_RANGE = "accounting.page_size_out_of_range"
    }
}

/** Forward lineage by the source module's durable reference. */
data class SourceLineageQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val sourceModule: String,
    val sourceReference: String,
)

/** Backward lineage from a journal. */
data class JournalLineageQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val journalEntryId: UUID,
)

/** Forward lineage from a business entity, keyset-paginated over the request id. */
data class SourceEntityLineageQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val sourceModule: String,
    val sourceEntityType: String,
    val sourceEntityId: UUID,
    val pageSize: Int? = null,
    val cursor: UUID? = null,
)
