package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingBranchVisibility
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.GlAccountNameLookup
import com.finaxis.platform.accounting.application.JournalActors
import com.finaxis.platform.accounting.application.RecordActorLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.ReportWindowPolicy
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Read port over `journal_entry` for the journal search and the by-number lookup (#52).
 *
 * Separate from [JournalReadStore], which is the posting engine's and the lineage's port, so the
 * search shape (a window, a keyset, optional filters) has one home and the older port does not
 * grow past what its fakes implement. Every method is organisation-scoped by parameter.
 */
interface JournalSearchStore {
    /**
     * One keyset page of the journals posted from [fromDate] to [toDate], both included, newest
     * first (`posting_date` then `id`, both descending), starting after [after] when it is set,
     * at most [limit] rows. Served by `idx_journal_entry_posting_date`, so page fifty costs what
     * page one costs; never `OFFSET` (`INV-15`).
     */
    @Suppress("LongParameterList")
    fun search(
        organisationId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
        branchId: UUID?,
        fiscalPeriodId: UUID?,
        entryType: JournalEntryType?,
        after: JournalSearchCursor?,
        limit: Int,
    ): List<JournalEntryView>

    /**
     * Finds a journal by id within a tenant, or null. [visibleBranchIds] null is every branch (a
     * tenant-wide reader); otherwise only a journal of one of those branches is found, so the
     * store never answers for a row the caller may not see, and a branchless journal is invisible.
     */
    fun findVisibleJournal(
        organisationId: UUID,
        journalEntryId: UUID,
        visibleBranchIds: Set<UUID>?,
    ): JournalEntryView?

    /** [findVisibleJournal] by the gapless entry number, served by `uq_journal_entry_number`. */
    fun findVisibleJournalByNumber(
        organisationId: UUID,
        entryNumber: Long,
        visibleBranchIds: Set<UUID>?,
    ): JournalEntryView?
}

/**
 * Where a journal search resumes: the last journal of the previous page. Both halves are public
 * facts about the caller's own journals (a posting date and a time-ordered id), so the cursor is
 * a plain pair and not a seal: ADR 0051 decision 6 (the amendment for the journal search) names
 * `(posting_date, id)` a public, non-secret keyset tuple. Every statement is tenant-filtered and
 * bounded by the request's own window, so a foreign or out-of-window pair only moves where the
 * walk starts inside the caller's own window.
 */
data class JournalSearchCursor(
    val postingDate: LocalDate,
    val id: UUID,
)

/** A request for one page of journals; [pageSize] null takes the platform default. */
data class JournalSearchQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val branchId: UUID? = null,
    val fiscalPeriodId: UUID? = null,
    val entryType: JournalEntryType? = null,
    val after: JournalSearchCursor? = null,
    val pageSize: Int? = null,
)

/** One page of journal headers and who is behind each; [next] is null on the last page. */
data class JournalSearchPage(
    val items: List<JournalEntryView>,
    val next: JournalSearchCursor?,
    val pageSize: Int,
    val actors: Map<UUID, JournalActors> = emptyMap(),
)

/**
 * A posted journal as the REST surface reads it: the header, its lines in line order and the
 * reversal that cancelled it, when there is one, with the code and present name of every account
 * its lines are on and the people behind it. A read of it by [JournalQueryService] also carries
 * [posting], the journals of the same posting the caller may see, and [reversedOnlyBy], the
 * product module that alone may reverse it. Carries no posting-request fingerprint and no facts:
 * those stay in the ledger.
 */
data class PostedJournal(
    val header: JournalEntryView,
    val lines: List<JournalLineView>,
    val reversedByJournalEntryId: UUID?,
    val accountNames: Map<UUID, GlAccountName>,
    val actors: JournalActors?,
    val posting: List<JournalEntryView>? = null,
    val reversedOnlyBy: String? = null,
)

/**
 * Who may see which journal (ADR 0051 decision 9, ADR 0030 point 5): `journal.view` held
 * tenant-wide sees every journal, and held on a branch sees that branch's journals while the
 * branch is `ACTIVE`.
 *
 * The decision comes from the guard alone, **before any store read**
 * ([AccountingPermissionGuard.branchVisibility]): a caller who holds the view nowhere is refused
 * at once, and a branch-scoped caller's lookup is restricted to its visible branches in the query
 * itself, so the store never answers for a row the caller may not see. A caller who holds the view
 * tenant-wide learns the truth: an unknown id is `null`. A branch-scoped caller gets **one**
 * refusal, the named 403, for an unknown id, a journal of another branch, a branchless journal and
 * a branch that is no longer active alike, so the answer is no oracle for which journals exist.
 *
 * `@GatedRead` on both entries: each asks the guard before it touches the store, which
 * `PermissionFreeReadRuleTests` verifies, and so a service that calls either is itself gated.
 */
@Component
class JournalAccess(
    private val permissions: AccountingPermissionGuard,
    private val search: JournalSearchStore,
    private val journals: JournalReadStore,
) {
    /** The journals [header]'s posting wrote that [actorId] may see, the primary first. */
    @GatedRead
    fun visiblePosting(
        header: JournalEntryView,
        actorId: UUID,
    ): List<JournalEntryView> {
        val visible = visibleBranches(header.organisationId, actorId)
        return journals
            .findJournalEntriesForRequest(header.organisationId, header.postingRequestId)
            .filter { visible == null || it.branchId in visible }
    }

    /** The journal [journalEntryId] when [actorId] may see it, null when it does not exist. */
    @GatedRead
    fun visibleById(
        organisationId: UUID,
        actorId: UUID,
        journalEntryId: UUID,
    ): JournalEntryView? {
        val visible = visibleBranches(organisationId, actorId)
        return search.findVisibleJournal(organisationId, journalEntryId, visible)
            ?: refuseIfScoped(visible)
    }

    /** The journal numbered [entryNumber] when [actorId] may see it, null when none exists. */
    @GatedRead
    fun visibleByNumber(
        organisationId: UUID,
        actorId: UUID,
        entryNumber: Long,
    ): JournalEntryView? {
        val visible = visibleBranches(organisationId, actorId)
        return search.findVisibleJournalByNumber(organisationId, entryNumber, visible)
            ?: refuseIfScoped(visible)
    }

    /** Null for a tenant-wide reader; the visible branches otherwise; a refusal for none. */
    private fun visibleBranches(
        organisationId: UUID,
        actorId: UUID,
    ): Set<UUID>? =
        when (
            val visibility =
                permissions.branchVisibility(
                    actorId,
                    organisationId,
                    AccountingPermissions.JOURNAL_VIEW,
                )
        ) {
            is AccountingBranchVisibility.TenantWide -> {
                null
            }

            is AccountingBranchVisibility.Branches -> {
                visibility.branchIds.ifEmpty {
                    throw MissingPermissionException(AccountingPermissions.JOURNAL_VIEW)
                }
            }
        }

    /** A miss: the truth (null) for a tenant-wide reader, the one named 403 for a scoped one. */
    private fun refuseIfScoped(visible: Set<UUID>?): JournalEntryView? =
        if (visible == null) {
            null
        } else {
            throw MissingPermissionException(AccountingPermissions.JOURNAL_VIEW)
        }
}

/**
 * Completes a journal the caller may already see: its lines, what reversed it and what alone may,
 * what its accounts are called and who is behind it. It checks no permission, so only a service
 * that found the header through [JournalAccess] may call it.
 */
@Component
class PostedJournalAssembler(
    private val journals: JournalReadStore,
    private val accountNames: GlAccountNameLookup,
    private val actors: RecordActorLookup,
    private val ownership: JournalReversalOwnership,
) {
    /** Who is behind each of [headers], all of one tenant, in one read. */
    fun actorsOf(headers: List<JournalEntryView>): Map<UUID, JournalActors> {
        val organisationId = headers.firstOrNull()?.organisationId ?: return emptyMap()
        return actors.ofJournals(organisationId, headers.map { it.id })
    }

    /** The whole journal of [header]. */
    fun of(header: JournalEntryView): PostedJournal {
        val lines = journals.findJournalLines(header.organisationId, header.id)
        return PostedJournal(
            header = header,
            lines = lines,
            reversedByJournalEntryId =
                journals.findReversalIds(header.organisationId, listOf(header.id))[header.id],
            accountNames = accountNames.find(header.organisationId, lines.map { it.accountId }),
            actors = actorsOf(listOf(header))[header.id],
            reversedOnlyBy = ownership.ownerOf(lines),
        )
    }
}

/**
 * The posted-journal reads of the REST surface (#52): a search over a bounded window, and one
 * journal by id or by its gapless entry number.
 *
 * Every read is permission-gated on `journal.view` and **branch-aware** (ADR 0051 decision 9): see
 * [JournalAccess] for the rule that decides one journal, and [search] for the filtered list.
 * Tenant-filtered and bounded: the window is at most [ReportWindowPolicy.MAXIMUM_RANGE_DAYS] days
 * (the one window rule every report shares) and a page is capped by
 * `finaxis.pagination.max-page-size`. A page size outside the bounds is a 400
 * `invalid_parameter`, never a 500.
 */
@Service
class JournalQueryService(
    private val access: JournalAccess,
    private val posted: PostedJournalAssembler,
    private val search: JournalSearchStore,
    private val permissions: AccountingPermissionGuard,
    private val tenants: AccountingTenantLookup,
    private val pagination: PaginationProperties,
) {
    /**
     * One keyset page of the journals posted in the window, newest first.
     *
     * With a `branchId` the caller needs `journal.view` at that branch (asked **before** the
     * branch is looked up, so a branch-scoped caller gets the same 403 for an unknown branch as
     * for one it may not see); without one, tenant-wide. A tenant-wide caller naming a branch the
     * tenant does not have gets `accounting.branch_not_in_organisation`.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun search(query: JournalSearchQuery): JournalSearchPage {
        authorise(query)
        ReportWindowPolicy.require(query.fromDate, query.toDate)
        val size = query.pageSize ?: pagination.defaultPageSize
        if (size < 1 || size > pagination.maxPageSize) {
            throw InvalidRequestException(
                code = "invalid_parameter",
                safeDetail = "The page size must be between 1 and ${pagination.maxPageSize}.",
            )
        }
        requireBranchInOrganisation(query)
        // One row more than the page: whether a next page exists is known, not guessed.
        val rows =
            search.search(
                organisationId = query.organisationId,
                fromDate = query.fromDate,
                toDate = query.toDate,
                branchId = query.branchId,
                fiscalPeriodId = query.fiscalPeriodId,
                entryType = query.entryType,
                after = query.after,
                limit = size + 1,
            )
        val items = rows.take(size)
        return JournalSearchPage(
            items = items,
            next = items.lastOrNull()?.takeIf { rows.size > size }?.toCursor(),
            pageSize = size,
            actors = posted.actorsOf(items),
        )
    }

    /** One journal with its lines, by identity. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        organisationId: UUID,
        journalEntryId: UUID,
        actorId: UUID,
    ): PostedJournal {
        val header =
            access.visibleById(organisationId, actorId, journalEntryId)
                ?: throw notFound("No such journal exists for this organisation.")
        return whole(header, actorId)
    }

    /** One journal with its lines, by the gapless entry number an accountant quotes. */
    @Transactional(readOnly = true)
    @GatedRead
    fun getByNumber(
        organisationId: UUID,
        entryNumber: Long,
        actorId: UUID,
    ): PostedJournal {
        val header =
            access.visibleByNumber(organisationId, actorId, entryNumber)
                ?: throw notFound("No journal with that entry number exists for this organisation.")
        return whole(header, actorId)
    }

    private fun whole(
        header: JournalEntryView,
        actorId: UUID,
    ): PostedJournal = posted.of(header).copy(posting = access.visiblePosting(header, actorId))

    private fun authorise(query: JournalSearchQuery) {
        val branchId = query.branchId
        if (branchId == null) {
            permissions.requireTenantPermission(
                query.actorId,
                query.organisationId,
                AccountingPermissions.JOURNAL_VIEW,
            )
        } else {
            permissions.requireBranchPermission(
                query.actorId,
                query.organisationId,
                branchId,
                AccountingPermissions.JOURNAL_VIEW,
            )
        }
    }

    private fun requireBranchInOrganisation(query: JournalSearchQuery) {
        val branchId = query.branchId ?: return
        if (!tenants.branchBelongsTo(query.organisationId, branchId)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
                safeDetail = "The branch does not belong to this organisation.",
            )
        }
    }

    private fun notFound(detail: String) =
        ResourceNotFoundException(code = PostingErrorCodes.JOURNAL_NOT_FOUND, safeDetail = detail)

    private fun JournalEntryView.toCursor() = JournalSearchCursor(postingDate, id)
}
