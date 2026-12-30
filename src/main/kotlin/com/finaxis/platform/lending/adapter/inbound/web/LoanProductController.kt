package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.CreateLoanProductRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanProductCreatedResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanProductResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanProductVersionResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanTermsDto
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toCreated
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.product.LoanProductService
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
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The loan products and the versions of each (#605, ADR 0069 N1). The reads carry no
 * `@PreAuthorize`: the `@GatedRead` service method is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_PRODUCTS, version = ApiPaths.VERSION)
@Tag(
    name = "Loan products",
    description = "What the society lends, and on what terms (#605)",
)
@SecurityRequirement(name = "bearer-key")
class LoanProductController(
    private val products: LoanProductService,
    private val versions: LoanProductVersionService,
) {
    /** Lists them. */
    @GetMapping
    @Operation(
        summary = "List loan products",
        description =
            "Lists the loan products by code, each with the version of its terms in force on " +
                "the business date and the one that waits for a decision. Requires " +
                "`loan_product.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description =
                "A page",
        ),
        ApiResponse(
            responseCode = "400",
            description =
                "The page or the size is not admissible",
        ),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanProductResponse> {
        val result = products.list(LendingCaller.tenant(), page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one. */
    @GetMapping("/{loan_product_id}")
    @Operation(
        summary = "Read a loan product",
        description =
            "Returns one loan product. Requires `loan_product.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description =
                "The loan product",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such loan product in the tenant",
        ),
    )
    fun get(
        @PathVariable("loan_product_id") id: UUID,
    ): LoanProductResponse = products.get(LendingCaller.tenant(), id).toResponse()

    /** Creates one, without terms. */
    @PostMapping
    @PreAuthorize("hasAuthority('${LendingPermissions.PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Create a loan product",
        description =
            "Creates a loan product in the functional currency. Its code, name and currency " +
                "never change, and nothing can be lent under it until a version of its terms is " +
                "approved. Requires `loan_product.propose`.",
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
            description =
                "Created",
            content = [
                Content(
                    schema = Schema(implementation = LoanProductCreatedResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "Another product has the code",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The code or the name is not admissible",
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateLoanProductRequest,
    ): ResponseEntity<LoanProductCreatedResponse> {
        val created = products.create(LendingCaller.tenant(), request.toCommand())
        return ResponseEntity.status(HttpStatus.CREATED).body(created.toCreated())
    }

    /** Lists the versions of one. */
    @GetMapping("/{loan_product_id}/versions")
    @Operation(
        summary = "List the versions of a loan product",
        description =
            "Lists the versions of the terms, the newest first. Requires `loan_product.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description =
                "A page",
        ),
        ApiResponse(
            responseCode = "400",
            description =
                "The page or the size is not admissible",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such loan product in the tenant",
        ),
    )
    fun versions(
        @PathVariable("loan_product_id") id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanProductVersionResponse> {
        val result = versions.list(LendingCaller.tenant(), id, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Proposes the next version of its terms. */
    @PostMapping("/{loan_product_id}/versions")
    @PreAuthorize("hasAuthority('${LendingPermissions.PRODUCT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose terms of a loan product",
        description =
            "Proposes a whole version of the terms, starting from the business date to one " +
                "year after it and after the approved version. The terms are held to the law of " +
                "the market, the by-laws, an approval policy in force and an approved mapping " +
                "set. One version of a product may be pending. Requires `loan_product.propose`.",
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
            description =
                "Proposed (PENDING)",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such loan product in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A version is already pending, the tenant has no business date, by-laws " +
                    "or pack version in force or does not take receipts yet, or the pack does " +
                    "not say what the law asks",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A term, the start, the policy or the mapping set is not admissible; the " +
                    "violation names the term",
        ),
    )
    fun propose(
        @PathVariable("loan_product_id") id: UUID,
        @RequestBody @Valid request: LoanTermsDto,
    ): ResponseEntity<LendingChangeResponse> {
        val proposed = versions.propose(LendingCaller.tenant(), id, request.toTerms())
        return ResponseEntity.status(HttpStatus.CREATED).body(proposed.toChange())
    }
}
