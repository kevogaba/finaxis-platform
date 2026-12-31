package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingReasonRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanProductVersionResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.product.LoanProductVersionService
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * One version of the terms of a loan product and its decision (#605). The reads carry no
 * `@PreAuthorize`: the `@GatedRead` service method is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_PRODUCT_VERSIONS, version = ApiPaths.VERSION)
@Tag(
    name = "Loan product versions",
    description = "The terms of the loan products and their decisions (#605)",
)
@SecurityRequirement(name = "bearer-key")
class LoanProductVersionController(
    private val versions: LoanProductVersionService,
) {
    /** Reads one. */
    @GetMapping("/{loan_product_version_id}")
    @Operation(
        summary = "Read a version of the terms",
        description =
            "Returns one version of any status. Requires `loan_product.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description =
                "The version",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such version in the tenant",
        ),
    )
    fun get(
        @PathVariable("loan_product_version_id") id: UUID,
    ): LoanProductVersionResponse = versions.get(LendingCaller.tenant(), id).toResponse()

    /** Approves what another person proposed. */
    @PostMapping("/{loan_product_version_id}/approve")
    @PreAuthorize("hasAuthority('${LendingPermissions.PRODUCT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve terms of a loan product",
        description =
            "Approves a PENDING version, closing the approved one the day before it starts. " +
                "Everything asked of the terms is checked again. Whoever proposed it may not " +
                "approve it, unless the tenant switched the second person off. Requires " +
                "`loan_product.approve`.",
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
            description =
                "Approved",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such version in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The version is not PENDING, or what the terms are checked against is " +
                    "missing",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The start has passed or is not after the approved version, or a term is " +
                    "no longer admissible",
        ),
    )
    fun approve(
        @PathVariable("loan_product_version_id") id: UUID,
    ): LendingChangeResponse = versions.approve(LendingCaller.tenant(), id).toChange()

    /** Rejects what another person proposed. */
    @PostMapping("/{loan_product_version_id}/reject")
    @PreAuthorize("hasAuthority('${LendingPermissions.PRODUCT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject terms of a loan product",
        description =
            "Rejects a PENDING version with a reason. Whoever proposed it withdraws it " +
                "instead. Requires `loan_product.approve`.",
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
            description =
                "Rejected",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such version in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The version is not PENDING",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The reason is missing or too long",
        ),
    )
    fun reject(
        @PathVariable("loan_product_version_id") id: UUID,
        @RequestBody @Valid request: LendingReasonRequest,
    ): LendingChangeResponse =
        versions.reject(LendingCaller.tenant(), id, request.reason).toChange()

    /** Withdraws one's own proposal. */
    @PostMapping("/{loan_product_version_id}/withdraw")
    @PreAuthorize("hasAuthority('${LendingPermissions.PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw terms of a loan product",
        description =
            "Withdraws a PENDING version. Only whoever proposed it may. Requires " +
                "`loan_product.propose`.",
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
            description =
                "Withdrawn",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such version in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The version is not PENDING",
        ),
    )
    fun withdraw(
        @PathVariable("loan_product_version_id") id: UUID,
    ): LendingChangeResponse = versions.withdraw(LendingCaller.tenant(), id).toChange()
}
