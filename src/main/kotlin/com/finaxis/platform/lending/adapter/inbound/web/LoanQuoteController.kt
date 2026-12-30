package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.AMOUNT_PATTERN
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanQuoteResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.product.LoanQuoteQuery
import com.finaxis.platform.lending.application.product.LoanQuoteService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.constraints.Pattern
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * The loan calculator (#607). It carries no `@PreAuthorize`: the `@GatedRead` service method is
 * its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_PRODUCT_VERSIONS, version = ApiPaths.VERSION)
@Tag(
    name = "Loan calculator",
    description = "What a loan on the terms of a product would be (#607)",
)
@SecurityRequirement(name = "bearer-key")
class LoanQuoteController(
    private val quotes: LoanQuoteService,
) {
    /** Works a loan out. */
    @GetMapping("/{loan_product_version_id}/quote")
    @Operation(
        summary = "Work out a loan",
        description =
            "Returns the whole schedule of a loan under one version of the terms, whatever its " +
                "status: each instalment, the charges, what the member gets and what the loan " +
                "costs a year. Nothing is stored, and it doesn't say whether a member may have " +
                "the loan. Requires `loan_product.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The loan",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such version in the tenant",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The product has no such loan, or the amount is too small for it",
        ),
    )
    fun quote(
        @PathVariable("loan_product_version_id") id: UUID,
        @Parameter(description = "What the member asks for, before any charge.")
        @RequestParam
        @Pattern(regexp = AMOUNT_PATTERN) amount: String,
        @RequestParam instalments: Int,
        @Parameter(
            description = "The day of the payout, dd-MM-yyyy; the business date if left out.",
        )
        @RequestParam(name = "starts_on", required = false) startsOn: String?,
    ): LoanQuoteResponse =
        quotes
            .quote(
                LendingCaller.tenant(),
                LoanQuoteQuery(id, amount.toBigDecimal(), instalments, startsOn?.let(::dateOf)),
            ).toResponse()

    private fun dateOf(raw: String): LocalDate =
        try {
            LocalDate.parse(raw, ApiDateFormats.DATE)
        } catch (_: DateTimeParseException) {
            throw InvalidRequestException(
                "invalid_parameter",
                "The starts_on parameter is not a dd-MM-yyyy date.",
            )
        }
}
