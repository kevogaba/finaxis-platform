package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DeclareInterimInterestRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DeclareYearInterestRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.InterestAllocationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.InterestDeclarationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.InterestDeclarationStateResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.InterestTotalsResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toStateResponse
import com.finaxis.platform.deposits.application.declaration.DeclarationFilter
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationQueryService
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationService
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DeclarationKind
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Declares the interest on non-withdrawable deposits and reads it (#593, ADR 0068 N6). Every act
 * and read is checked tenant-wide; the reads carry no `@PreAuthorize`, because the `@GatedRead`
 * service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BOSA_INTEREST_DECLARATIONS, version = ApiPaths.VERSION)
@Tag(name = "BOSA interest", description = "The yearly interest on member deposits (#593)")
@SecurityRequirement(name = "bearer-key")
class BosaInterestDeclarationController(
    private val declarations: InterestDeclarationService,
    private val reads: InterestDeclarationQueryService,
) {
    /** Declares the rate of one year for one product. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_INTEREST_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Declare the interest of a year",
        description =
            "Declares the rate one BOSA deposit product earned in a fiscal year that has " +
                "ended, and works out what each account gets in the background: the draft " +
                "becomes `PENDING` once that is done. The by-laws in force at the end of the " +
                "year say whether it is worked out on the closing balance or on the average of " +
                "the month ends, and whether the year bears it or an appropriation of the " +
                "surplus does. Requires `bosa_interest.prepare`.",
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
        ApiResponse(responseCode = "201", description = "Interest declared"),
        ApiResponse(
            responseCode = "409",
            description =
                "The year already has interest declared on this product, has not ended, or " +
                    "its books are closed",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The product, rate, year or appropriation cannot be used",
        ),
    )
    fun declareYear(
        @RequestBody @Valid request: DeclareYearInterestRequest,
    ): InterestDeclarationStateResponse =
        declarations
            .declareYear(DepositCaller.tenant(), BosaPolicy, request.toCommand())
            .toStateResponse()

    /** Declares the rate for members who leave. */
    @PostMapping("/interim")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_INTEREST_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Declare an interim interest rate",
        description =
            "Declares the rate a member who leaves gets for the time no yearly rate is " +
                "declared for yet. It posts nothing: an exit uses the latest approved rate in " +
                "force. Requires `bosa_interest.prepare`.",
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
        ApiResponse(responseCode = "201", description = "Interim rate declared"),
        ApiResponse(
            responseCode = "409",
            description =
                "An interim rate of this product already waits for a decision, or its terms " +
                    "are not in force",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The product, the rate or its start cannot be used",
        ),
    )
    fun declareInterim(
        @RequestBody @Valid request: DeclareInterimInterestRequest,
    ): InterestDeclarationStateResponse =
        declarations
            .declareInterim(DepositCaller.tenant(), BosaPolicy, request.toCommand())
            .toStateResponse()

    /** Lists the declarations, newest first. */
    @GetMapping
    @Operation(
        summary = "List declared BOSA interest",
        description =
            "Lists the declarations, newest first. Requires `bosa_deposit.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Declaration page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam("bosa_product_id", required = false) productId: UUID?,
        @RequestParam(required = false) kind: DeclarationKind?,
        @RequestParam(required = false) status: DeclarationStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<InterestDeclarationResponse> {
        val result =
            reads.list(
                DepositCaller.tenant(),
                BosaPolicy,
                DeclarationFilter(productId, kind, status),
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

    /** Reads one declaration. */
    @GetMapping("/{interest_declaration_id}")
    @Operation(
        summary = "Read declared BOSA interest",
        description =
            "Returns one declaration, its decision and its reversal. Requires " +
                "`bosa_deposit.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The declaration"),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
    )
    fun get(
        @PathVariable("interest_declaration_id") declarationId: UUID,
    ): InterestDeclarationResponse =
        reads.get(DepositCaller.tenant(), BosaPolicy, declarationId).toResponse()

    /** Adds a declaration up. */
    @GetMapping("/{interest_declaration_id}/totals")
    @Operation(
        summary = "Read what declared BOSA interest comes to",
        description =
            "What an approver reads first: the accounts, their interest before tax, what was " +
                "withheld and paid so far, what is still owed, and the tax and what members get " +
                "of all of it at today's rate. Requires `bosa_deposit.view` " +
                "tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The totals"),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
    )
    fun totals(
        @PathVariable("interest_declaration_id") declarationId: UUID,
    ): InterestTotalsResponse =
        reads.totals(DepositCaller.tenant(), BosaPolicy, declarationId).let {
            it.content.toResponse(it.declaration)
        }

    /** Lists what each account gets. */
    @GetMapping("/{interest_declaration_id}/allocations")
    @Operation(
        summary = "List what the accounts get",
        description =
            "Lists the shares of a declaration by account number; `owed=true` lists only " +
                "what is posted and not paid. Requires `bosa_deposit.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
    )
    fun allocations(
        @PathVariable("interest_declaration_id") declarationId: UUID,
        @RequestParam(defaultValue = "false") owed: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<InterestAllocationResponse> {
        val view =
            reads.allocations(
                DepositCaller.tenant(),
                BosaPolicy,
                declarationId,
                owed,
                page,
                size,
            )
        return apiPageOf(
            items =
                view.content.items.map {
                    it.toResponse(view.declaration.product.currencyCode)
                },
            number = page,
            size = size,
            totalItems = view.content.totalItems,
        )
    }
}
