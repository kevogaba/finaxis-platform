package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.CreateShareProductRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.ProposeShareProductVersionRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareProductResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareProductVersionResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.product.CreateShareProductCommand
import com.finaxis.platform.shares.application.product.ShareProductService
import com.finaxis.platform.shares.application.product.ShareProductVersionService
import com.finaxis.platform.shares.application.product.ShareTerms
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
 * The tenant's share products and the versions of each (#553, ADR 0064 S3, S11). The reads carry
 * no `@PreAuthorize`: the `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_PRODUCTS, version = ApiPaths.VERSION)
@Tag(name = "Share products", description = "Share products and their versioned terms (#553)")
@SecurityRequirement(name = "bearer-key")
@Validated
class ShareProductController(
    private val products: ShareProductService,
    private val versions: ShareProductVersionService,
) {
    /** Lists the tenant's products by code. */
    @GetMapping
    @Operation(
        summary = "List share products",
        description = "Lists the tenant's products by code. Requires `share_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share product page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ShareProductResponse> {
        val result = products.list(ShareCaller.tenant(), page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one product. */
    @GetMapping("/{share_product_id}")
    @Operation(
        summary = "Read a share product",
        description =
            "Returns one product; its terms are on its versions. Requires " +
                "`share_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The share product"),
        ApiResponse(responseCode = "404", description = "No product has this id in the tenant"),
    )
    fun get(
        @PathVariable("share_product_id") productId: UUID,
    ): ShareProductResponse = products.get(ShareCaller.tenant(), productId).toResponse()

    /** Creates a product, which has no terms until a version of them is approved. */
    @PostMapping
    @PreAuthorize("hasAuthority('${SharePermissions.PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Create a share product",
        description =
            "Creates a product in the tenant's functional currency. It can be used only while an " +
                "approved version of its terms is in force. Requires `share_product.propose`.",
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
            description = "Share product created",
            content = [Content(schema = Schema(implementation = ShareProductResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "The tenant already has a product of this code",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The code or the name is not admissible",
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateShareProductRequest,
    ): ResponseEntity<ShareProductResponse> {
        val product =
            products.create(
                CreateShareProductCommand(
                    actor = ShareCaller.tenant(),
                    code = checkNotNull(request.code),
                    name = checkNotNull(request.name),
                    shareClass = checkNotNull(request.shareClass),
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(product.toResponse())
    }

    /** Lists one product's versions, highest number first. */
    @GetMapping("/{share_product_id}/versions")
    @Operation(
        summary = "List a share product's versions",
        description =
            "Lists the versions of the product's terms by number, newest first. Requires " +
                "`share_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share product version page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(responseCode = "404", description = "No product has this id in the tenant"),
    )
    fun listVersions(
        @PathVariable("share_product_id") productId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ShareProductVersionResponse> {
        val result = versions.list(ShareCaller.tenant(), productId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Proposes a version of the product's terms, which waits as PENDING for a second person. */
    @PostMapping("/{share_product_id}/versions")
    @PreAuthorize("hasAuthority('${SharePermissions.PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose a share product version",
        description =
            "Proposes the whole terms, starting from the business date to one year after it and " +
                "after the approved version. One may be pending. Requires `share_product.propose`.",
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
            description = "Version proposed (PENDING)",
            content = [
                Content(
                    schema = Schema(implementation = ShareProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No product or mapping set has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A version is already pending, the tenant has no business date, no by-laws or " +
                    "pack version is in force, or the pack lacks a value the terms need",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The terms are outside the pack's bounds or below the by-laws' minimum, the " +
                    "mapping set lacks an account role, an amount does not fit the currency, or " +
                    "the start is not admissible",
        ),
    )
    fun propose(
        @PathVariable("share_product_id") productId: UUID,
        @RequestBody @Valid request: ProposeShareProductVersionRequest,
    ): ResponseEntity<ShareProductVersionResponse> {
        val version =
            versions.propose(
                ShareCaller.tenant(),
                productId,
                ShareTerms(
                    effectiveFrom = checkNotNull(request.effectiveFrom),
                    parValue = checkNotNull(request.parValue).toBigDecimal(),
                    minimumPaid = checkNotNull(request.minimumPaid).toBigDecimal(),
                    transferable = checkNotNull(request.transferable),
                    refundRule = checkNotNull(request.refundRule),
                    seizableOnDefault = checkNotNull(request.seizableOnDefault),
                    mappingSetId = checkNotNull(request.mappingSetId),
                    regulatorApprovalReference = request.regulatorApprovalReference,
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(version.toResponse())
    }
}
