package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.EndLoanInsiderRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingReasonRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanInsiderResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.ProposeLoanInsiderRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.insider.InsiderEndService
import com.finaxis.platform.lending.application.insider.InsiderFilter
import com.finaxis.platform.lending.application.insider.LoanInsiderService
import com.finaxis.platform.lending.domain.DecisionStatus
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
 * The insider register (#606, ADR 0069 N3). The reads carry no `@PreAuthorize`: the `@GatedRead`
 * service method is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_INSIDERS, version = ApiPaths.VERSION)
@Tag(
    name = "Insider register",
    description = "Members who lead the society, work for it or are related to those who do (#606)",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class LoanInsiderController(
    private val insiders: LoanInsiderService,
    private val ends: InsiderEndService,
) {
    /** Lists them. */
    @GetMapping
    @Operation(
        summary = "List the insider register",
        description = "Lists the entries, newest first. Requires `loan_insider.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "A page",
        ),
        ApiResponse(
            responseCode = "400",
            description = "A filter, the page or the size is not admissible",
        ),
    )
    fun list(
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam(required = false) status: DecisionStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanInsiderResponse> {
        val result =
            insiders.list(
                LendingCaller.tenant(),
                InsiderFilter(memberId, status),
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
    @GetMapping("/{loan_insider_id}")
    @Operation(
        summary = "Read a insider entry",
        description =
            "Returns one insider entry of any status. Requires `loan_insider.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The insider entry",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such insider entry in the tenant",
        ),
    )
    fun get(
        @PathVariable("loan_insider_id") id: UUID,
    ): LoanInsiderResponse = insiders.get(LendingCaller.tenant(), id).toResponse()

    /** Proposes an entry, which waits for a second person. */
    @PostMapping
    @PreAuthorize("hasAuthority('${LendingPermissions.INSIDER_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose an insider entry",
        description =
            "States that an admitted member leads the society, works for it or is related " +
                "to a member who does, with their staff login if they have one. A login belongs " +
                "to one member. Requires `loan_insider.propose`.",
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
            description = "Proposed (PENDING)",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The member already has the entry, the login is linked to another member, " +
                    "or the tenant has no business date",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A member, the relation, the login or the start is not admissible",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeLoanInsiderRequest,
    ): ResponseEntity<LendingChangeResponse> {
        val proposed = insiders.propose(LendingCaller.tenant(), request.toTerms())
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(proposed.toChange())
    }

    /** Approves what another person proposed. */
    @PostMapping("/{loan_insider_id}/approve")
    @PreAuthorize("hasAuthority('${LendingPermissions.INSIDER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a insider entry",
        description =
            "Approves a PENDING entry, which counts from its start. It is checked again. " +
                "Whoever proposed it may not approve it, unless the tenant switched the second " +
                "person off. Requires `loan_insider.approve`.",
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
            description = "Approved",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such insider entry in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The insider entry is not PENDING",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A member or the login is no longer admissible",
        ),
    )
    fun approve(
        @PathVariable("loan_insider_id") id: UUID,
    ): LendingChangeResponse =
        insiders
            .approve(LendingCaller.tenant(), id)
            .toChange()

    /** Rejects what another person proposed. */
    @PostMapping("/{loan_insider_id}/reject")
    @PreAuthorize("hasAuthority('${LendingPermissions.INSIDER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a insider entry",
        description =
            "Rejects a PENDING insider entry with a reason. Whoever proposed it withdraws " +
                "it instead. Requires `loan_insider.approve`.",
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
            description = "Rejected",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such insider entry in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The insider entry is not PENDING",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or too long",
        ),
    )
    fun reject(
        @PathVariable("loan_insider_id") id: UUID,
        @RequestBody @Valid request: LendingReasonRequest,
    ): LendingChangeResponse =
        insiders
            .reject(LendingCaller.tenant(), id, request.reason)
            .toChange()

    /** Withdraws one's own proposal. */
    @PostMapping("/{loan_insider_id}/withdraw")
    @PreAuthorize("hasAuthority('${LendingPermissions.INSIDER_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a insider entry",
        description =
            "Withdraws a PENDING insider entry. Only whoever proposed it may. Requires " +
                "`loan_insider.propose`.",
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
            description = "Withdrawn",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such insider entry in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The insider entry is not PENDING",
        ),
    )
    fun withdraw(
        @PathVariable("loan_insider_id") id: UUID,
    ): LendingChangeResponse =
        insiders
            .withdraw(LendingCaller.tenant(), id)
            .toChange()

    /** Asks for an entry to end. */
    @PostMapping("/{loan_insider_id}/end")
    @PreAuthorize("hasAuthority('${LendingPermissions.INSIDER_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask for an insider entry to end",
        description =
            "Asks for an APPROVED entry to stop counting after a day, from the business " +
                "date to one year ahead. It counts as before until a second person agrees. " +
                "Requires `loan_insider.propose`.",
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
            description = "The end waits for a second person",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such insider entry in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The entry is not APPROVED or has an end already",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The day is not admissible",
        ),
    )
    fun proposeEnd(
        @PathVariable("loan_insider_id") id: UUID,
        @RequestBody @Valid request: EndLoanInsiderRequest,
    ): LendingChangeResponse =
        ends
            .propose(LendingCaller.tenant(), id, checkNotNull(request.endsOn))
            .toChange()

    /** Agrees to an end another person asked for. */
    @PostMapping("/{loan_insider_id}/end/approve")
    @PreAuthorize("hasAuthority('${LendingPermissions.INSIDER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Agree to the end of an insider entry",
        description =
            "Agrees to the end that waits. Whoever asked for it may not agree, unless the " +
                "tenant switched the second person off. Requires `loan_insider.approve`.",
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
            description = "The entry ends on the day asked for",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such insider entry in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "No end of the entry waits",
        ),
    )
    fun approveEnd(
        @PathVariable("loan_insider_id") id: UUID,
    ): LendingChangeResponse =
        ends
            .approve(LendingCaller.tenant(), id)
            .toChange()

    /** Drops an end that waits. */
    @PostMapping("/{loan_insider_id}/end/cancel")
    @PreAuthorize("hasAuthority('${LendingPermissions.INSIDER_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Drop the end of an insider entry",
        description =
            "Drops the end that waits, whoever asked for it; the entry stays as it was. " +
                "Requires `loan_insider.propose`.",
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
            description = "The entry has no end",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such insider entry in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "No end of the entry waits",
        ),
    )
    fun cancelEnd(
        @PathVariable("loan_insider_id") id: UUID,
    ): LendingChangeResponse =
        ends
            .cancel(LendingCaller.tenant(), id)
            .toChange()
}
