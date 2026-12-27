package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.EndOfDayOverrideResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RejectEndOfDayOverrideRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RequestEndOfDayOverrideRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lifecycle.application.dayend.EndOfDayOverrideService
import com.finaxis.platform.lifecycle.domain.EndOfDayOverrideStatus
import com.finaxis.platform.lifecycle.domain.EndOfDayPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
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
import java.util.UUID

/**
 * Ending a business day whose checks fail (#582, ADR 0067 M14): one person asks and says why,
 * a second authorises, and close of business or an advance by hand then goes ahead under it.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BUSINESS_DATE_OVERRIDES, version = ApiPaths.VERSION)
@Tag(name = "Business date overrides", description = "Ending a day whose checks fail")
@SecurityRequirement(name = "bearer-key")
@Validated
class EndOfDayOverrideController(
    private val service: EndOfDayOverrideService,
) {
    /** Lists the tenant's overrides. */
    @GetMapping
    @Operation(
        summary = "List the overrides of unsettled days",
        description = "Newest day first, optionally by status. Requires `business_date.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Override page"),
        ApiResponse(responseCode = "400", description = "The status is unknown"),
    )
    fun list(
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<EndOfDayOverrideResponse> {
        val caller = CallerContextResolver.getTenantCaller()
        val result = service.list(caller, parseStatus(status), page, size)
        return apiPageOf(result.items.map { it.toResponse() }, page, size, result.totalItems)
    }

    /** Reads one override. */
    @GetMapping("/{override_id}")
    @Operation(
        summary = "Read an override of an unsettled day",
        description = "Requires `business_date.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The override"),
        ApiResponse(responseCode = "404", description = "No override of the tenant has this id"),
    )
    fun get(
        @PathVariable("override_id") overrideId: UUID,
    ): EndOfDayOverrideResponse =
        service.get(CallerContextResolver.getTenantCaller(), overrideId).toResponse()

    /** Asks to end the open day although a check fails. */
    @PostMapping
    @PreAuthorize("hasAuthority('${EndOfDayPermissions.REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask to end an unsettled business day",
        description =
            "Keeps the checks that fail now; one that fails later is not covered. State " +
                "`new_business_date` to move the date further than the next day. A holder of " +
                "`business_date.override` decides. Requires `cob.start`.",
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
        ApiResponse(responseCode = "201", description = "The pending override"),
        ApiResponse(responseCode = "404", description = "Business date not found"),
        ApiResponse(
            responseCode = "409",
            description = "The day is not open, no check fails, or an override already waits",
        ),
        ApiResponse(responseCode = "422", description = "The reason or the new date is invalid"),
    )
    fun request(
        @RequestBody @Valid request: RequestEndOfDayOverrideRequest,
    ): ResponseEntity<EndOfDayOverrideResponse> {
        val caller = CallerContextResolver.getTenantCaller()
        val created =
            service.request(caller, checkNotNull(request.reason), request.newBusinessDate)
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(created.toResponse().withoutReasons())
    }

    /** Authorises an override. */
    @PostMapping("/{override_id}/approve")
    @PreAuthorize("hasAuthority('${EndOfDayPermissions.OVERRIDE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Authorise ending an unsettled business day",
        description =
            "The person who asked may not, while the tenant keeps the second person, and " +
                "whoever authorises may not end the day. Requires `business_date.override`.",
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
        ApiResponse(responseCode = "200", description = "The authorised override"),
        ApiResponse(responseCode = "404", description = "No override of the tenant has this id"),
        ApiResponse(
            responseCode = "409",
            description = "Not pending, or its day is no longer the open one",
        ),
    )
    fun approve(
        @PathVariable("override_id") overrideId: UUID,
    ): EndOfDayOverrideResponse =
        service
            .approve(CallerContextResolver.getTenantCaller(), overrideId)
            .toResponse()
            .withoutReasons()

    /** Refuses an override. */
    @PostMapping("/{override_id}/reject")
    @PreAuthorize("hasAuthority('${EndOfDayPermissions.OVERRIDE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Refuse to end an unsettled business day",
        description =
            "The person who asked may not. Requires `business_date.override`.",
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
        ApiResponse(responseCode = "200", description = "The refused override"),
        ApiResponse(responseCode = "404", description = "No override of the tenant has this id"),
        ApiResponse(responseCode = "409", description = "The override is not pending"),
        ApiResponse(responseCode = "422", description = "The reason is invalid"),
    )
    fun reject(
        @PathVariable("override_id") overrideId: UUID,
        @RequestBody @Valid request: RejectEndOfDayOverrideRequest,
    ): EndOfDayOverrideResponse =
        service
            .reject(
                CallerContextResolver.getTenantCaller(),
                overrideId,
                checkNotNull(request.reason),
            ).toResponse()
            .withoutReasons()

    /** Takes an override back. */
    @PostMapping("/{override_id}/withdraw")
    @PreAuthorize("hasAuthority('${EndOfDayPermissions.REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Take back a request to end an unsettled day",
        description =
            "Only the person who asked may. Requires `cob.start`.",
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
        ApiResponse(responseCode = "200", description = "The withdrawn override"),
        ApiResponse(responseCode = "404", description = "No override of the tenant has this id"),
        ApiResponse(responseCode = "409", description = "The override is not pending"),
    )
    fun withdraw(
        @PathVariable("override_id") overrideId: UUID,
    ): EndOfDayOverrideResponse =
        service
            .withdraw(CallerContextResolver.getTenantCaller(), overrideId)
            .toResponse()
            .withoutReasons()

    private fun parseStatus(raw: String?): EndOfDayOverrideStatus? {
        if (raw.isNullOrEmpty()) return null
        return EndOfDayOverrideStatus.entries.firstOrNull { it.name == raw }
            ?: throw InvalidRequestException(
                "invalid_parameter",
                "The status parameter must be PENDING, APPROVED, USED, REJECTED or WITHDRAWN.",
            )
    }
}
