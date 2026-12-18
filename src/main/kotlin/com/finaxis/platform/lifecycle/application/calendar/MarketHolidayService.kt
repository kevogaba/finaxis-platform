package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.PlatformCaller
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.domain.BusinessCalendarAuditActions
import com.finaxis.platform.lifecycle.domain.BusinessCalendarPermissions
import com.finaxis.platform.lifecycle.domain.MarketHolidayStatus
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID

/** A platform act to create a market public holiday (ADR 0060 Q7, decision J). */
data class CreateMarketHolidayCommand(
    val caller: PlatformCaller,
    val marketCode: String,
    val holidayDate: LocalDate,
    val name: String,
    val sourceCitation: String,
)

/** One page of market holidays and the total of all matches. */
data class MarketHolidayPage(
    val items: List<MarketHoliday>,
    val totalItems: Long,
)

/**
 * The platform's market public holidays (#507, ADR 0060 Q7): single-step, so a platform holder
 * with `market_holiday.manage` creates, renames and cancels a holiday with no second person.
 *
 * Every act is checked for its permission before it looks at anything, and writes its audit row
 * and its change rows in the same transaction. A holiday's date must lie after the later of the
 * UTC day after today and the greatest business date of any tenant in the holiday's market
 * (decision I), so no tenant's past is rewritten. A rename moves no due date and is allowed at
 * any date while the holiday is ACTIVE; cancelling is refused for a date the market has reached.
 *
 * A refused act records nothing: this service has no second-person rule, so no `DENIED` row is
 * written for its refusals.
 */
@Service
class MarketHolidayService(
    private val permissionGuard: PermissionGuard,
    private val holidays: MarketHolidayStore,
    private val profiles: CalendarProfileSource,
    private val audit: BusinessCalendarAudit,
    private val changes: BusinessCalendarChangeRecorder,
    private val clock: Clock,
) {
    /** Creates an ACTIVE holiday of the market for the date, under `market_holiday.manage`. */
    @Transactional
    fun create(command: CreateMarketHolidayCommand): MarketHoliday {
        val actorId = command.caller.actorId
        permissionGuard.requirePlatformPermission(
            actorId,
            BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE,
        )
        requireKnownMarket(command.marketCode)
        requireText(command.name, MAX_NAME_LENGTH)
        requireText(command.sourceCitation, MAX_CITATION_LENGTH)
        requireWithinCalendarRange(command.holidayDate)
        requireDateAfterMarketReached(command.marketCode, command.holidayDate)
        val holiday =
            try {
                holidays.insert(
                    NewMarketHoliday(
                        marketCode = command.marketCode,
                        holidayDate = command.holidayDate,
                        name = command.name,
                        sourceCitation = command.sourceCitation,
                        actorId = actorId,
                    ),
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = BusinessCalendarErrors.MARKET_HOLIDAY_EXISTS,
                    safeDetail = "An active holiday already exists for this market and date.",
                    cause = ex,
                )
            }
        audit.holiday(BusinessCalendarAuditActions.HOLIDAY_CREATE, actorId, holiday)
        changes.holidayCreated(actorId, holiday)
        return holiday
    }

    /** Renames an ACTIVE holiday under `market_holiday.manage`; its date and market stay put. */
    @Transactional
    fun rename(
        holidayId: UUID,
        name: String,
        caller: PlatformCaller,
    ): MarketHoliday {
        val actorId = caller.actorId
        permissionGuard.requirePlatformPermission(
            actorId,
            BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE,
        )
        requireText(name, MAX_NAME_LENGTH)
        val before = lockActiveHoliday(holidayId)
        if (before.name == name) return before
        val after =
            holidays.rename(holidayId, name, actorId) ?: throw notActive()
        audit.holiday(BusinessCalendarAuditActions.HOLIDAY_RENAME, actorId, after)
        changes.holidayChanged(actorId, before, after)
        return after
    }

    /**
     * Cancels an ACTIVE holiday, under `market_holiday.manage`. A holiday whose date the market
     * has reached cannot be cancelled, because that would change the answer for a past day.
     */
    @Transactional
    fun cancel(
        holidayId: UUID,
        caller: PlatformCaller,
    ): MarketHoliday {
        val actorId = caller.actorId
        permissionGuard.requirePlatformPermission(
            actorId,
            BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE,
        )
        val before = lockActiveHoliday(holidayId)
        requireDateAfterMarketReached(before.marketCode, before.holidayDate)
        val after =
            holidays.cancel(holidayId, actorId) ?: throw notActive()
        audit.holiday(BusinessCalendarAuditActions.HOLIDAY_CANCEL, actorId, after)
        changes.holidayChanged(actorId, before, after)
        return after
    }

    /** One holiday of any status, under `business_calendar.view` in the platform organisation. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        holidayId: UUID,
        caller: PlatformCaller,
    ): MarketHoliday {
        permissionGuard.requirePlatformPermission(caller.actorId, BusinessCalendarPermissions.VIEW)
        return holidays.findById(holidayId) ?: throw ResourceNotFoundException()
    }

    /** A bounded page of holidays by date, under `business_calendar.view` in the platform. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        filter: MarketHolidayFilter,
        caller: PlatformCaller,
    ): MarketHolidayPage {
        permissionGuard.requirePlatformPermission(caller.actorId, BusinessCalendarPermissions.VIEW)
        return page(filter)
    }

    /**
     * The ACTIVE holidays of the caller's tenant's market, by date, under `business_calendar.view`
     * held anywhere in the tenant. The market is the tenant's own, never a parameter.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun listForTenant(
        from: LocalDate?,
        to: LocalDate?,
        page: Int,
        size: Int,
        caller: TenantCaller,
    ): MarketHolidayPage {
        requireTenantView(caller)
        val market = profiles.profileOf(caller.activeOrganisationId, null).marketCode
        return page(
            MarketHolidayFilter(
                marketCode = market,
                from = from,
                to = to,
                status = MarketHolidayStatus.ACTIVE,
                page = page,
                size = size,
            ),
        )
    }

    /** Refuses a tenant caller who holds the view nowhere, naming it (ADR 0030). */
    private fun requireTenantView(caller: TenantCaller) {
        val visibility =
            permissionGuard.branchVisibility(
                caller.actorId,
                caller.activeOrganisationId,
                BusinessCalendarPermissions.VIEW,
            )
        if (visibility is BranchVisibility.Branches && visibility.branchIds.isEmpty()) {
            throw MissingPermissionException(BusinessCalendarPermissions.VIEW)
        }
    }

    private fun page(filter: MarketHolidayFilter): MarketHolidayPage {
        requireValidPage(filter.page, filter.size)
        if (filter.from != null && filter.to != null && filter.to.isBefore(filter.from)) {
            throw InvalidRequestException(
                code = "invalid_parameter",
                safeDetail = "The to parameter must fall on or after the from parameter.",
            )
        }
        return MarketHolidayPage(
            items = holidays.search(filter),
            totalItems = holidays.count(filter),
        )
    }

    /** Locks the holiday, then requires it ACTIVE; an unknown id is a 404. */
    private fun lockActiveHoliday(holidayId: UUID): MarketHoliday {
        val holiday = holidays.lockById(holidayId) ?: throw ResourceNotFoundException()
        if (holiday.status != MarketHolidayStatus.ACTIVE) {
            throw notActive()
        }
        return holiday
    }

    /** Refuses a market that is not an ISO 3166-1 alpha-2 code; `ZZ` is not one (decision J). */
    private fun requireKnownMarket(marketCode: String) {
        if (marketCode !in ISO_COUNTRIES) {
            throw InvalidOperationException(
                code = BusinessCalendarErrors.MARKET_HOLIDAY_MARKET_INVALID,
                safeDetail = "The market must be an ISO 3166-1 alpha-2 country code.",
            )
        }
    }

    /**
     * Requires [date] to lie after the later of the UTC day after today and the greatest business
     * date of any tenant in [marketCode] (decision I). The detail names no date. The read of that
     * greatest business date is deliberately unlocked: a tenant's advance can pass the holiday date
     * between this check and the commit, which plan decision I accepts, since a holiday added for a
     * date a tenant has just passed has no effect on that tenant's past days.
     */
    private fun requireDateAfterMarketReached(
        marketCode: String,
        date: LocalDate,
    ) {
        val tomorrow = LocalDate.now(clock.withZone(ZoneOffset.UTC)).plusDays(1)
        val reached = profiles.greatestBusinessDateIn(marketCode) ?: LocalDate.MIN
        if (date <= maxOf(tomorrow, reached)) {
            throw InvalidOperationException(
                code = BusinessCalendarErrors.MARKET_HOLIDAY_DATE_NOT_FUTURE,
                safeDetail = "The holiday must fall after the market's current date.",
            )
        }
    }

    /** A name or citation: one to [maximum] code points, with a non-whitespace character. */
    private fun requireText(
        text: String,
        maximum: Int,
    ) {
        val length = text.codePointCount(0, text.length)
        if (length !in 1..maximum || text.isBlank()) {
            throw InvalidOperationException(
                code = BusinessCalendarErrors.MARKET_HOLIDAY_TEXT_INVALID,
                safeDetail = "The holiday's text is blank or longer than allowed.",
            )
        }
    }

    private fun notActive() =
        ConflictException(
            code = BusinessCalendarErrors.MARKET_HOLIDAY_NOT_ACTIVE,
            safeDetail = "The holiday is not active.",
        )

    private companion object {
        const val MAX_NAME_LENGTH = 200
        const val MAX_CITATION_LENGTH = 500

        /** Every ISO 3166-1 alpha-2 code; the set has no `ZZ`, the `PLATFORM` organisation's. */
        val ISO_COUNTRIES: Set<String> = Locale.getISOCountries().toSet()
    }
}
