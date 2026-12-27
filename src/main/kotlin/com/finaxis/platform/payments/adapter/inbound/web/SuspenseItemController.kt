package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.ResolveSuspenseRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.SuspenseItemDetailsResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.SuspenseItemResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.SuspenseResolutionResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toClaim
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.suspense.SuspenseFilter
import com.finaxis.platform.payments.application.suspense.SuspenseQueryService
import com.finaxis.platform.payments.application.suspense.SuspenseService
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.SuspenseStatus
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Money that arrived and nobody recognises (#577, ADR 0067 M8). The reads carry no
 * `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SUSPENSE_ITEMS, version = ApiPaths.VERSION)
@Tag(name = "Suspense", description = "Money whose owner is not known (#577)")
@SecurityRequirement(name = "bearer-key")
class SuspenseItemController(
    private val reads: SuspenseQueryService,
    private val suspense: SuspenseService,
) {
    /** Lists items, the oldest first. */
    @GetMapping
    @Operation(
        summary = "List money in suspense",
        description =
            "Lists items, the oldest first, by status, branch and whether they were " +
                "escalated when given. `overdue_on` keeps the open ones whose last day to be " +
                "settled is before that date. Requires `receipt.view`; a branch-scoped caller " +
                "sees those of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Item page"),
        ApiResponse(
            responseCode = "400",
            description = "A page, size, date or filter is not valid",
        ),
    )
    @Suppress("LongParameterList") // Spring binds each query parameter to an argument.
    fun list(
        @RequestParam(required = false) status: SuspenseStatus?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam(required = false) escalated: Boolean?,
        @Parameter(description = "A business date, `dd-MM-yyyy`.")
        @RequestParam("overdue_on", required = false)
        overdueOn: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<SuspenseItemResponse> {
        val filter =
            SuspenseFilter(
                status = status,
                branchId = branchId,
                escalated = escalated,
                overdueOn = overdueOn?.let { paymentQueryDate("overdue_on", it) },
            )
        val result = reads.items(PaymentCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one item. */
    @GetMapping("/{suspense_item_id}")
    @Operation(
        summary = "Read money in suspense",
        description =
            "Returns one item and everything that was said of it, latest first. Requires " +
                "`receipt.view` at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The item"),
        ApiResponse(
            responseCode = "404",
            description = "No item has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("suspense_item_id") itemId: UUID,
    ): SuspenseItemDetailsResponse = reads.item(PaymentCaller.tenant(), itemId).toResponse()

    /** Says whose money it is, or that it was sent back. */
    @PostMapping("/{suspense_item_id}/resolutions")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SUSPENSE_RESOLVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Resolve money in suspense",
        description =
            "Asks to give an open item to a member (`IDENTIFY`), or to record that the bank " +
                "or provider sent it back (`REFUND`). Nothing moves until the request is " +
                "approved, and one request waits at a time. Requires `suspense.resolve` at " +
                "the branch of the item.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ResponseStatus(HttpStatus.CREATED)
    @ApiResponses(
        ApiResponse(
            responseCode = "201",
            description = "The request (PENDING)",
            content = [
                Content(schema = Schema(implementation = SuspenseResolutionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No item has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The item was settled, a request waits, or the member may not be paid for",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The kind lacks what it needs, or a part or a text is not valid",
        ),
    )
    fun resolve(
        @PathVariable("suspense_item_id") itemId: UUID,
        @RequestBody @Valid request: ResolveSuspenseRequest,
    ): SuspenseResolutionResponse =
        suspense
            .request(PaymentCaller.tenant(), itemId, request.toClaim())
            .toResponse()
            .withoutTypedText()
}
