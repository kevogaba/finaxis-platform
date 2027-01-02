package com.finaxis.platform.creditrisk.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.GuaranteeChangeResponse
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.GuaranteeDetailResponse
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.GuaranteeResponse
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.RequestGuaranteeRequest
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.toChange
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeFilter
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeQueryService
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeService
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeSubstitutionService
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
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
import java.util.UUID

private const val NOT_FOUND =
    "No such guarantee; answered only to a tenant-wide holder. Any other caller gets the 403 for " +
        "an unknown or invisible one."

/**
 * The members who stand for loans (#625, ADR 0070 N2). The reads carry no `@PreAuthorize`: the
 * target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.GUARANTEES, version = ApiPaths.VERSION)
@Tag(name = "Guarantees", description = "Members who stand for the loans of others")
@SecurityRequirement(name = "bearer-key")
@Validated
class GuaranteeController(
    private val queries: GuaranteeQueryService,
    private val guarantees: GuaranteeService,
    private val substitutions: GuaranteeSubstitutionService,
) {
    /** Lists them. */
    @GetMapping
    @Operation(
        summary = "List guarantees",
        description =
            "Lists who stands for which loan of the branches you may see, newest first, with " +
                "whether they agreed. Requires `guarantee.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A page"),
        ApiResponse(
            responseCode = "400",
            description = "A filter, the page or the size is not admissible",
        ),
    )
    @Suppress("LongParameterList") // One query parameter each.
    fun list(
        @RequestParam("guarantor_member_id", required = false) guarantorId: UUID?,
        @RequestParam("borrower_member_id", required = false) borrowerId: UUID?,
        @RequestParam("loan_application_id", required = false) applicationId: UUID?,
        @RequestParam("loan_id", required = false) loanId: UUID?,
        @RequestParam(required = false) status: GuaranteeStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<GuaranteeResponse> {
        val filter = GuaranteeFilter(guarantorId, borrowerId, applicationId, loanId, status)
        val result = queries.list(CreditRiskCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one. */
    @GetMapping("/{guarantee_id}")
    @Operation(
        summary = "Read a guarantee",
        description =
            "Returns one with what it holds, how it changed, and the loan: what the guarantor " +
                "has to be told before they agree. Requires `guarantee.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The guarantee"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun get(
        @PathVariable("guarantee_id") id: UUID,
    ): GuaranteeDetailResponse = queries.get(CreditRiskCaller.tenant(), id).toResponse()

    /** Takes one back. */
    @PostMapping("/{guarantee_id}/cancel")
    @PreAuthorize("hasAuthority('${CreditRiskPermissions.GUARANTEE_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Cancel a guarantee",
        description =
            "Takes back one that holds no money yet, whether or not the member agreed, and so " +
                "also a proposed change of guarantor. One that holds money is replaced instead. " +
                "Requires `guarantee.capture` at its branch.",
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
            description = "Cancelled",
            content = [Content(schema = Schema(implementation = GuaranteeChangeResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "It holds money already, or has ended"),
    )
    fun cancel(
        @PathVariable("guarantee_id") id: UUID,
    ): GuaranteeChangeResponse = guarantees.cancel(CreditRiskCaller.tenant(), id).toChange()

    /** Proposes another guarantor in the place of this one. */
    @PostMapping("/{guarantee_id}/substitutions")
    @PreAuthorize("hasAuthority('${CreditRiskPermissions.GUARANTEE_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose another guarantor",
        description =
            "Asks another member to take the place of this guarantee, for at least what it " +
                "stands for now. Nothing changes until they agree and the change is approved. " +
                "Requires `guarantee.capture` at its branch.",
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
            description = "Proposed: the new guarantee (REQUESTED)",
            content = [Content(schema = Schema(implementation = GuaranteeChangeResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "The guarantee holds no money of a live loan, is being replaced already, or " +
                    "the new member stands for the loan or has not enough free money",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The amount is not valid or too small, or the member is unknown, may not " +
                    "guarantee, or is the borrower or signs for them",
        ),
    )
    fun substitute(
        @PathVariable("guarantee_id") id: UUID,
        @RequestBody @Valid request: RequestGuaranteeRequest,
    ): ResponseEntity<GuaranteeChangeResponse> =
        substitutions
            .propose(CreditRiskCaller.tenant(), id, request.toAsk())
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toChange()) }

    /** Approves a proposed change of guarantor. */
    @PostMapping("/{guarantee_id}/approve")
    @PreAuthorize("hasAuthority('${CreditRiskPermissions.GUARANTEE_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a change of guarantor",
        description =
            "Holds the money of the new guarantor, who has to have agreed, and frees the old " +
                "one's. Never somebody with an interest in the loan; another person than the " +
                "proposer where the institution asks for that. Requires `guarantee.approve` at " +
                "its branch.",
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
            description = "The new guarantee (ACTIVE)",
            content = [Content(schema = Schema(implementation = GuaranteeChangeResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "It replaces no other, was decided already, the member has not agreed, may not " +
                    "guarantee or has not enough free money, or the loan is over",
        ),
    )
    fun approve(
        @PathVariable("guarantee_id") id: UUID,
    ): GuaranteeChangeResponse = substitutions.approve(CreditRiskCaller.tenant(), id).toChange()
}
