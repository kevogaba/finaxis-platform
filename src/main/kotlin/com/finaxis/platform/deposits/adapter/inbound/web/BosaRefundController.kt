package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositRefundResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.leaving.DepositRefundService
import com.finaxis.platform.deposits.application.query.LeavingQueryService
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.RefundStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * What members who left, or their nominees, were sent of their member deposits (#600, ADR 0068
 * N11). The completion of the exit sends it; the reads carry no `@PreAuthorize`: the target-aware
 * `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BOSA_REFUNDS, version = ApiPaths.VERSION)
@Tag(name = "Refunds of member deposits", description = "What a member who left was sent (#600)")
@SecurityRequirement(name = "bearer-key")
@Validated
class BosaRefundController(
    private val reads: LeavingQueryService,
    private val refunds: DepositRefundService,
) {
    /** Lists refunds, newest first. */
    @GetMapping
    @Operation(
        summary = "List refunds of member deposits",
        description =
            "Lists refunds newest first; `status=OWED` is what never arrived and has to be paid " +
                "again. Requires `bosa_deposit.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Refund page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(required = false) status: RefundStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositRefundResponse> {
        val result = reads.refunds(DepositCaller.tenant(), BosaPolicy, status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one refund. */
    @GetMapping("/{bosa_refund_id}")
    @Operation(
        summary = "Read a refund of member deposits",
        description = "Returns one refund. Requires `bosa_deposit.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The refund"),
        ApiResponse(
            responseCode = "404",
            description = "No refund has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("bosa_refund_id") refundId: UUID,
    ): DepositRefundResponse =
        reads.refund(DepositCaller.tenant(), BosaPolicy, refundId).toResponse()

    /** Pays a refund that came back once more. */
    @PostMapping("/{bosa_refund_id}/pay-again")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_DEPOSIT_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Pay a refund of member deposits again",
        description =
            "Sends a refund whose payout never arrived once more, for the same amount and to the " +
                "same person. Requires `bosa_deposit.approve` at the account's branch, " +
                "with that branch selected.",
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
        ApiResponse(responseCode = "200", description = "A new payout waits"),
        ApiResponse(
            responseCode = "404",
            description = "No refund has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The refund is not owed"),
    )
    fun payAgain(
        @PathVariable("bosa_refund_id") refundId: UUID,
    ): DepositRefundResponse =
        refunds.payAgain(DepositCaller.tenant(), BosaPolicy, refundId).toResponse()
}
