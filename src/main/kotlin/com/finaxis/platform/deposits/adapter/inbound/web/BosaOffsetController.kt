package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositOffsetResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositOffsetStateResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.RejectDepositOffsetRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toStateResponse
import com.finaxis.platform.deposits.application.leaving.DepositOffsetService
import com.finaxis.platform.deposits.application.query.LeavingQueryService
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.OffsetStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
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
 * Loans paid from members' member deposits (#600, ADR 0068 N11). The module that lends asks and
 * approves, because the loan moves with it; here a request is read, rejected or withdrawn. The
 * reads carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only
 * gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BOSA_OFFSETS, version = ApiPaths.VERSION)
@Tag(name = "Loans paid from member deposits", description = "Offsets against loans (#600)")
@SecurityRequirement(name = "bearer-key")
@Validated
class BosaOffsetController(
    private val reads: LeavingQueryService,
    private val offsets: DepositOffsetService,
) {
    /** Lists offsets, newest first. */
    @GetMapping
    @Operation(
        summary = "List offsets of member deposits against loans",
        description =
            "Lists offsets newest first; `status=PENDING` is what awaits a decision. Requires " +
                "`bosa_deposit.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Offset page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(required = false) status: OffsetStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositOffsetResponse> {
        val result = reads.offsets(DepositCaller.tenant(), BosaPolicy, status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one offset. */
    @GetMapping("/{bosa_offset_id}")
    @Operation(
        summary = "Read an offset of member deposits against a loan",
        description =
            "Returns one offset with the officers who asked and decided. Requires " +
                "`bosa_deposit.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The offset"),
        ApiResponse(
            responseCode = "404",
            description = "No offset has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("bosa_offset_id") offsetId: UUID,
    ): DepositOffsetResponse =
        reads.offset(DepositCaller.tenant(), BosaPolicy, offsetId).toResponse()

    /** Rejects a pending offset, with a reason. */
    @PostMapping("/{bosa_offset_id}/reject")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_DEPOSIT_OFFSET}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject an offset of member deposits against a loan",
        description =
            "Refuses the offset for the stated reason; never by the person who asked. Requires " +
                "`bosa_deposit.offset` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The offset is rejected"),
        ApiResponse(responseCode = "403", description = "The caller asked for it"),
        ApiResponse(
            responseCode = "404",
            description = "No offset has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "It awaits no decision"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun reject(
        @PathVariable("bosa_offset_id") offsetId: UUID,
        @RequestBody @Valid request: RejectDepositOffsetRequest,
    ): DepositOffsetStateResponse =
        offsets
            .reject(DepositCaller.tenant(), BosaPolicy, offsetId, request.reason)
            .toStateResponse()

    /** Withdraws the caller's own pending offset. */
    @PostMapping("/{bosa_offset_id}/withdraw")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_DEPOSIT_OFFSET}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw an offset of member deposits against a loan",
        description =
            "Gives the offset up; only the person who asked may. Requires " +
                "`bosa_deposit.offset` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The offset is withdrawn"),
        ApiResponse(responseCode = "403", description = "The caller did not ask for it"),
        ApiResponse(
            responseCode = "404",
            description = "No offset has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "It awaits no decision"),
    )
    fun withdraw(
        @PathVariable("bosa_offset_id") offsetId: UUID,
    ): DepositOffsetStateResponse =
        offsets.withdraw(DepositCaller.tenant(), BosaPolicy, offsetId).toStateResponse()
}
