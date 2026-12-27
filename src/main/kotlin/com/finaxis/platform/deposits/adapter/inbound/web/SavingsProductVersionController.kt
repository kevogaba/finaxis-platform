package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositVersionReasonRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.SavingsProductVersionResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toSavingsResponse
import com.finaxis.platform.deposits.application.product.DepositProductVersionService
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.SavingsPolicy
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
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * One version of the terms of a product of withdrawable savings and term deposits (FOSA)
 * and its decision (#587, ADR 0068 D4). The read carries no `@PreAuthorize`: the `@GatedRead`
 * service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_PRODUCT_VERSIONS, version = ApiPaths.VERSION)
@Tag(
    name = "Savings products",
    description = "Products of withdrawable savings and term deposits, and their terms (#587)",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class SavingsProductVersionController(
    private val versions: DepositProductVersionService,
) {
    /** Reads one version of any status. */
    @GetMapping("/{savings_product_version_id}")
    @Operation(
        summary = "Read a version of a savings product",
        description = "Returns one version with its terms. Requires `savings_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The version"),
        ApiResponse(responseCode = "404", description = "No such version in the tenant"),
    )
    fun get(
        @PathVariable("savings_product_version_id") versionId: UUID,
    ): SavingsProductVersionResponse =
        versions
            .get(DepositCaller.tenant(), SavingsPolicy, versionId)
            .toSavingsResponse()

    /** Approves a version another person proposed. */
    @PostMapping("/{savings_product_version_id}/approve")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_PRODUCT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve terms of a savings product",
        description =
            "Approves a PENDING version, closing the approved one the day before it starts. The " +
                "terms are checked again. The proposer may not approve it, unless the tenant " +
                "switched the second person off. Requires `savings_product.approve`.",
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
            description = "Version approved",
            content = [
                Content(
                    schema = Schema(implementation = SavingsProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "No such version in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description =
                "The start has passed or is not after the approved version, or the terms no " +
                    "longer satisfy the pack or the mapping set",
        ),
    )
    fun approve(
        @PathVariable("savings_product_version_id") versionId: UUID,
    ): SavingsProductVersionResponse =
        versions
            .approve(DepositCaller.tenant(), SavingsPolicy, versionId)
            .toSavingsResponse()

    /** Rejects a version another person proposed. */
    @PostMapping("/{savings_product_version_id}/reject")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_PRODUCT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject terms of a savings product",
        description =
            "Rejects a PENDING version with a reason of 1 to 500 characters. The proposer may " +
                "not reject it. Requires `savings_product.approve`.",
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
            description = "Version rejected",
            content = [
                Content(
                    schema = Schema(implementation = SavingsProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "No such version in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description =
                "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("savings_product_version_id") versionId: UUID,
        @RequestBody @Valid request: DepositVersionReasonRequest,
    ): SavingsProductVersionResponse =
        versions
            .reject(DepositCaller.tenant(), SavingsPolicy, versionId, request.reason)
            .toSavingsResponse()

    /** Withdraws a version the caller proposed. */
    @PostMapping("/{savings_product_version_id}/withdraw")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw terms of a savings product",
        description =
            "Withdraws a PENDING version. Only the proposer may. Requires " +
                "`savings_product.propose`.",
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
            description = "Version withdrawn",
            content = [
                Content(
                    schema = Schema(implementation = SavingsProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "No such version in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
    )
    fun withdraw(
        @PathVariable("savings_product_version_id") versionId: UUID,
    ): SavingsProductVersionResponse =
        versions
            .withdraw(DepositCaller.tenant(), SavingsPolicy, versionId)
            .toSavingsResponse()
}
