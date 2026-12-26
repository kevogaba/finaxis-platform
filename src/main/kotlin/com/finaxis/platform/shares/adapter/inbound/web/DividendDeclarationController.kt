package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.DeclareDividendRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.DividendAllocationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.DividendDeclarationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.DividendDeclarationStateResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.DividendTotalsResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.SetDividendRatesRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.toRate
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toStateResponse
import com.finaxis.platform.shares.application.dividend.DividendDeclarationService
import com.finaxis.platform.shares.application.query.DividendQueryService
import com.finaxis.platform.shares.application.query.DividendTotalsQueryService
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendPayoutRoute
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Dividends on shares (#559, ADR 0064 S6, S21): a draft, its rates and what each account earns
 * before tax. The reads carry no `@PreAuthorize`: the `@GatedRead` service methods are their only
 * gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.DIVIDEND_DECLARATIONS, version = ApiPaths.VERSION)
@Tag(name = "Dividends", description = "Dividends paid on members' shares (#559)")
@SecurityRequirement(name = "bearer-key")
class DividendDeclarationController(
    private val reads: DividendQueryService,
    private val totals: DividendTotalsQueryService,
    private val dividends: DividendDeclarationService,
) {
    /** Lists dividends, newest first. */
    @GetMapping
    @Operation(
        summary = "List dividends",
        description = "Lists the tenant's dividends, newest first. Requires `dividend.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Dividend page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(required = false) status: DividendDeclarationStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DividendDeclarationResponse> {
        val result = reads.list(ShareCaller.tenant(), status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one dividend. */
    @GetMapping("/{dividend_declaration_id}")
    @Operation(
        summary = "Read a dividend",
        description =
            "Returns one dividend with its rates, its total and what it leaves of the money " +
                "set aside. While `computing` is true the figures are those of the run before. " +
                "Requires `dividend.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The dividend"),
        ApiResponse(responseCode = "404", description = "No dividend has this id in the tenant"),
    )
    fun get(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
    ): DividendDeclarationResponse = reads.get(ShareCaller.tenant(), declarationId).toResponse()

    /** Reads what a dividend comes to. */
    @GetMapping("/{dividend_declaration_id}/totals")
    @Operation(
        summary = "Read what a dividend comes to",
        description =
            "Returns the tax on a dividend and what its members receive, over the last finished " +
                "run. Before the approval they are worked out at the tax rate in force, so the " +
                "checker sees them first; once it is posted the answer adds what went to unpaid " +
                "shares, what each route paid and what the society still owes. " +
                "Requires `dividend.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The totals"),
        ApiResponse(responseCode = "404", description = "No dividend has this id in the tenant"),
    )
    fun totals(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
    ): DividendTotalsResponse = totals.get(ShareCaller.tenant(), declarationId).toResponse()

    /** Lists what each share account earns. */
    @GetMapping("/{dividend_declaration_id}/allocations")
    @Operation(
        summary = "List what each account earns",
        description =
            "Lists the accounts that earn under the last finished run, by account number, before " +
                "tax. Empty before the first run. With `payout_route`, only those paid out that " +
                "way: `PAYABLE` lists what the society still owes its members of a posted " +
                "dividend, whatever their `payout_route` says. Requires `dividend.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Allocation page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(responseCode = "404", description = "No dividend has this id in the tenant"),
    )
    fun allocations(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
        @RequestParam("payout_route", required = false) payoutRoute: DividendPayoutRoute?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DividendAllocationResponse> {
        val result = reads.allocations(ShareCaller.tenant(), declarationId, payoutRoute, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Declares a dividend and has it computed. */
    @PostMapping
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Declare a dividend",
        description =
            "Drafts the dividend of a posted appropriation at one rate for each product, under " +
                "the by-laws' `dividend_basis` and `dividend_eligibility`, and computes it in " +
                "the background. Requires `dividend.prepare`.",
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
            description = "Dividend drafted; its figures follow",
            content = [
                Content(
                    schema = Schema(implementation = DividendDeclarationStateResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The appropriation set nothing aside or already has a dividend, " +
                    "no by-laws or pack version is in force, one of them lacks a " +
                    "value the dividend needs or does not allow the basis, or the year is not " +
                    "wholly in the system",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The rates are not admissible or name an unknown product",
        ),
    )
    fun declare(
        @RequestBody @Valid request: DeclareDividendRequest,
    ): ResponseEntity<DividendDeclarationStateResponse> {
        val draft =
            dividends.declare(
                ShareCaller.tenant(),
                checkNotNull(request.appropriationId),
                checkNotNull(request.rates).map { it.toRate() },
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(draft.toStateResponse())
    }

    /** Sets the rates of a draft and has it computed again. */
    @PutMapping("/{dividend_declaration_id}/rates")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Set the rates of a dividend",
        description =
            "Replaces the rates of a draft and computes it again. Requires `dividend.prepare`.",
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
        ApiResponse(responseCode = "200", description = "Rates set; the figures follow"),
        ApiResponse(responseCode = "404", description = "No dividend has this id in the tenant"),
        ApiResponse(
            responseCode = "409",
            description =
                "The dividend is not a draft, no by-laws or pack version is in force, one of " +
                    "them lacks a value the dividend needs or does not allow the basis, or the " +
                    "year is not wholly in the system",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The rates are not admissible or name an unknown product",
        ),
    )
    fun setRates(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
        @RequestBody @Valid request: SetDividendRatesRequest,
    ): DividendDeclarationStateResponse =
        dividends
            .setRates(
                ShareCaller.tenant(),
                declarationId,
                checkNotNull(request.rates).map { it.toRate() },
            ).toStateResponse()

    /** Computes a draft again. */
    @PostMapping("/{dividend_declaration_id}/compute")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Compute a dividend again",
        description =
            "Works a draft out again on the shares as they stand and the by-laws in force now. " +
                "Requires `dividend.prepare`.",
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
        ApiResponse(responseCode = "200", description = "Asked for; the figures follow"),
        ApiResponse(responseCode = "404", description = "No dividend has this id in the tenant"),
        ApiResponse(
            responseCode = "409",
            description =
                "The dividend is not a draft, no by-laws or pack version is in force, one of " +
                    "them lacks a value the dividend needs or does not allow the basis, or the " +
                    "year is not wholly in the system",
        ),
    )
    fun compute(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
    ): DividendDeclarationStateResponse =
        dividends.recompute(ShareCaller.tenant(), declarationId).toStateResponse()

    /** Cancels a draft. */
    @PostMapping("/{dividend_declaration_id}/cancel")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Cancel a dividend",
        description =
            "Gives a draft up, which frees its appropriation for another dividend or a " +
                "reversal. Requires `dividend.prepare`.",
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
        ApiResponse(responseCode = "200", description = "Dividend cancelled"),
        ApiResponse(responseCode = "404", description = "No dividend has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The dividend is not a draft"),
    )
    fun cancel(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
    ): DividendDeclarationStateResponse =
        dividends.cancel(ShareCaller.tenant(), declarationId).toStateResponse()
}
