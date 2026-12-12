package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The manual-journal list an operator reads (#52, ADR 0051): the tenant's drafts and posted
 * manual journals, newest first, optionally of one status and/or within a posting-date range
 * (#438).
 *
 * The read is permission-gated (`journal.view`, tenant-wide, asked before any port; ADR 0051 D9
 * names branch-aware reads for posted journals and reports only, so a draft's visibility is the
 * tenant's, as [ManualJournalService.get]'s is), tenant-filtered and **bounded**: a keyset page
 * whose size is capped by `finaxis.pagination.max-page-size` (accounting forbids `OFFSET`). The
 * cursor is the last journal's id, which is the time-ordered `uuidv7` primary key, unique within
 * the tenant, so an order on it is a creation order and a stable key; it is not sealed because it
 * is not secret (the database assigns it, the draft's own URL already carries it, and every
 * statement is tenant-filtered, so a foreign id merely positions the walk among the caller's own
 * rows). The unfiltered statement is a range scan of `uq_manual_journal_organisation_id`; the
 * status filter rides `idx_manual_journal_organisation_status` (organisation and status, without
 * the id) and sorts what it finds, which a tenant's manual journals keep small, and a
 * posting-date range may ride `idx_manual_journal_organisation_posting_date` (V49, partial on a
 * dated draft, so an undated one is outside any range; `AccountingQueryPlanTests` proves the
 * planner picks it for a selective range, while a wide one is read from the id index). A page
 * size outside the bounds is a 400 `invalid_parameter`, never a 500.
 */
@Service
class ManualJournalQueryService(
    private val journals: ManualJournalListing,
    private val permissions: AccountingPermissionGuard,
    private val pagination: PaginationProperties,
) {
    /** One keyset page of the tenant's manual journals, newest first. */
    @Transactional(readOnly = true)
    @GatedRead
    fun list(query: ListManualJournalsQuery): ManualJournalPage {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.JOURNAL_VIEW,
        )
        val size = query.pageSize ?: pagination.defaultPageSize
        if (size < 1 || size > pagination.maxPageSize) {
            throw InvalidRequestException(
                code = "invalid_parameter",
                safeDetail = "The page size must be between 1 and ${pagination.maxPageSize}.",
            )
        }
        val from = query.fromDate
        val to = query.toDate
        if (from != null && to != null && to.isBefore(from)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_RANGE_INVALID,
                safeDetail = "The posting date range must end on or after it starts.",
            )
        }
        val items =
            journals.list(query.organisationId, query.status, query.beforeId, size, from, to)
        return ManualJournalPage(
            items = items,
            nextId = if (items.size < size) null else items.last().id,
            pageSize = size,
        )
    }
}

/**
 * A request for one keyset page of manual journals, newest first: those created before
 * [beforeId] (the first page when null), optionally only those in [status] and/or
 * whose `posting_date` lies within [fromDate]..[toDate] (inclusive, either bound alone; a draft
 * with no posting date is excluded once either is given). [pageSize] null takes the default.
 */
data class ListManualJournalsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val status: ManualJournalStatus? = null,
    val beforeId: UUID? = null,
    val pageSize: Int? = null,
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
)

/** One bounded keyset page; [nextId] is null on the last page. */
data class ManualJournalPage(
    val items: List<ManualJournal>,
    val nextId: UUID?,
    val pageSize: Int,
)
