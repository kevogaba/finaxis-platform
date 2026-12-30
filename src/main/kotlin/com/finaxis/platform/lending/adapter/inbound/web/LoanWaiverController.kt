package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingReasonRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanWaiverResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.waiver.LoanWaiverApprovalService
import com.finaxis.platform.lending.application.waiver.LoanWaiverQueryService
import com.finaxis.platform.lending.application.waiver.LoanWaiverService
import com.finaxis.platform.lending.application.waiver.WaiverFilter
import com.finaxis.platform.lending.domain.DecisionStatus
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
    "No such waiver; answered only to a tenant-wide holder. Any other caller gets the 403 for " +
        "an unknown or invisible one."

/**
 * What people ask to waive of loans, and the decisions (#614, ADR 0069 N10). The reads carry no
 * `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_WAIVERS, version = ApiPaths.VERSION)
@Tag(name = "Loan waivers", description = "Penalties, charges and interest a member need not pay")
@SecurityRequirement(name = "bearer-key")
@Validated
class LoanWaiverController(
    private val queries: LoanWaiverQueryService,
    private val waivers: LoanWaiverService,
    private val approvals: LoanWaiverApprovalService,
) {
    /** Lists them. */
    @GetMapping
    @Operation(
        summary = "List loan waivers",
        description =
            "Lists what was asked to be waived of the loans of the branches you may see, newest " +
                "first. Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A page"),
        ApiResponse(
            responseCode = "400",
            description = "A filter, the page or the size is not admissible",
        ),
    )
    fun list(
        @RequestParam("loan_id", required = false) loanId: UUID?,
        @RequestParam(required = false) status: DecisionStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanWaiverResponse> {
        val filter = WaiverFilter(loanId, status)
        val result = queries.list(LendingCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one. */
    @GetMapping("/{loan_waiver_id}")
    @Operation(
        summary = "Read a loan waiver",
        description =
            "Returns one with its reason and the decision. Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The waiver"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun get(
        @PathVariable("loan_waiver_id") id: UUID,
    ): LoanWaiverResponse = queries.get(LendingCaller.tenant(), id).toResponse()

    /** Approves one, which takes it off the loan. */
    @PostMapping("/{loan_waiver_id}/approve")
    @PreAuthorize("hasAuthority('${LendingPermissions.LOAN_WAIVER_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Approve a loan waiver",
        description =
            "Takes the amount off the loan at once, and closes a loan of which nothing is left. " +
                "Another person than the one who asked, unless the institution turned that off; " +
                "never the borrower or somebody related to them; and only up to your own " +
                "`LOAN_WAIVE` limit, without which you approve nothing. Requires " +
                "`loan_waiver.approve` at the loan's branch.",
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
            description = "Waived",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "The waiver is not PENDING, the loan is not running, or less can be waived now",
        ),
    )
    fun approve(
        @PathVariable("loan_waiver_id") id: UUID,
    ): LendingChangeResponse = approvals.approve(LendingCaller.tenant(), id).toChange()

    /** Rejects one. */
    @PostMapping("/{loan_waiver_id}/reject")
    @PreAuthorize("hasAuthority('${LendingPermissions.LOAN_WAIVER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a loan waiver",
        description =
            "Rejects what another person asked for, with a reason. Requires " +
                "`loan_waiver.approve` at the loan's branch.",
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
            description = "Rejected",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "The waiver is not PENDING"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun reject(
        @PathVariable("loan_waiver_id") id: UUID,
        @RequestBody @Valid request: LendingReasonRequest,
    ): LendingChangeResponse = waivers.reject(LendingCaller.tenant(), id, request.reason).toChange()

    /** Takes one back. */
    @PostMapping("/{loan_waiver_id}/withdraw")
    @PreAuthorize("hasAuthority('${LendingPermissions.LOAN_WAIVER_REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a loan waiver",
        description =
            "Takes a request back; only whoever made it may. Requires `loan_waiver.request` at " +
                "the loan's branch.",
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
            description = "Withdrawn",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "The waiver is not PENDING"),
    )
    fun withdraw(
        @PathVariable("loan_waiver_id") id: UUID,
    ): LendingChangeResponse = waivers.withdraw(LendingCaller.tenant(), id).toChange()
}
