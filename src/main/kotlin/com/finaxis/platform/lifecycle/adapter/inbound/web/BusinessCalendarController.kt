package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ClosureReasonRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ClosureResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.MarketHolidayResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ProposeClosureRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarClosure
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarClosureService
import com.finaxis.platform.lifecycle.application.calendar.ClosureDecisionCommand
import com.finaxis.platform.lifecycle.application.calendar.ClosureFilter
import com.finaxis.platform.lifecycle.application.calendar.MarketHolidayService
import com.finaxis.platform.lifecycle.application.calendar.ProposeClosureCommand
import com.finaxis.platform.lifecycle.domain.BusinessCalendarPermissions
import com.finaxis.platform.lifecycle.domain.ClosureStatus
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The tenant business calendar (#507, ADR 0060 Q7 and Q8): the market's public holidays as the
 * tenant sees them, and the tenant's and its branches' closures under a maker-checker.
 *
 * The reads carry no `@PreAuthorize`: a branch-scoped holder sees only its branches' closures, so
 * the target-aware [BusinessCalendarClosureService] (and [MarketHolidayService] for the holidays)
 * is the only check, and the reads call only their `@GatedRead` service methods (decision K). A
 * mutation carries the one code its act needs, and the service checks it again against the target.
 *
 * Dates are `dd-MM-yyyy`. A reversed window or an unparsable date is a 400 `invalid_parameter`
 * from this adapter, before any service call; a date outside years 1 to 9999 in a body reaches the
 * service and is a 422.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BUSINESS_CALENDAR, version = ApiPaths.VERSION)
@Tag(name = "Business Calendar", description = "Tenant holidays and closures (#507)")
@SecurityRequirement(name = "bearer-key")
@Validated
class BusinessCalendarController(
    private val holidays: MarketHolidayService,
    private val closures: BusinessCalendarClosureService,
) {
    /** Lists the tenant's market holidays that are ACTIVE, by date, under the calendar view. */
    @GetMapping("/holidays")
    @Operation(
        summary = "List the tenant's market public holidays",
        description =
            "Lists the ACTIVE public holidays of the tenant's own market by date then id, with " +
                "an inclusive window (`from`, `to`, dd-MM-yyyy). Requires " +
                "`business_calendar.view` held anywhere in the tenant.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Holiday page, by date"),
        ApiResponse(
            responseCode = "400",
            description =
                "A date is not dd-MM-yyyy or outside years 1 to 9999, or `to` falls before `from`",
        ),
    )
    fun listHolidays(
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<MarketHolidayResponse> {
        val fromDate = parseCalendarQueryDate(from, "from")
        val toDate = parseCalendarQueryDate(to, "to")
        requireCalendarWindow(fromDate, toDate)
        val result =
            holidays.listForTenant(
                from = fromDate,
                to = toDate,
                page = page,
                size = size,
                caller = CallerContextResolver.getTenantCaller(),
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /**
     * Lists the closures the caller may see, by date then id. The filter is target-aware: a
     * branch-scoped holder sees its branches' closures and every tenant-wide one.
     */
    @GetMapping("/closures")
    @Operation(
        summary = "List tenant and branch closures",
        description =
            "Lists the closures by date then id, filtered by branch, status and an inclusive " +
                "window (`from`, `to`, dd-MM-yyyy). A branch-scoped holder sees its branches' " +
                "closures and every tenant-wide one. Requires `business_calendar.view`, " +
                "target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Closure page, by date"),
        ApiResponse(
            responseCode = "400",
            description =
                "A date is not dd-MM-yyyy or outside years 1 to 9999, `to` falls before `from`, " +
                    "the branch id is not a UUID, or the status is unknown",
        ),
    )
    // One @RequestParam per query-string filter; a parameter object would change the API.
    @Suppress("LongParameterList")
    fun listClosures(
        @RequestParam(required = false, name = "branch_id") branchId: UUID?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ClosureResponse> {
        val fromDate = parseCalendarQueryDate(from, "from")
        val toDate = parseCalendarQueryDate(to, "to")
        requireCalendarWindow(fromDate, toDate)
        val caller = CallerContextResolver.getTenantCaller()
        val result =
            closures.list(
                filter =
                    ClosureFilter(
                        organisationId = caller.activeOrganisationId,
                        branchId = branchId,
                        status = parseStatus(status),
                        from = fromDate,
                        to = toDate,
                        page = page,
                        size = size,
                    ),
                caller = caller,
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /**
     * Reads one closure of any status. An unknown id and a closure outside the caller's branches
     * are the same 403 for a branch-scoped holder; only a tenant-wide holder learns an id is
     * unknown (404).
     */
    @GetMapping("/closures/{closure_id}")
    @Operation(
        summary = "Read a tenant or branch closure",
        description =
            "Returns one closure of any status the caller may see. Requires " +
                "`business_calendar.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The closure"),
        ApiResponse(
            responseCode = "404",
            description =
                "No closure has this id; answered only to a holder of the view tenant-wide. " +
                    "Any other caller gets the 403 for an unknown or invisible closure.",
        ),
    )
    fun getClosure(
        @PathVariable("closure_id") closureId: UUID,
    ): ClosureResponse =
        closures.get(closureId, CallerContextResolver.getTenantCaller()).toResponse()

    /**
     * Proposes a closure of a branch, or of the whole tenant when `branch_id` is absent. A
     * branch closure needs the proposal at that branch; a tenant-wide one needs it tenant-wide.
     */
    @PostMapping("/closures")
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose a tenant or branch closure",
        description =
            "Proposes a closure that a second person must approve. The date must fall after the " +
                "business date, and a PENDING or APPROVED closure of the same scope and date " +
                "is a conflict. Requires `business_calendar.propose`, at the branch or " +
                "tenant-wide.",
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
            description = "Closure proposed (PENDING)",
            content = [Content(schema = Schema(implementation = ClosureResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "The branch is not a branch of the tenant; answered only to a holder of the " +
                    "proposal tenant-wide (a branch-scoped caller gets the 403 first)",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A PENDING closure exists for the scope and date, an APPROVED one does, or the " +
                    "tenant has no business date",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The date falls outside years 1 to 9999 or is not after the business date, or " +
                    "the reason is blank or longer than 500 characters",
        ),
    )
    fun proposeClosure(
        @RequestBody @Valid request: ProposeClosureRequest,
    ): ResponseEntity<ClosureResponse> {
        val closure =
            closures.propose(
                ProposeClosureCommand(
                    caller = CallerContextResolver.getTenantCaller(),
                    branchId = request.branchId,
                    closureDate = checkNotNull(request.closureDate),
                    reason = checkNotNull(request.reason),
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(closure.toResponse())
    }

    /** Approves a PENDING closure another person proposed, under `business_calendar.approve`. */
    @PostMapping("/closures/{closure_id}/approve")
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a tenant or branch closure",
        description =
            "Approves a PENDING closure, which then closes its day. The proposer may not approve " +
                "it, and the date must still lie after the business date. Requires " +
                "`business_calendar.approve`, target-aware.",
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
            description = "Closure approved",
            content = [Content(schema = Schema(implementation = ClosureResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No closure has this id; answered only to a holder of the approval tenant-wide. " +
                    "Any other caller gets the 403 for an unknown or invisible closure.",
        ),
        ApiResponse(responseCode = "409", description = "The closure is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description = "The date is not after the business date",
        ),
    )
    fun approveClosure(
        @PathVariable("closure_id") closureId: UUID,
    ): ClosureResponse =
        closures
            .approve(ClosureDecisionCommand(CallerContextResolver.getTenantCaller(), closureId))
            .toResponse()

    /** Rejects a PENDING closure another person proposed, with a reason. */
    @PostMapping("/closures/{closure_id}/reject")
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a tenant or branch closure",
        description =
            "Rejects a PENDING closure with a reason. The proposer may not reject it. Requires " +
                "`business_calendar.approve`, target-aware.",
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
            description = "Closure rejected",
            content = [Content(schema = Schema(implementation = ClosureResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No closure has this id; answered only to a holder of the approval tenant-wide. " +
                    "Any other caller gets the 403 for an unknown or invisible closure.",
        ),
        ApiResponse(responseCode = "409", description = "The closure is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is blank or longer than 500 characters",
        ),
    )
    fun rejectClosure(
        @PathVariable("closure_id") closureId: UUID,
        @RequestBody @Valid request: ClosureReasonRequest,
    ): ClosureResponse =
        closures
            .reject(
                ClosureDecisionCommand(
                    caller = CallerContextResolver.getTenantCaller(),
                    closureId = closureId,
                    reason = checkNotNull(request.reason),
                ),
            ).toResponse()

    /** Withdraws a PENDING closure; only its proposer may, under `business_calendar.propose`. */
    @PostMapping("/closures/{closure_id}/withdraw")
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a tenant or branch closure",
        description =
            "Withdraws a PENDING closure. Only the proposer may withdraw it. Requires " +
                "`business_calendar.propose`, target-aware.",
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
            description = "Closure withdrawn",
            content = [Content(schema = Schema(implementation = ClosureResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No closure has this id; answered only to a holder of the proposal tenant-wide. " +
                    "Any other caller gets the 403 for an unknown or invisible closure.",
        ),
        ApiResponse(responseCode = "409", description = "The closure is not PENDING"),
    )
    fun withdrawClosure(
        @PathVariable("closure_id") closureId: UUID,
    ): ClosureResponse =
        closures
            .withdraw(ClosureDecisionCommand(CallerContextResolver.getTenantCaller(), closureId))
            .toResponse()

    /** Cancels an APPROVED closure before its date, with a reason; the proposer may not. */
    @PostMapping("/closures/{closure_id}/cancel")
    @PreAuthorize("hasAuthority('${BusinessCalendarPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Cancel an approved tenant or branch closure",
        description =
            "Cancels an APPROVED closure before its date, with a reason. The proposer may not " +
                "cancel it, and the date must still lie after the business date. Requires " +
                "`business_calendar.approve`, target-aware.",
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
            description = "Closure cancelled",
            content = [Content(schema = Schema(implementation = ClosureResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No closure has this id; answered only to a holder of the approval tenant-wide. " +
                    "Any other caller gets the 403 for an unknown or invisible closure.",
        ),
        ApiResponse(responseCode = "409", description = "The closure is not APPROVED"),
        ApiResponse(
            responseCode = "422",
            description =
                "The date is not after the business date, or the reason is blank or longer than " +
                    "500 characters",
        ),
    )
    fun cancelClosure(
        @PathVariable("closure_id") closureId: UUID,
        @RequestBody @Valid request: ClosureReasonRequest,
    ): ClosureResponse =
        closures
            .cancel(
                ClosureDecisionCommand(
                    caller = CallerContextResolver.getTenantCaller(),
                    closureId = closureId,
                    reason = checkNotNull(request.reason),
                ),
            ).toResponse()

    private fun parseStatus(raw: String?): ClosureStatus? {
        if (raw.isNullOrEmpty()) return null
        return ClosureStatus.entries.firstOrNull { it.name == raw }
            ?: throw InvalidRequestException(
                INVALID_PARAMETER,
                "The status parameter must be PENDING, APPROVED, REJECTED, WITHDRAWN or CANCELLED.",
            )
    }

    private fun BusinessCalendarClosure.toResponse() =
        ClosureResponse(
            id = id,
            branchId = branchId,
            closureDate = closureDate,
            reason = reason,
            status = status.name,
            proposedBy = proposedBy,
            proposedAt = OffsetDateTime.ofInstant(proposedAt, ZoneOffset.UTC),
            decidedBy = decidedBy,
            decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
            decisionReason = decisionReason,
            cancelledBy = cancelledBy,
            cancelledAt = cancelledAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
            cancellationReason = cancellationReason,
        )
}
