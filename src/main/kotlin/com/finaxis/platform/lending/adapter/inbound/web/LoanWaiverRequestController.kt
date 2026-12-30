package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.RequestLoanWaiverRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.application.waiver.LoanWaiverService
import com.finaxis.platform.lending.domain.LendingPermissions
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** The one act on a waiver that starts from its loan. */
@RestController
@RequestMapping("${ApiPaths.Routes.LOANS}/{loan_id}/waivers", version = ApiPaths.VERSION)
@Tag(name = "Loan waivers", description = "Penalties, charges and interest a member need not pay")
@SecurityRequirement(name = "bearer-key")
class LoanWaiverRequestController(
    private val waivers: LoanWaiverService,
) {
    /** Asks for one. */
    @PostMapping
    @PreAuthorize("hasAuthority('${LendingPermissions.LOAN_WAIVER_REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask to waive part of a loan",
        description =
            "Asks that the member need not pay a penalty, a charge or earned interest. Nothing " +
                "changes until it is approved. Principal and insurance are never waived. One of " +
                "each kind may wait for a loan. Requires `loan_waiver.request` at its branch.",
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
            description = "Asked for (PENDING)",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such loan; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The loan is not running, one of this kind already waits, or it is more than " +
                    "can be waived",
        ),
        ApiResponse(responseCode = "422", description = "The amount or the reason is not valid"),
    )
    fun request(
        @PathVariable("loan_id") loanId: UUID,
        @RequestBody @Valid request: RequestLoanWaiverRequest,
    ): ResponseEntity<LendingChangeResponse> =
        waivers
            .request(LendingCaller.tenant(), request.toCommand(loanId))
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toChange()) }
}
