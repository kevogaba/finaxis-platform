package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.TellerApprovalResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.TellerReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.teller.TellerApprovalQueryService
import com.finaxis.platform.payments.application.teller.TellerApprovalService
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TellerApprovalStatus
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * What tellers ask above their own limits, and the decisions (#578, ADR 0067 M11). The reads carry
 * no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.TELLER_APPROVALS, version = ApiPaths.VERSION)
@Tag(name = "Tellers", description = "Cash taken from and paid to members (#578)")
@SecurityRequirement(name = "bearer-key")
class TellerApprovalController(
    private val reads: TellerApprovalQueryService,
    private val approvals: TellerApprovalService,
) {
    /** Lists requests, latest first. */
    @GetMapping
    @Operation(
        summary = "List requests for cash above a teller's limit",
        description =
            "Lists requests, latest first, by status when given. Requires `till.view`; a " +
                "branch-scoped caller sees those at the tills of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Request page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: TellerApprovalStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<TellerApprovalResponse> {
        val result = reads.approvals(PaymentCaller.tenant(), status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one request. */
    @GetMapping("/{teller_approval_id}")
    @Operation(
        summary = "Read a request for cash above a teller's limit",
        description = "Returns one request. Requires `till.view` at the till's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The request"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("teller_approval_id") approvalId: UUID,
    ): TellerApprovalResponse = reads.approval(PaymentCaller.tenant(), approvalId).toResponse()

    /** Allows what was asked, once. */
    @PostMapping("/{teller_approval_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TELLER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve cash above a teller's limit",
        description =
            "Allows the act once. The approver's own limit must cover the amount. " +
                "Another person than the teller approves, unless the tenant switched " +
                "`require_maker_checker_for_teller_limits` off. Requires " +
                "`teller_transaction.approve` at the till's branch.",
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
            description = "The approved request",
            content = [
                Content(schema = Schema(implementation = TellerApprovalResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The request is not pending",
        ),
    )
    fun approve(
        @PathVariable("teller_approval_id") approvalId: UUID,
    ): TellerApprovalResponse =
        approvals
            .approve(PaymentCaller.tenant(), approvalId)
            .toResponse()
            .withoutTypedText()

    /** Refuses a request. */
    @PostMapping("/{teller_approval_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TELLER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject cash above a teller's limit",
        description =
            "Refuses the request with a reason of 1 to 500 characters; never the " +
                "person who asked. Requires `teller_transaction.approve` at the till's " +
                "branch.",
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
            description = "The rejected request",
            content = [
                Content(schema = Schema(implementation = TellerApprovalResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The request is not pending",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("teller_approval_id") approvalId: UUID,
        @RequestBody @Valid request: TellerReasonRequest,
    ): TellerApprovalResponse =
        approvals
            .reject(PaymentCaller.tenant(), approvalId, request.reason)
            .toResponse()
            .withoutTypedText()

    /** Takes a request back. */
    @PostMapping("/{teller_approval_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_OPERATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a request for cash above a teller's limit",
        description =
            "Takes a pending request back; only the person who asked. Requires " +
                "`till_session.operate` at the till's branch.",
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
            description = "The withdrawn request",
            content = [
                Content(schema = Schema(implementation = TellerApprovalResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The request is not pending",
        ),
    )
    fun withdraw(
        @PathVariable("teller_approval_id") approvalId: UUID,
    ): TellerApprovalResponse =
        approvals
            .withdraw(PaymentCaller.tenant(), approvalId)
            .toResponse()
            .withoutTypedText()
}
