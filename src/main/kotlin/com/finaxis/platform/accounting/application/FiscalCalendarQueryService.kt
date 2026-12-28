package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.yearend.YearEndClosePlan
import com.finaxis.platform.accounting.application.yearend.YearEndClosePreviewReader
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearStatus
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The fiscal calendar as an operator reads it: years, their periods, whether a year is closed, and
 * what a close recorded (#363, COA-12 and COA-15).
 *
 * Every read is permission-gated (`fiscal_period.view`), tenant-scoped, and **bounded**: a page
 * number and a page size capped by `finaxis.pagination.max-page-size`, so a tenant with a century
 * of periods cannot be listed in one statement. A year's status is derived from its periods and
 * never stored, so there is no second source of truth to drift.
 *
 * The guard is asked before any port, which is what the read-gate rule checks.
 */
@Service
@Suppress("LongParameterList")
class FiscalCalendarQueryService(
    private val queries: FiscalCalendarQueries,
    private val periods: FiscalPeriodStateStore,
    private val closeEvidence: FiscalPeriodCloseEvidenceReader,
    private val permissions: AccountingPermissionGuard,
    private val pagination: PaginationProperties,
    private val previews: YearEndClosePreviewReader,
    private val closePolicy: FiscalPeriodCloseReadinessPolicy,
) {
    /** One page of the tenant's fiscal years, newest first, each with its derived status. */
    @Transactional(readOnly = true)
    @GatedRead
    fun listYears(query: ListFiscalYearsQuery): FiscalCalendarPage<FiscalYearSummary> {
        requireView(query.actorId, query.organisationId)
        val size = requirePage(query.page, query.pageSize)
        val years = queries.listYears(query.organisationId, offsetOf(query.page, size), size)
        return FiscalCalendarPage(
            items = years,
            page = query.page,
            pageSize = size,
            totalItems = queries.countYears(query.organisationId),
        )
    }

    /** One fiscal year with its derived status, or a 404. */
    @Transactional(readOnly = true)
    @GatedRead
    fun getYear(
        organisationId: UUID,
        fiscalYearId: UUID,
        actorId: UUID,
    ): FiscalYearSummary {
        requireView(actorId, organisationId)
        return queries.findYear(organisationId, fiscalYearId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.PERIOD_NOT_FOUND,
                safeDetail = "The fiscal year does not exist.",
            )
    }

    /**
     * One page of the tenant's periods in date order, optionally those of one year or one status.
     * A year that does not exist is a 404 and not an empty page, so a mistyped id is told apart
     * from a year nobody has divided yet.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun listPeriods(query: ListFiscalPeriodsQuery): FiscalCalendarPage<FiscalPeriodView> {
        requireView(query.actorId, query.organisationId)
        val size = requirePage(query.page, query.pageSize)
        query.fiscalYearId?.let { year ->
            queries.findYear(query.organisationId, year)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.PERIOD_NOT_FOUND,
                    safeDetail = "The fiscal year does not exist.",
                )
        }
        return FiscalCalendarPage(
            items =
                queries.listPeriods(
                    query.organisationId,
                    query.fiscalYearId,
                    query.status,
                    offsetOf(query.page, size),
                    size,
                ),
            page = query.page,
            pageSize = size,
            totalItems =
                queries.countPeriods(query.organisationId, query.fiscalYearId, query.status),
        )
    }

    /** One period of the tenant with its year, number and name, or a 404. */
    @Transactional(readOnly = true)
    @GatedRead
    fun getPeriod(
        organisationId: UUID,
        periodId: UUID,
        actorId: UUID,
    ): FiscalPeriodView {
        requireView(actorId, organisationId)
        return queries.findPeriod(organisationId, periodId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.PERIOD_NOT_FOUND,
                safeDetail = "The fiscal period does not exist.",
            )
    }

    /**
     * What the period's latest close recorded, or null when it was never closed.
     *
     * The totals the close proved, so a reopen can show what had been reported. Amounts, so this is
     * an accounting read and not an audit one: it needs `fiscal_period.view`, not `audit.view`.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun closeEvidence(
        key: FiscalPeriodKey,
        actorId: UUID,
    ): FiscalPeriodCloseEvidence? {
        requireView(actorId, key.organisationId)
        periods.findById(key)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.PERIOD_NOT_FOUND,
                safeDetail = "The fiscal period does not exist.",
            )
        return closeEvidence.latestCloseEvidence(key)
    }

    /**
     * Everything that would refuse the close of an `OPEN` period now, the first one met first;
     * empty when it could close. The answer of one `REPEATABLE_READ` snapshot and no guarantee:
     * the close judges the same conditions again under the period's lock. It stops nobody from
     * asking for the close, whose obstacles may be gone by the time it is approved.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun closeProblems(
        key: FiscalPeriodKey,
        beforePeriodEnd: Boolean,
        actorId: UUID,
    ): List<ExpectedRefusal> {
        requireView(actorId, key.organisationId)
        val period =
            periods.findById(key)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.PERIOD_NOT_FOUND,
                    safeDetail = "The fiscal period does not exist.",
                )
        if (period.status != FiscalPeriodStatus.OPEN) {
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_TRANSITION_NOT_ALLOWED,
                safeDetail = "Only an OPEN fiscal period can close.",
            )
        }
        return closePolicy.problemsOf(period, beforePeriodEnd).map(ExpectedRefusal::of)
    }

    /**
     * What the year-end close of [fiscalYearId] would post **as the ledger stands**: per branch
     * scope, the accounts it would clear and the net earnings it would move (ADR 0059 decision 6),
     * so the person approving a final period's close sees what they approve. Posts nothing and
     * writes no row; its figures are indicative, because the close recomputes under the period's
     * lock. One `REPEATABLE_READ` snapshot, as every report.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun yearEndClosePreview(
        organisationId: UUID,
        fiscalYearId: UUID,
        actorId: UUID,
    ): YearEndClosePreview {
        requireView(actorId, organisationId)
        val year =
            queries.findYear(organisationId, fiscalYearId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.PERIOD_NOT_FOUND,
                    safeDetail = "The fiscal year does not exist.",
                )
        return previews.read(organisationId, year.id, year.endDate)
    }

    private fun requireView(
        actorId: UUID,
        organisationId: UUID,
    ) = permissions.requireTenantPermission(
        actorId,
        organisationId,
        AccountingPermissions.FISCAL_PERIOD_VIEW,
    )

    /**
     * The first row of [page], in `Long` (#394): in `Int` a page past `Int.MAX_VALUE / size`
     * wrapped to a negative offset, which PostgreSQL refuses (a 500), or to an unrelated page. In
     * `Long` it is a real offset past every row, so the answer is an empty page.
     */
    private fun offsetOf(
        page: Int,
        size: Int,
    ): Long = page.toLong() * size

    private fun requirePage(
        page: Int,
        pageSize: Int?,
    ): Int {
        val size = pageSize ?: pagination.defaultPageSize
        if (page < 0 || size < 1 || size > pagination.maxPageSize) {
            throw InvalidOperationException(
                code = PostingErrorCodes.FISCAL_CALENDAR_PAGE_INVALID,
                safeDetail =
                    "The page must be zero or more and the page size between 1 and " +
                        "${pagination.maxPageSize}.",
            )
        }
        return size
    }
}

/** What a year-end close would post at [asOf] (the year's last day), computed and not written. */
data class YearEndClosePreview(
    val fiscalYearId: UUID,
    val asOf: LocalDate,
    val functionalCurrencyCode: String,
    /** Whether the close's second readiness rule holds: an `ACTIVE` retained-earnings account. */
    val retainedEarningsDesignated: Boolean,
    val plan: YearEndClosePlan,
)

/** A request for one page of a tenant's fiscal years. [pageSize] null takes the default. */
data class ListFiscalYearsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/** A request for one page of periods, optionally of one year and/or one status. */
data class ListFiscalPeriodsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val fiscalYearId: UUID? = null,
    val status: FiscalPeriodStatus? = null,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/** One bounded page of a listing, with the total the filter matches. */
data class FiscalCalendarPage<T>(
    val items: List<T>,
    val page: Int,
    val pageSize: Int,
    val totalItems: Long,
)

/** A fiscal year with the status derived from its periods ([status]), never a stored column. */
data class FiscalYearSummary(
    val id: UUID,
    val code: String,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val status: FiscalYearStatus,
)

/** A fiscal period as a listing shows it. */
data class FiscalPeriodView(
    val id: UUID,
    val fiscalYearId: UUID,
    val number: Int,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val status: FiscalPeriodStatus,
)

/**
 * Read port for the fiscal calendar's listings. Every method is tenant-scoped and takes a bound:
 * there is no way to ask it for a tenant's whole calendar. The years' periods are read for the
 * page's years only, so the cost is the page size times at most 53 periods.
 */
interface FiscalCalendarQueries {
    /** A page of the tenant's years, newest first, with the status derived from their periods. */
    fun listYears(
        organisationId: UUID,
        offset: Long,
        limit: Int,
    ): List<FiscalYearSummary>

    /** How many years the tenant has. */
    fun countYears(organisationId: UUID): Long

    /** One year with its derived status, or null. */
    fun findYear(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalYearSummary?

    /** One period of the tenant, or null. */
    fun findPeriod(
        organisationId: UUID,
        periodId: UUID,
    ): FiscalPeriodView?

    /** A page of periods in date order, optionally of one year and/or one status. */
    fun listPeriods(
        organisationId: UUID,
        fiscalYearId: UUID?,
        status: FiscalPeriodStatus?,
        offset: Long,
        limit: Int,
    ): List<FiscalPeriodView>

    /** How many periods the same filter matches. */
    fun countPeriods(
        organisationId: UUID,
        fiscalYearId: UUID?,
        status: FiscalPeriodStatus?,
    ): Long
}
