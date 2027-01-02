package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanPayoutOutlookResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanPayoutResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.PayOutLoanRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.applications.AcceptLoanCommand
import com.finaxis.platform.lending.application.applications.LoanAcceptanceService
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.applications.LoanFile
import com.finaxis.platform.lending.application.payout.LoanPayoutService
import com.finaxis.platform.lending.application.query.LoanPayoutOutlookQueryService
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
import jakarta.validation.constraints.Min
import org.springframework.http.HttpEntity
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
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
import java.math.BigDecimal
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

/** A loan from the offer to the member's money (#610, ADR 0069 N4, N8, N13). */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_APPLICATIONS, version = ApiPaths.VERSION)
@Tag(name = "Loan payouts", description = "Accepted offers and what is paid out (#610)")
@SecurityRequirement(name = "bearer-key")
@Validated
class LoanPayoutController(
    private val acceptances: LoanAcceptanceService,
    private val payouts: LoanPayoutService,
    private val outlooks: LoanPayoutOutlookQueryService,
) {
    /** Accepts the offer. The body is the signed agreement's bytes. */
    @PostMapping("/{loan_application_id}/acceptance")
    @PreAuthorize("hasAuthority('${LendingPermissions.APPLICATION_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Record that a loan offer was accepted",
        description =
            "The body is the agreement the member signed (not multipart): a JPEG, PNG or PDF " +
                "of at most 5 MiB, named by `Content-Type`. An individual signs alone; for " +
                "any other member, name as many of its signatories as its rule asks for. The " +
                "member's standing is checked again. Requires `loan_application.capture` at " +
                "its branch.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
        requestBody =
            OpenApiRequestBody(
                required = true,
                content = [
                    Content(
                        mediaType = MediaType.IMAGE_JPEG_VALUE,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                    Content(
                        mediaType = MediaType.IMAGE_PNG_VALUE,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                    Content(
                        mediaType = MediaType.APPLICATION_PDF_VALUE,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                ],
            ),
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Accepted; it can be paid out"),
        ApiResponse(
            responseCode = "404",
            description = "No such application; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "No offer waits or it expired, `row_version` is stale, or the member may take " +
                    "no loan",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The file is empty or not what it says, or the wrong people or too few signed",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun accept(
        @PathVariable("loan_application_id") id: UUID,
        @RequestParam("row_version") @Min(0) rowVersion: Long,
        @Parameter(description = "A signatory who signed; repeat it for each one.")
        @RequestParam("signed_by", required = false) signedBy: Set<UUID>?,
        agreement: HttpEntity<ByteArray>,
    ): LendingChangeResponse =
        acceptances
            .accept(
                LendingCaller.tenant(),
                AcceptLoanCommand(
                    LoanApplicationTarget(id, rowVersion),
                    LoanFile(
                        // No body is an empty file, which the store refuses.
                        agreement.body ?: ByteArray(0),
                        mediaTypeOf(agreement.headers.contentType),
                    ),
                    signedBy.orEmpty(),
                ),
            ).toChange()

    /** What a payout would come to; it stores nothing. */
    @GetMapping("/{loan_application_id}/payout-outlook")
    @Operation(
        summary = "See what paying out a loan would come to",
        description =
            "The charges, the earlier loan it pays off, what the member gets and the " +
                "instalments after it, if it were paid out today, and whether you may be the " +
                "one who pays it out. It refuses what the payout would refuse, and stores " +
                "nothing. Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What it would come to"),
        ApiResponse(
            responseCode = "404",
            description = "No such application; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description = "It is not accepted, or a payout would be refused today",
        ),
        ApiResponse(responseCode = "422", description = "The amount is not admissible"),
    )
    fun payoutOutlook(
        @PathVariable("loan_application_id") id: UUID,
        @Parameter(description = "The part to pay out; all that is left when omitted.")
        @RequestParam(required = false) amount: BigDecimal?,
    ): LoanPayoutOutlookResponse = outlooks.of(LendingCaller.tenant(), id, amount).toResponse()

    /** Pays the loan out. */
    @PostMapping("/{loan_application_id}/payouts")
    @PreAuthorize("hasAuthority('${LendingPermissions.LOAN_DISBURSE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Pay out a loan",
        description =
            "Opens the loan and its schedule, posts it with the product's charges, which " +
                "nobody can change here, and sends the rest to the member: into their savings " +
                "at once, or by a payout batch. A product that allows it is paid out in parts, " +
                "one call each. A payout that fails is taken off the loan with its charges. " +
                "Whoever approved the loan last, and anybody with an interest in it, may not " +
                "pay it out; no setting changes that. Requires `loan.disburse` at its branch, " +
                "with that branch selected.",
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
            description = "Paid out",
            content = [Content(schema = Schema(implementation = LoanPayoutResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such application; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "It is not accepted, `row_version` is stale, the member may take no loan, a " +
                    "legal limit is reached, an instalment is overdue, nothing is left to pay " +
                    "out, or the member has no savings account that takes it",
        ),
        ApiResponse(responseCode = "422", description = "The amount is not admissible"),
    )
    fun payOut(
        @PathVariable("loan_application_id") id: UUID,
        @RequestBody @Valid request: PayOutLoanRequest,
    ): ResponseEntity<LoanPayoutResponse> =
        payouts
            .payOut(LendingCaller.tenant(), request.toCommand(id))
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toResponse()) }
}
