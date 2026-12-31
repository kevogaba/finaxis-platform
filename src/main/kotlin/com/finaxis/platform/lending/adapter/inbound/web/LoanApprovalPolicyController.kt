package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.AMOUNT_PATTERN
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingReasonRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanApprovalPolicyResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanPolicyRouteResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.ProposeLoanApprovalPolicyRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicyService
import com.finaxis.platform.lending.application.policy.LoanPolicyFilter
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanFlag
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
import jakarta.validation.constraints.Pattern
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
 * Policies that say who approves which loans (#606, ADR 0069 N2). The reads carry no
 * `@PreAuthorize`: the `@GatedRead` service method is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_APPROVAL_POLICIES, version = ApiPaths.VERSION)
@Tag(
    name = "Loan approval policies",
    description = "Who approves which loans (#606)",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class LoanApprovalPolicyController(
    private val policies: LoanApprovalPolicyService,
) {
    /** Lists them. */
    @GetMapping
    @Operation(
        summary = "List loan approval policies",
        description =
            "Lists the versions by code and then the newest first. Requires `loan_policy.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "A page",
        ),
        ApiResponse(
            responseCode = "400",
            description = "A filter, the page or the size is not admissible",
        ),
    )
    fun list(
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) status: DecisionStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanApprovalPolicyResponse> {
        val result =
            policies.list(
                LendingCaller.tenant(),
                LoanPolicyFilter(code, status),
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

    /** Reads one. */
    @GetMapping("/{loan_approval_policy_id}")
    @Operation(
        summary = "Read a loan approval policy",
        description =
            "Returns one loan approval policy of any status. Requires `loan_policy.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The loan approval policy",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such loan approval policy in the tenant",
        ),
    )
    fun get(
        @PathVariable("loan_approval_policy_id") id: UUID,
    ): LoanApprovalPolicyResponse = policies.get(LendingCaller.tenant(), id).toResponse()

    /** Shows the stages one loan would go through. */
    @GetMapping("/{loan_approval_policy_id}/route")
    @Operation(
        summary = "Preview the stages of one loan",
        description =
            "Returns, in order, the stages a loan of the amount with the flags would go " +
                "through under this version, whatever its status. Requires `loan_policy.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The stages",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such loan approval policy in the tenant",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The amount is not one of a loan",
        ),
    )
    fun route(
        @PathVariable("loan_approval_policy_id") id: UUID,
        @RequestParam @Pattern(regexp = AMOUNT_PATTERN) amount: String,
        @RequestParam(required = false) flags: Set<LoanFlag>?,
    ): LoanPolicyRouteResponse {
        val route =
            policies.route(
                LendingCaller.tenant(),
                id,
                amount.toBigDecimal(),
                flags.orEmpty(),
            )
        return route.toResponse()
    }

    /** Proposes a version, which waits for a second person. */
    @PostMapping
    @PreAuthorize("hasAuthority('${LendingPermissions.POLICY_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose a loan approval policy",
        description =
            "Proposes a whole version of the policy with this code, starting from the " +
                "business date to one year after it and after the approved version. For every " +
                "amount some stage decides, one that the board decides for insiders, and a " +
                "committee where the law asks for one. One version of a code may be pending. " +
                "Requires `loan_policy.propose`.",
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
            description = "Proposed (PENDING)",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A version of the code is already pending, the tenant has no business date " +
                    "or no pack version in force, or the pack does not say whether a committee " +
                    "is needed",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A stage, the code, the name or the start is not admissible",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeLoanApprovalPolicyRequest,
    ): ResponseEntity<LendingChangeResponse> {
        val proposed = policies.propose(LendingCaller.tenant(), request.toTerms())
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(proposed.toChange())
    }

    /** Approves what another person proposed. */
    @PostMapping("/{loan_approval_policy_id}/approve")
    @PreAuthorize("hasAuthority('${LendingPermissions.POLICY_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a loan approval policy",
        description =
            "Approves a PENDING version, closing the approved one the day before it starts. " +
                "Its rules are checked again. Whoever proposed it may not approve it, unless " +
                "the tenant switched the second person off. Requires `loan_policy.approve`.",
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
            description = "Approved",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such loan approval policy in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The loan approval policy is not PENDING",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The start has passed or is not after the approved version, or the stages " +
                    "are not a policy",
        ),
    )
    fun approve(
        @PathVariable("loan_approval_policy_id") id: UUID,
    ): LendingChangeResponse =
        policies
            .approve(LendingCaller.tenant(), id)
            .toChange()

    /** Rejects what another person proposed. */
    @PostMapping("/{loan_approval_policy_id}/reject")
    @PreAuthorize("hasAuthority('${LendingPermissions.POLICY_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a loan approval policy",
        description =
            "Rejects a PENDING loan approval policy with a reason. Whoever proposed it " +
                "withdraws it instead. Requires `loan_policy.approve`.",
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
        ApiResponse(
            responseCode = "404",
            description = "No such loan approval policy in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The loan approval policy is not PENDING",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or too long",
        ),
    )
    fun reject(
        @PathVariable("loan_approval_policy_id") id: UUID,
        @RequestBody @Valid request: LendingReasonRequest,
    ): LendingChangeResponse =
        policies
            .reject(LendingCaller.tenant(), id, request.reason)
            .toChange()

    /** Withdraws one's own proposal. */
    @PostMapping("/{loan_approval_policy_id}/withdraw")
    @PreAuthorize("hasAuthority('${LendingPermissions.POLICY_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a loan approval policy",
        description =
            "Withdraws a PENDING loan approval policy. Only whoever proposed it may. " +
                "Requires `loan_policy.propose`.",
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
        ApiResponse(
            responseCode = "404",
            description = "No such loan approval policy in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The loan approval policy is not PENDING",
        ),
    )
    fun withdraw(
        @PathVariable("loan_approval_policy_id") id: UUID,
    ): LendingChangeResponse =
        policies
            .withdraw(LendingCaller.tenant(), id)
            .toChange()
}
