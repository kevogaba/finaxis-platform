package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.api.toResponse
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ProposeSwitchOffRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RejectSwitchOffRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.SwitchOffRequestResponse
import com.finaxis.platform.lifecycle.application.makerchecker.MakerCheckerSwitchRequest
import com.finaxis.platform.lifecycle.application.makerchecker.MakerCheckerSwitchRequestService
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchPermissions
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchRequestStatus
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
 * Requests to turn a maker-checker switch off (ADR 0066): one person asks, a second approves or
 * rejects, the requester withdraws. A switch is turned back on through the tenant settings routes.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MAKER_CHECKER_SWITCH_REQUESTS, version = ApiPaths.VERSION)
@Tag(name = "Maker-checker switches", description = "Turning a maker-checker switch off")
@SecurityRequirement(name = "bearer-key")
@Validated
class MakerCheckerSwitchController(
    private val service: MakerCheckerSwitchRequestService,
) {
    /** Lists the tenant's requests, newest first. */
    @GetMapping
    @Operation(
        summary = "List requests to turn a maker-checker switch off",
        description = "Newest first, optionally by status. Requires `settings.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Request page"),
        ApiResponse(responseCode = "400", description = "The status is unknown"),
    )
    fun list(
        @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<SwitchOffRequestResponse> {
        val result =
            service.list(
                CallerContextResolver.getTenantCaller(),
                parseStatus(status),
                page,
                size,
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one request. */
    @GetMapping("/{switch_request_id}")
    @Operation(
        summary = "Read a request to turn a maker-checker switch off",
        description = "Requires `settings.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The request"),
        ApiResponse(responseCode = "404", description = "No request of the tenant has this id"),
    )
    fun get(
        @PathVariable("switch_request_id") requestId: UUID,
    ): SwitchOffRequestResponse =
        service.get(CallerContextResolver.getTenantCaller(), requestId).toResponse()

    /** Asks for a switch to be turned off. */
    @PostMapping
    @PreAuthorize("hasAuthority('${MakerCheckerSwitchPermissions.DISABLE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask for a maker-checker switch to be turned off",
        description =
            "A second holder of `maker_checker_switch.disable` must approve it. Requires " +
                "`maker_checker_switch.disable`.",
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
        ApiResponse(responseCode = "201", description = "The pending request"),
        ApiResponse(
            responseCode = "409",
            description = "The switch is already off, or a request is already pending",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The setting is not a maker-checker switch, or the reason is invalid",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeSwitchOffRequest,
    ): ResponseEntity<SwitchOffRequestResponse> {
        val created =
            service.request(
                CallerContextResolver.getTenantCaller(),
                checkNotNull(request.setting),
                checkNotNull(request.reason),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(created.toResponse())
    }

    /** Approve turning a maker-checker switch off. */
    @PostMapping("/{switch_request_id}/approve")
    @PreAuthorize("hasAuthority('${MakerCheckerSwitchPermissions.DISABLE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve turning a maker-checker switch off",
        description =
            "Turns the switch off. The requester may not approve, and must still " +
                "hold the permission. Requires `maker_checker_switch.disable`.",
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
        ApiResponse(responseCode = "200", description = "The decided request"),
        ApiResponse(responseCode = "404", description = "No request of the tenant has this id"),
        ApiResponse(
            responseCode = "409",
            description =
                "Not pending, already off, or the requester no longer holds the permission",
        ),
    )
    fun approve(
        @PathVariable("switch_request_id") requestId: UUID,
    ): SwitchOffRequestResponse =
        service.approve(CallerContextResolver.getTenantCaller(), requestId).toResponse()

    /** Reject turning a maker-checker switch off. */
    @PostMapping("/{switch_request_id}/reject")
    @PreAuthorize("hasAuthority('${MakerCheckerSwitchPermissions.DISABLE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject turning a maker-checker switch off",
        description =
            "The requester may not reject. Requires `maker_checker_switch.disable`.",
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
        ApiResponse(responseCode = "200", description = "The decided request"),
        ApiResponse(responseCode = "404", description = "No request of the tenant has this id"),
        ApiResponse(responseCode = "409", description = "The request is not pending"),
    )
    fun reject(
        @PathVariable("switch_request_id") requestId: UUID,
        @RequestBody @Valid request: RejectSwitchOffRequest,
    ): SwitchOffRequestResponse =
        service
            .reject(
                CallerContextResolver.getTenantCaller(),
                requestId,
                checkNotNull(request.reason),
            ).toResponse()

    /** Withdraw a request to turn a maker-checker switch off. */
    @PostMapping("/{switch_request_id}/withdraw")
    @PreAuthorize("hasAuthority('${MakerCheckerSwitchPermissions.DISABLE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a request to turn a maker-checker switch off",
        description =
            "Only the requester may. Requires `maker_checker_switch.disable`.",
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
        ApiResponse(responseCode = "200", description = "The decided request"),
        ApiResponse(responseCode = "404", description = "No request of the tenant has this id"),
        ApiResponse(responseCode = "409", description = "The request is not pending"),
    )
    fun withdraw(
        @PathVariable("switch_request_id") requestId: UUID,
    ): SwitchOffRequestResponse =
        service.withdraw(CallerContextResolver.getTenantCaller(), requestId).toResponse()

    private fun parseStatus(raw: String?): MakerCheckerSwitchRequestStatus? {
        if (raw.isNullOrEmpty()) return null
        return MakerCheckerSwitchRequestStatus.entries.firstOrNull { it.name == raw }
            ?: throw InvalidRequestException(
                "invalid_parameter",
                "The status parameter must be PENDING, APPROVED, REJECTED or WITHDRAWN.",
            )
    }

    private fun MakerCheckerSwitchRequest.toResponse() =
        SwitchOffRequestResponse(
            id = id,
            setting = settingKey,
            status = status.name,
            requestReason = requestReason,
            requestedBy = requestedBy,
            requestedAt = requestedAt,
            decidedBy = decidedBy,
            decidedAt = decidedAt,
            decisionReason = decisionReason,
            people = people?.mapNotNull { it.toResponse() },
        )
}
