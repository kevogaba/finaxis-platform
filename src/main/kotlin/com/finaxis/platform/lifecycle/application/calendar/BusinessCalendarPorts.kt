package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.lifecycle.domain.ClosureStatus
import com.finaxis.platform.lifecycle.domain.MarketHolidayStatus
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The largest page a calendar list may ask for, the cap the other paged lists use (#507). */
const val MAXIMUM_PAGE_SIZE: Int = 100

/** One public holiday of a market, as the platform keeps it (ADR 0060 D1, Q7). */
data class MarketHoliday(
    val id: UUID,
    val marketCode: String,
    val holidayDate: LocalDate,
    val name: String,
    val sourceCitation: String,
    val status: MarketHolidayStatus,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** The values a platform holiday is created with; the id and status are the database's. */
data class NewMarketHoliday(
    val marketCode: String,
    val holidayDate: LocalDate,
    val name: String,
    val sourceCitation: String,
    val actorId: UUID,
)

/** Optional filters, AND-combined; [from] and [to] inclusive. */
data class MarketHolidayFilter(
    val marketCode: String? = null,
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val status: MarketHolidayStatus? = null,
    val page: Int = 0,
    val size: Int = 25,
)

/** Persistence port for market public holidays (`market_public_holiday`, #507). */
interface MarketHolidayStore {
    /** Inserts an ACTIVE holiday; `DuplicateKeyException` on `uq_market_public_holiday_date`. */
    fun insert(holiday: NewMarketHoliday): MarketHoliday

    /** The holiday with [id], whatever its status, or null. */
    fun findById(id: UUID): MarketHoliday?

    /** Locks the holiday `FOR UPDATE`; requires an active transaction. */
    fun lockById(id: UUID): MarketHoliday?

    /** Renames an ACTIVE holiday; null when the guard on ACTIVE fails. */
    fun rename(
        id: UUID,
        name: String,
        actorId: UUID,
    ): MarketHoliday?

    /** Cancels an ACTIVE holiday; null when the guard on ACTIVE fails. */
    fun cancel(
        id: UUID,
        actorId: UUID,
    ): MarketHoliday?

    /** One bounded page of holidays, ordered by holiday date then id. */
    fun search(filter: MarketHolidayFilter): List<MarketHoliday>

    /** The number of holidays [filter] selects, before paging. */
    fun count(filter: MarketHolidayFilter): Long

    /** The ACTIVE holiday dates of [marketCode] inside [window]. */
    fun activeDates(
        marketCode: String,
        window: ClosedRange<LocalDate>,
    ): Set<LocalDate>
}

/** One tenant or branch closure as the database holds it (`business_calendar_closure`, #507). */
data class BusinessCalendarClosure(
    val id: UUID,
    val organisationId: UUID,
    val branchId: UUID?,
    val closureDate: LocalDate,
    val reason: String,
    val status: ClosureStatus,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val cancelledBy: UUID?,
    val cancelledAt: Instant?,
    val cancellationReason: String?,
)

/** The values a closure proposal is recorded with; its status is PENDING. */
data class NewClosure(
    val organisationId: UUID,
    val branchId: UUID?,
    val closureDate: LocalDate,
    val reason: String,
    val proposedBy: UUID,
)

/**
 * Optional filters, AND-combined; [from] and [to] inclusive. [visibleBranchIds] null means every
 * closure; otherwise the closures of those branches plus every tenant-wide one.
 */
data class ClosureFilter(
    val organisationId: UUID,
    val visibleBranchIds: Set<UUID>? = null,
    val branchId: UUID? = null,
    val status: ClosureStatus? = null,
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val page: Int = 0,
    val size: Int = 25,
)

/**
 * The APPROVED closures of a tenant, read by the business-day answers and by the approval guard.
 * A separate port only so that [BusinessCalendarClosureStore] stays within Detekt's interface size.
 */
interface ApprovedClosureReader {
    /**
     * Whether an APPROVED closure exists for the scope and date: tenant-wide when [branchId] is
     * null, that branch's otherwise.
     */
    fun approvedExists(
        organisationId: UUID,
        branchId: UUID?,
        closureDate: LocalDate,
    ): Boolean

    /**
     * The APPROVED closure dates inside [window]: tenant-wide ones, plus [branchId]'s when given.
     */
    fun approvedDates(
        organisationId: UUID,
        branchId: UUID?,
        window: ClosedRange<LocalDate>,
    ): Set<LocalDate>
}

/** Persistence port for tenant and branch closures (`business_calendar_closure`, #507). */
interface BusinessCalendarClosureStore : ApprovedClosureReader {
    /**
     * Inserts a PENDING closure; `DuplicateKeyException` on
     * `uq_business_calendar_closure_pending`.
     */
    fun insert(closure: NewClosure): BusinessCalendarClosure

    /** The closure with [id] in [organisationId], or null. */
    fun findById(
        organisationId: UUID,
        id: UUID,
    ): BusinessCalendarClosure?

    /** Locks the closure `FOR UPDATE`; requires an active transaction. */
    fun lockById(
        organisationId: UUID,
        id: UUID,
    ): BusinessCalendarClosure?

    /**
     * Moves a PENDING closure to [status] (APPROVED, REJECTED or WITHDRAWN), guarded on PENDING.
     * [reason] is given exactly for REJECTED and stored as the decision reason; any other
     * combination is refused with [IllegalArgumentException] before the write. Null when the guard
     * fails; `DuplicateKeyException` on `uq_business_calendar_closure_approved`.
     */
    fun decide(
        row: BusinessCalendarClosure,
        status: ClosureStatus,
        actorId: UUID,
        reason: String?,
    ): BusinessCalendarClosure?

    /** Moves an APPROVED closure to CANCELLED, guarded on APPROVED; null when the guard fails. */
    fun cancel(
        row: BusinessCalendarClosure,
        actorId: UUID,
        reason: String,
    ): BusinessCalendarClosure?

    /** One bounded page of closures, ordered by closure date then id. */
    fun search(filter: ClosureFilter): List<BusinessCalendarClosure>

    /** The number of closures [filter] selects, before paging. */
    fun count(filter: ClosureFilter): Long

    /** Whether [branchId] is a branch of [organisationId]; another tenant's branch is not. */
    fun branchExists(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean
}

/** The market and weekend a tenant's calendar uses (decision D). */
data class CalendarProfile(
    val marketCode: String,
    val weekendDays: Set<DayOfWeek>,
)

/**
 * The facts of a tenant a calendar profile is built from: its country and its current business
 * date, which is null until the tenant has one (decision D; ADR 0060 Q16).
 */
data class CalendarTenantFacts(
    val countryCode: String,
    val businessDate: LocalDate?,
)

/**
 * Where a tenant's calendar profile comes from (decision D, ADR 0060 Q16). The adapter
 * `RegulatoryCalendarProfileSource` reads the market from the tenant's regulatory binding and the
 * weekend from the pack's `weekend_days`; a tenant with no binding, or a version without the key,
 * keeps the stand-in ([BusinessCalendarDefaults.WEEKEND_DAYS] and the organisation's country).
 */
interface CalendarProfileSource {
    /**
     * The profile of [organisationId] for [branchId]; `ResourceNotFoundException` when unknown. A
     * refusal of the regulatory policy other than a missing `weekend_days` propagates.
     */
    fun profileOf(
        organisationId: UUID,
        branchId: UUID?,
    ): CalendarProfile

    /** The greatest current business date of any organisation whose country is [marketCode]. */
    fun greatestBusinessDateIn(marketCode: String): LocalDate?
}
