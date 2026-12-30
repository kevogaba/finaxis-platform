package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.BosaProductVersionResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.CreateBosaProductRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositProductResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.ProposeBosaProductVersionRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toBosaResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.product.CreateDepositProductCommand
import com.finaxis.platform.deposits.application.product.DepositProductService
import com.finaxis.platform.deposits.application.product.DepositProductVersionService
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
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
 * The tenant's products of non-withdrawable member deposits (BOSA) and the versions of
 * each (#587, ADR 0068 D4). The reads carry no `@PreAuthorize`: the `@GatedRead` service methods
 * are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BOSA_PRODUCTS, version = ApiPaths.VERSION)
@Tag(
    name = "BOSA deposit products",
    description = "Products of non-withdrawable member deposits, and their terms (#587)",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class BosaProductController(
    private val products: DepositProductService,
    private val versions: DepositProductVersionService,
) {
    /** Lists the products by code. */
    @GetMapping
    @Operation(
        summary = "List BOSA deposit products",
        description = "Lists the products by code. Requires `bosa_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Product page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositProductResponse> {
        val result = products.list(DepositCaller.tenant(), BosaPolicy, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one product. */
    @GetMapping("/{bosa_product_id}")
    @Operation(
        summary = "Read a BOSA deposit product",
        description =
            "Returns one product; its terms are on its versions. Requires `bosa_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The product"),
        ApiResponse(responseCode = "404", description = "No such product in the tenant"),
    )
    fun get(
        @PathVariable("bosa_product_id") productId: UUID,
    ): DepositProductResponse =
        products.get(DepositCaller.tenant(), BosaPolicy, productId).toResponse()

    /** Creates a product, which has no terms until a version of them is approved. */
    @PostMapping
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Create a BOSA deposit product",
        description =
            "Creates a product in the tenant's functional currency. It can be used only while an " +
                "approved version of its terms is in force. Requires `bosa_product.propose`.",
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
            description = "Product created",
            content = [Content(schema = Schema(implementation = DepositProductResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "The tenant already has a deposit or savings product of this code",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The code, the name or the type is not admissible",
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateBosaProductRequest,
    ): ResponseEntity<DepositProductResponse> {
        val product =
            products.create(
                DepositCaller.tenant(),
                BosaPolicy,
                CreateDepositProductCommand(
                    code = checkNotNull(request.code),
                    name = checkNotNull(request.name),
                    type = DepositProductType.MEMBER_DEPOSIT,
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(product.toResponse())
    }

    /** Lists one product's versions, highest number first. */
    @GetMapping("/{bosa_product_id}/versions")
    @Operation(
        summary = "List the versions of a BOSA deposit product",
        description =
            "Lists the versions of the product's terms by number, newest first. Requires " +
                "`bosa_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Version page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(responseCode = "404", description = "No such product in the tenant"),
    )
    fun listVersions(
        @PathVariable("bosa_product_id") productId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<BosaProductVersionResponse> {
        val result =
            versions.list(DepositCaller.tenant(), BosaPolicy, productId, page, size)
        return apiPageOf(
            items = result.items.map { it.toBosaResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Proposes a version of the product's terms, which waits as PENDING for a second person. */
    @PostMapping("/{bosa_product_id}/versions")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose terms for a BOSA deposit product",
        description =
            "Proposes the whole terms, starting from the business date to one year after it and " +
                "after the approved version. One may be pending. Requires `bosa_product.propose`.",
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
                    schema = Schema(implementation = BosaProductVersionResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such product or mapping set in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A version is already pending, the tenant has no business date, does not take " +
                    "payments through receipts yet or has no pack version in force, or the pack " +
                    "does not say which product types are allowed",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The pack does not allow the product's type, the terms do not fit it, the " +
                    "mapping set lacks an account role or the control account, or the start is " +
                    "not admissible",
        ),
    )
    fun propose(
        @PathVariable("bosa_product_id") productId: UUID,
        @RequestBody @Valid request: ProposeBosaProductVersionRequest,
    ): ResponseEntity<BosaProductVersionResponse> {
        val version =
            versions.propose(
                DepositCaller.tenant(),
                BosaPolicy,
                productId,
                request.toTerms(),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(version.toBosaResponse())
    }
}
