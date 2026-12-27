package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.SuspenseResolutionResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.suspense.SuspenseQueryService
import com.finaxis.platform.payments.application.suspense.SuspenseService
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.SuspenseResolutionStatus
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
 * What people say of money in suspense, and the decisions (#577, ADR 0067 M8). The list carries no
 * `@PreAuthorize`: the target-aware `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SUSPENSE_RESOLUTIONS, version = ApiPaths.VERSION)
@Tag(name = "Suspense", description = "Money whose owner is not known (#577)")
@SecurityRequirement(name = "bearer-key")
class SuspenseResolutionController(
    private val reads: SuspenseQueryService,
    private val suspense: SuspenseService,
) {
    /** Lists requests, latest first. */
    @GetMapping
    @Operation(
        summary = "List requests about money in suspense",
        description =
            "Lists requests, latest first, by status when given. Requires `receipt.view`; a " +
                "branch-scoped caller sees those of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Request page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: SuspenseResolutionStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<SuspenseResolutionResponse> {
        val result = reads.resolutions(PaymentCaller.tenant(), status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Approves a request, which moves the money. */
    @PostMapping("/{suspense_resolution_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SUSPENSE_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Approve a request about money in suspense",
        description =
            "Approves a request: the money leaves suspense and pays what the request says, " +
                "or is recorded as sent back. Another person than the one who asked " +
                "approves, unless the tenant switched " +
                "`require_maker_checker_for_suspense_resolutions` off. Money for another " +
                "branch also needs `journal.post_inter_branch`. Requires `suspense.approve` " +
                "at its branch.",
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
                Content(schema = Schema(implementation = SuspenseResolutionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The request is not pending, the day is not open, or a part can no longer be " +
                    "paid",
        ),
    )
    fun approve(
        @PathVariable("suspense_resolution_id") resolutionId: UUID,
    ): SuspenseResolutionResponse =
        suspense
            .approve(PaymentCaller.tenant(), resolutionId)
            .toResponse()
            .withoutTypedText()

    /** Rejects a request. */
    @PostMapping("/{suspense_resolution_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SUSPENSE_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Reject a request about money in suspense",
        description =
            "Rejects a request with a reason of 1 to 500 characters; never the person who " +
                "asked. Requires `suspense.approve` at its branch.",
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
                Content(schema = Schema(implementation = SuspenseResolutionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The request is not pending",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("suspense_resolution_id") resolutionId: UUID,
        @RequestBody @Valid request: ReceiptReasonRequest,
    ): SuspenseResolutionResponse =
        suspense
            .reject(PaymentCaller.tenant(), resolutionId, request.reason)
            .toResponse()
            .withoutTypedText()

    /** Takes a request back. */
    @PostMapping("/{suspense_resolution_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SUSPENSE_RESOLVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Withdraw a request about money in suspense",
        description =
            "Takes a pending request back; only the person who asked. Requires " +
                "`suspense.resolve` at its branch.",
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
                Content(schema = Schema(implementation = SuspenseResolutionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The request is not pending",
        ),
    )
    fun withdraw(
        @PathVariable("suspense_resolution_id") resolutionId: UUID,
    ): SuspenseResolutionResponse =
        suspense
            .withdraw(PaymentCaller.tenant(), resolutionId)
            .toResponse()
            .withoutTypedText()
}
