package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.AMOUNT_PATTERN
import com.finaxis.platform.lending.adapter.inbound.web.dto.DecideLoanRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanAppraisalResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanOfferResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanSecurityResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.applications.LoanDecisionService
import com.finaxis.platform.lending.application.query.LoanReviewQueryService
import com.finaxis.platform.lending.application.query.LoanSecurityQueryService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.Pattern
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The appraisal, the decisions and the offer of a loan application (#608, ADR 0069 N2 to N5). No
 * route carries a `@PreAuthorize`: the permission of a decision depends on the stage that is open,
 * and the reads are target-aware, so the services are the only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_APPLICATIONS, version = ApiPaths.VERSION)
@Tag(
    name = "Loan decisions",
    description = "The appraisal, who decides, and the offer that follows (#608)",
)
@SecurityRequirement(name = "bearer-key")
class LoanReviewController(
    private val decisions: LoanDecisionService,
    private val reviews: LoanReviewQueryService,
    private val security: LoanSecurityQueryService,
) {
    /** Decides at the open stage. */
    @PostMapping("/{loan_application_id}/decisions")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Decide on a loan application",
        description =
            "Records what you say at the stage that is open and moves the application on: to " +
                "its next stage, back to a draft, to its end, or to the offer. Requires " +
                "`loan.view` and the permission of the stage: `loan.appraise`, " +
                "`loan.recommend`, `loan.approve`, `loan.committee_approve` or " +
                "`loan.board_approve`, across the tenant or at the branch as the approval " +
                "policy says. Nobody decides twice, or on an application they captured, " +
                "submitted or have an interest in; no setting changes that.",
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
            description = "Recorded; `status` says where the application stands",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such application; answered only to a tenant-wide holder. Any other caller " +
                    "gets the 403 for an unknown or invisible one.",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "No stage is open, `row_version` is stale, the member may take no loan, the " +
                    "appraisal fails a rule nobody may approve against, no core capital " +
                    "figure applies, or the security to confirm is not there",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The decision does not fit the stage; `field` names what is wrong",
        ),
    )
    fun decide(
        @PathVariable("loan_application_id") id: UUID,
        @RequestBody @Valid request: DecideLoanRequest,
    ): LendingChangeResponse =
        decisions.decide(LendingCaller.tenant(), request.toCommand(id)).toChange()

    /** Reads the appraisal. */
    @GetMapping("/{loan_application_id}/appraisal")
    @Operation(
        summary = "Read a loan appraisal",
        description =
            "Returns the appraisal on record. Before there is one, or for another `amount`, it " +
                "works out what an appraisal would say today and stores nothing. Requires " +
                "`loan.view` and `loan_finances.view` at the application's branch. Each " +
                "reading is recorded in the audit log.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The appraisal",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such application; answered only to a tenant-wide holder. Any other caller " +
                    "gets the 403 for an unknown or invisible one.",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The application ended without one, or no core capital figure applies",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The product has no such loan",
        ),
    )
    fun appraisal(
        @PathVariable("loan_application_id") id: UUID,
        @Parameter(description = "Another amount to appraise, before any charge.")
        @RequestParam(required = false)
        @Pattern(regexp = AMOUNT_PATTERN) amount: String?,
    ): LoanAppraisalResponse =
        reviews.appraisal(LendingCaller.tenant(), id, amount?.toBigDecimal()).toResponse()

    /** Reads the security. */
    @GetMapping("/{loan_application_id}/security")
    @Operation(
        summary = "Read the security of a loan application",
        description =
            "Says for each kind of security the product asks for whether it is there today, and " +
                "why not. Deposits are pledged when the offer is accepted. Requires `loan.view`, " +
                "target-aware.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Where the security stands",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such application; answered only to a tenant-wide holder. Any other caller " +
                    "gets the 403 for an unknown or invisible one.",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The application ended or the loan is paid out",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The product has no such loan",
        ),
    )
    fun security(
        @PathVariable("loan_application_id") id: UUID,
    ): LoanSecurityResponse = security.findings(LendingCaller.tenant(), id).toResponse()

    /** Reads the offer. */
    @GetMapping("/{loan_application_id}/offer")
    @Operation(
        summary = "Read a loan offer",
        description =
            "Returns the offer exactly as it was made: the amounts, the terms, the charges and " +
                "the schedule. Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The offer",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "The application has no offer. No such application is answered only to a " +
                    "tenant-wide holder; any other caller gets the 403.",
        ),
    )
    fun offer(
        @PathVariable("loan_application_id") id: UUID,
    ): LoanOfferResponse {
        val (application, offer) = reviews.offer(LendingCaller.tenant(), id)
        return offer.toResponse(checkNotNull(application.offer))
    }
}
