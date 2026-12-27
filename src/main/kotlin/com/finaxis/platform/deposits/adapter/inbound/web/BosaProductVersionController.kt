package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.BosaProductVersionResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositVersionReasonRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toBosaResponse
import com.finaxis.platform.deposits.application.product.DepositProductVersionService
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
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
 * One version of the terms of a product of non-withdrawable member deposits (BOSA)
 * and its decision (#587, ADR 0068 D4). The read carries no `@PreAuthorize`: the `@GatedRead`
 * service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BOSA_PRODUCT_VERSIONS, version = ApiPaths.VERSION)
@Tag(
    name = "BOSA deposit products",
    description = "Products of non-withdrawable member deposits, and their terms (#587)",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class BosaProductVersionController(
    private val versions: DepositProductVersionService,
) {
    /** Reads one version of any status. */
    @GetMapping("/{bosa_product_version_id}")
    @Operation(
        summary = "Read a version of a BOSA deposit product",
        description = "Returns one version with its terms. Requires `bosa_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The version"),
        ApiResponse(responseCode = "404", description = "No such version in the tenant"),
    )
    fun get(
        @PathVariable("bosa_product_version_id") versionId: UUID,
    ): BosaProductVersionResponse =
        versions
            .get(DepositCaller.tenant(), BosaPolicy, versionId)
            .toBosaResponse()

    /** Approves a version another person proposed. */
    @PostMapping("/{bosa_product_version_id}/approve")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_PRODUCT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve terms of a BOSA deposit product",
        description =
            "Approves a PENDING version, closing the approved one the day before it starts. The " +
                "terms are checked again. The proposer may not approve it, unless the tenant " +
                "switched the second person off. Requires `bosa_product.approve`.",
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
                    schema = Schema(implementation = BosaProductVersionResponse::class),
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
        @PathVariable("bosa_product_version_id") versionId: UUID,
    ): BosaProductVersionResponse =
        versions
            .approve(DepositCaller.tenant(), BosaPolicy, versionId)
            .toBosaResponse()

    /** Rejects a version another person proposed. */
    @PostMapping("/{bosa_product_version_id}/reject")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_PRODUCT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject terms of a BOSA deposit product",
        description =
            "Rejects a PENDING version with a reason of 1 to 500 characters. The proposer may " +
                "not reject it. Requires `bosa_product.approve`.",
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
                    schema = Schema(implementation = BosaProductVersionResponse::class),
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
        @PathVariable("bosa_product_version_id") versionId: UUID,
        @RequestBody @Valid request: DepositVersionReasonRequest,
    ): BosaProductVersionResponse =
        versions
            .reject(DepositCaller.tenant(), BosaPolicy, versionId, request.reason)
            .toBosaResponse()

    /** Withdraws a version the caller proposed. */
    @PostMapping("/{bosa_product_version_id}/withdraw")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw terms of a BOSA deposit product",
        description =
            "Withdraws a PENDING version. Only the proposer may. Requires " +
                "`bosa_product.propose`.",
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
                    schema = Schema(implementation = BosaProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "No such version in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
    )
    fun withdraw(
        @PathVariable("bosa_product_version_id") versionId: UUID,
    ): BosaProductVersionResponse =
        versions
            .withdraw(DepositCaller.tenant(), BosaPolicy, versionId)
            .toBosaResponse()
}
