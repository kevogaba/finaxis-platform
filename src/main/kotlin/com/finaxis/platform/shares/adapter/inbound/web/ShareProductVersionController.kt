package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareProductVersionResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareVersionReasonRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.product.ShareProductVersionService
import com.finaxis.platform.shares.domain.SharePermissions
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
 * One version of a share product's terms and its decision (#553, ADR 0064 S11). The read carries
 * no `@PreAuthorize`: the `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_PRODUCT_VERSIONS, version = ApiPaths.VERSION)
@Tag(name = "Share products", description = "Share products and their versioned terms (#553)")
@SecurityRequirement(name = "bearer-key")
@Validated
class ShareProductVersionController(
    private val versions: ShareProductVersionService,
) {
    /** Reads one version of any status. */
    @GetMapping("/{share_product_version_id}")
    @Operation(
        summary = "Read a share product version",
        description = "Returns one version with its terms. Requires `share_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The version"),
        ApiResponse(responseCode = "404", description = "No version has this id in the tenant"),
    )
    fun get(
        @PathVariable("share_product_version_id") versionId: UUID,
    ): ShareProductVersionResponse = versions.get(ShareCaller.tenant(), versionId).toResponse()

    /** Approves a version another person proposed. */
    @PostMapping("/{share_product_version_id}/approve")
    @PreAuthorize("hasAuthority('${SharePermissions.PRODUCT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a share product version",
        description =
            "Approves a PENDING version, closing the approved one the day before it starts. The " +
                "terms are checked again. The proposer may not approve it. Requires " +
                "`share_product.approve`.",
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
                    schema = Schema(implementation = ShareProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "No version has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description =
                "The start has passed or is not after the approved version, or the terms are no " +
                    "longer inside the pack's bounds, the by-laws' minimum or the mapping set",
        ),
    )
    fun approve(
        @PathVariable("share_product_version_id") versionId: UUID,
    ): ShareProductVersionResponse = versions.approve(ShareCaller.tenant(), versionId).toResponse()

    /** Rejects a version another person proposed. */
    @PostMapping("/{share_product_version_id}/reject")
    @PreAuthorize("hasAuthority('${SharePermissions.PRODUCT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a share product version",
        description =
            "Rejects a PENDING version with a reason of 1 to 500 characters. The proposer may " +
                "not reject it. Requires `share_product.approve`.",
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
                    schema = Schema(implementation = ShareProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "No version has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("share_product_version_id") versionId: UUID,
        @RequestBody @Valid request: ShareVersionReasonRequest,
    ): ShareProductVersionResponse =
        versions.reject(ShareCaller.tenant(), versionId, request.reason).toResponse()

    /** Withdraws a version the caller proposed. */
    @PostMapping("/{share_product_version_id}/withdraw")
    @PreAuthorize("hasAuthority('${SharePermissions.PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a share product version",
        description =
            "Withdraws a PENDING version. Only the proposer may. Requires " +
                "`share_product.propose`.",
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
                    schema = Schema(implementation = ShareProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "No version has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
    )
    fun withdraw(
        @PathVariable("share_product_version_id") versionId: UUID,
    ): ShareProductVersionResponse = versions.withdraw(ShareCaller.tenant(), versionId).toResponse()
}
