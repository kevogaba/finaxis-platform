package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.AmendLoanApplicationRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.ApplicantFinancesResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanApplicationDetailResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanApplicationResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanApplicationVersionRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.StartLoanApplicationRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.WithdrawLoanApplicationRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.applications.LoanApplicationFilter
import com.finaxis.platform.lending.application.applications.LoanApplicationService
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.applications.LoanSubmissionService
import com.finaxis.platform.lending.application.query.LoanApplicationCriteria
import com.finaxis.platform.lending.application.query.LoanApplicationListQueryService
import com.finaxis.platform.lending.application.query.LoanApplicationQueryService
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.RouteStageType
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
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Applications for a loan (#608, ADR 0069 N4). The reads carry no `@PreAuthorize`: the
 * target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_APPLICATIONS, version = ApiPaths.VERSION)
@Tag(name = "Loan applications", description = "What members ask for and who decides (#608)")
@SecurityRequirement(name = "bearer-key")
@Validated
class LoanApplicationController(
    private val applications: LoanApplicationService,
    private val submissions: LoanSubmissionService,
    private val queries: LoanApplicationQueryService,
    private val lists: LoanApplicationListQueryService,
) {
    /** Lists them. */
    @GetMapping
    @Operation(
        summary = "List loan applications",
        description =
            "Lists the applications of the branches you may see, newest first. `overdue` keeps " +
                "those still undecided after the day the law gives. `waiting_for_me` keeps those " +
                "at a stage you may decide at, in which you had no part and have no interest, " +
                "the most urgent first; your own limit is looked at when you decide. Requires " +
                "`loan.view`, target-aware.",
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
                "A filter, the page or the size is not admissible",
        ),
    )
    @Suppress("LongParameterList") // One query parameter each.
    fun list(
        @RequestParam(required = false) status: LoanApplicationStatus?,
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @Parameter(description = "Only those that wait for a decision at such a stage.")
        @RequestParam("open_stage", required = false) openStage: RouteStageType?,
        @RequestParam(defaultValue = "false") overdue: Boolean,
        @Parameter(description = "Only those that you may still decide on.")
        @RequestParam("waiting_for_me", defaultValue = "false") waitingForMe: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanApplicationResponse> {
        val result =
            lists.list(
                LendingCaller.tenant(),
                LoanApplicationCriteria(
                    LoanApplicationFilter(status, memberId, branchId, openStage = openStage),
                    overdue,
                    waitingForMe,
                ),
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

    /** Reads one. */
    @GetMapping("/{loan_application_id}")
    @Operation(
        summary = "Read a loan application",
        description =
            "Returns an application of any status with the stages of its route. Requires " +
                "`loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description =
                "The application",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such application; answered only to a tenant-wide holder. Any other caller " +
                    "gets the 403 for an unknown or invisible one.",
        ),
    )
    fun get(
        @PathVariable("loan_application_id") id: UUID,
    ): LoanApplicationDetailResponse = queries.get(LendingCaller.tenant(), id).toResponse()

    /** Reads what the applicant said of their money. */
    @GetMapping("/{loan_application_id}/finances")
    @Operation(
        summary = "Read an applicant's finances",
        description =
            "Returns what the applicant said they earn, spend, own and owe. Requires " +
                "`loan.view` and `loan_finances.view` at the application's branch, or that you " +
                "wrote the draft down. Each reading is recorded in the audit log.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description =
                "The finances",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such application; answered only to a tenant-wide holder. Any other caller " +
                    "gets the 403 for an unknown or invisible one.",
        ),
    )
    fun finances(
        @PathVariable("loan_application_id") id: UUID,
    ): ApplicantFinancesResponse {
        val (application, finances) = queries.finances(LendingCaller.tenant(), id)
        return finances.toResponse(application.currencyCode)
    }

    /** Writes one down. */
    @PostMapping
    @PreAuthorize("hasAuthority('${LendingPermissions.APPLICATION_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Start a loan application",
        description =
            "Writes a draft down for an admitted member, under the terms of the product in " +
                "force today. It need not be complete. With a `kind` other than NEW it is about " +
                "a running loan of the member: a TOP_UP (of the same product) or REFINANCE is a " +
                "new loan with a number of its own that pays that one off, and a RESCHEDULE or " +
                "RESTRUCTURE gives that one another schedule under its own terms. Requires " +
                "`loan_application.capture` at the member's home branch, or at the branch of " +
                "the loan it is about.",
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
                "Started (DRAFT)",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such member; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "No terms of the product are in force, they allow no top-up, the loan runs no " +
                    "more, or another application about it is open",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "Something it says cannot be right, the tenant has no such product, or the " +
                    "member has no such loan",
        ),
    )
    fun start(
        @RequestBody @Valid request: StartLoanApplicationRequest,
    ): ResponseEntity<LendingChangeResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(
                applications.start(LendingCaller.tenant(), request.toCommand()).toChange(),
            )

    /** Changes a draft. */
    @PutMapping("/{loan_application_id}")
    @PreAuthorize("hasAuthority('${LendingPermissions.APPLICATION_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Change a loan application",
        description =
            "Replaces everything a draft says; `finances` left out stay as they are. Only the " +
                "person who wrote it down may change it. Requires `loan_application.capture` " +
                "at its branch.",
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
            description =
                "Changed",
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
                "It is no draft, or `row_version` is stale",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "Something it says cannot be right",
        ),
    )
    fun amend(
        @PathVariable("loan_application_id") id: UUID,
        @RequestBody @Valid request: AmendLoanApplicationRequest,
    ): LendingChangeResponse =
        applications.amend(LendingCaller.tenant(), request.toCommand(id)).toChange()

    /** Hands one in. */
    @PostMapping("/{loan_application_id}/submit")
    @PreAuthorize("hasAuthority('${LendingPermissions.APPLICATION_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Submit a loan application",
        description =
            "Checks that the draft says all it has to, fixes who has to look at it and opens " +
                "the first stage. It goes by the terms in force today. Requires " +
                "`loan_application.capture` at its branch.",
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
            description =
                "Submitted (IN_REVIEW)",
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
                "It is no draft, `row_version` is stale, the member may take no loan, or no " +
                    "terms or approval policy are in force",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "Something is missing or cannot be right; `field` names it",
        ),
    )
    fun submit(
        @PathVariable("loan_application_id") id: UUID,
        @RequestBody @Valid request: LoanApplicationVersionRequest,
    ): LendingChangeResponse =
        submissions
            .submit(
                LendingCaller.tenant(),
                LoanApplicationTarget(id, checkNotNull(request.rowVersion)),
            ).toChange()

    /** Takes one back. */
    @PostMapping("/{loan_application_id}/withdraw")
    @PreAuthorize("hasAuthority('${LendingPermissions.APPLICATION_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a loan application",
        description =
            "Ends a draft, an application that is not decided yet, an offer, or an accepted " +
                "loan of which nothing is paid out, because the applicant asks so. What was " +
                "pledged for it is free again. Requires a reason and `loan_application.capture` " +
                "at its branch.",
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
            description =
                "Withdrawn (WITHDRAWN)",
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
                "It is refused or ended, or `row_version` is stale",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The reason is missing or too long",
        ),
    )
    fun withdraw(
        @PathVariable("loan_application_id") id: UUID,
        @RequestBody @Valid request: WithdrawLoanApplicationRequest,
    ): LendingChangeResponse =
        applications
            .withdraw(
                LendingCaller.tenant(),
                LoanApplicationTarget(id, checkNotNull(request.rowVersion)),
                request.reason,
            ).toChange()
}
