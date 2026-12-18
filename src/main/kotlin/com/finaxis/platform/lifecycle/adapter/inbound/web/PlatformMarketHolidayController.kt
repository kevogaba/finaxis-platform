package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.CreateMarketHolidayRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.MarketHolidayResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RenameMarketHolidayRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lifecycle.application.calendar.CreateMarketHolidayCommand
import com.finaxis.platform.lifecycle.application.calendar.MarketHolidayFilter
import com.finaxis.platform.lifecycle.application.calendar.MarketHolidayService
import com.finaxis.platform.lifecycle.domain.BusinessCalendarPermissions
import com.finaxis.platform.lifecycle.domain.MarketHolidayStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The shape of a `market_code` filter: two upper-case letters. The service checks it is a country.
 */
private val MARKET_CODE_SHAPE = Regex("[A-Z]{2}")

/**
 * The platform's market public holidays (#507, ADR 0060 Q7): the platform keeps the market's
 * calendar in one step, so a holder of `market_holiday.manage` creates, renames and cancels a
 * holiday with no second person, and any holder of `business_calendar.view` reads them.
 *
 * The authority is checked at the route and again in [MarketHolidayService], which names the
 * missing permission. Dates are `dd-MM-yyyy`; a list filters by market, window and status and
 * pages by date.
 */
@RestController
@RequestMapping(ApiPaths.Routes.PLATFORM_MARKET_HOLIDAYS, version = ApiPaths.VERSION)
@Tag(name = "Platform Market Holidays", description = "Market public holidays (#507)")
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformMarketHolidayController(
    private val holidays: MarketHolidayService,
) {
    /** Lists one page of market holidays by date, filtered, under `business_calendar.view`. */
    @GetMapping
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.VIEW}')")
    @Operation(
        summary = "List market public holidays",
        description =
            "Lists the platform's market holidays by date then id, filtered by market, an " +
                "inclusive window (`from`, `to`, dd-MM-yyyy) and status. Requires " +
                "`business_calendar.view` in the platform organisation.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Market holiday page, by date"),
        ApiResponse(
            responseCode = "400",
            description =
                "A date is not dd-MM-yyyy or outside years 1 to 9999, `to` falls before `from`, " +
                    "the market code is not two upper-case letters, or the status is unknown",
        ),
    )
    // One @RequestParam per query-string filter; a parameter object would change the API.
    @Suppress("LongParameterList")
    fun listHolidays(
        @RequestParam(required = false, name = "market_code") marketCode: String?,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<MarketHolidayResponse> {
        if (marketCode != null && !MARKET_CODE_SHAPE.matches(marketCode)) {
            throw InvalidRequestException(
                INVALID_PARAMETER,
                "The market_code parameter must be two upper-case letters.",
            )
        }
        val fromDate = parseCalendarQueryDate(from, "from")
        val toDate = parseCalendarQueryDate(to, "to")
        requireCalendarWindow(fromDate, toDate)
        val result =
            holidays.list(
                filter =
                    MarketHolidayFilter(
                        marketCode = marketCode,
                        from = fromDate,
                        to = toDate,
                        status = parseStatus(status),
                        page = page,
                        size = size,
                    ),
                caller = CallerContextResolver.getPlatformCaller(),
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one market holiday of any status, under `business_calendar.view`. */
    @GetMapping("/{holiday_id}")
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.VIEW}')")
    @Operation(
        summary = "Read a market public holiday",
        description = "Returns one holiday of any status. Requires `business_calendar.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The holiday"),
        ApiResponse(responseCode = "404", description = "Holiday not found"),
    )
    fun getHoliday(
        @PathVariable("holiday_id") holidayId: UUID,
    ): MarketHolidayResponse =
        holidays.get(holidayId, CallerContextResolver.getPlatformCaller()).toResponse()

    /** Creates an ACTIVE holiday for a market and date, under `market_holiday.manage`. */
    @PostMapping
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Create a market public holiday",
        description =
            "Creates an ACTIVE holiday of an ISO 3166-1 market for a date after the market's " +
                "current date, with its citation. Single-step: no second person. Requires " +
                "`market_holiday.manage` and `business_calendar.view` in the platform " +
                "organisation.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "201",
            description = "Holiday created",
            content = [Content(schema = Schema(implementation = MarketHolidayResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "An ACTIVE holiday already exists for the market and date",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The market is not a known ISO 3166-1 alpha-2 code, the date falls outside years " +
                    "1 to 9999, or the date is not after the market's current date",
        ),
    )
    fun createHoliday(
        @RequestBody @Valid request: CreateMarketHolidayRequest,
    ): ResponseEntity<MarketHolidayResponse> {
        val created =
            holidays.create(
                CreateMarketHolidayCommand(
                    caller = CallerContextResolver.getPlatformCaller(),
                    marketCode = checkNotNull(request.marketCode),
                    holidayDate = checkNotNull(request.holidayDate),
                    name = checkNotNull(request.name),
                    sourceCitation = checkNotNull(request.sourceCitation),
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(created.toResponse())
    }

    /** Renames an ACTIVE holiday; its date and market are unchanged. */
    @PatchMapping("/{holiday_id}")
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Rename a market public holiday",
        description =
            "Changes the name of an ACTIVE holiday; the date and market do not move. Requires " +
                "`market_holiday.manage` and `business_calendar.view` in the platform " +
                "organisation.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Holiday renamed",
            content = [Content(schema = Schema(implementation = MarketHolidayResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Holiday not found"),
        ApiResponse(
            responseCode = "409",
            description = "The holiday is not ACTIVE",
        ),
    )
    fun renameHoliday(
        @PathVariable("holiday_id") holidayId: UUID,
        @RequestBody @Valid request: RenameMarketHolidayRequest,
    ): MarketHolidayResponse =
        holidays
            .rename(
                holidayId,
                checkNotNull(request.name),
                CallerContextResolver.getPlatformCaller(),
            ).toResponse()

    /** Cancels an ACTIVE holiday whose date the market has not reached. */
    @PostMapping("/{holiday_id}/cancel")
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)
    @Operation(
        summary = "Cancel a market public holiday",
        description =
            "Cancels an ACTIVE holiday whose date lies after the market's current date. Requires " +
                "`market_holiday.manage` and `business_calendar.view` in the platform " +
                "organisation.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Holiday cancelled",
            content = [Content(schema = Schema(implementation = MarketHolidayResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Holiday not found"),
        ApiResponse(responseCode = "409", description = "The holiday is not ACTIVE"),
        ApiResponse(
            responseCode = "422",
            description = "The market has reached the holiday's date, so it cannot be cancelled",
        ),
    )
    fun cancelHoliday(
        @PathVariable("holiday_id") holidayId: UUID,
    ): MarketHolidayResponse =
        holidays.cancel(holidayId, CallerContextResolver.getPlatformCaller()).toResponse()

    private fun parseStatus(raw: String?): MarketHolidayStatus? {
        if (raw.isNullOrEmpty()) return null
        return MarketHolidayStatus.entries.firstOrNull { it.name == raw }
            ?: throw InvalidRequestException(
                INVALID_PARAMETER,
                "The status parameter must be ACTIVE or CANCELLED.",
            )
    }
}
