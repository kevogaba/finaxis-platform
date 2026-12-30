package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositTermResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.EarlyEndingOutlookResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.PlaceTermRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.TermMaturityRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.query.DepositTermQueryService
import com.finaxis.platform.deposits.application.query.EarlyEndingOutlookService
import com.finaxis.platform.deposits.application.term.DepositTermService
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.SavingsPolicy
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
 * The terms of members' fixed and call deposits (#596, ADR 0068 N7). Ending one early is a request
 * about the account, `END_TERM`, which a second person approves.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Fixed and call deposits", description = "Terms of members' deposits (#596)")
@SecurityRequirement(name = "bearer-key")
@Validated
class DepositTermController(
    private val terms: DepositTermService,
    private val reads: DepositTermQueryService,
    private val endings: EarlyEndingOutlookService,
) {
    /** Lists the terms of an account. */
    @GetMapping("/{savings_account_id}/terms")
    @Operation(
        summary = "List the terms of a fixed or call deposit",
        description =
            "A page of the account's terms, newest first; at most one runs. Requires " +
                "`savings.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Term page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun list(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositTermResponse> {
        val result = reads.list(DepositCaller.tenant(), SavingsPolicy, accountId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Says what ending the running term early would come to. */
    @GetMapping("/{savings_account_id}/running-term/early-ending")
    @Operation(
        summary = "Read what ending a term early would cost",
        description =
            "What the member earned, would give up and would pay in tax if the term that runs " +
                "were ended on the business date, and what the account would hold. Nothing is " +
                "reserved: it is worked out again on the day the request is approved. Requires " +
                "`savings.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What it would come to"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "No term runs on the account"),
    )
    fun earlyEnding(
        @PathVariable("savings_account_id") accountId: UUID,
    ): EarlyEndingOutlookResponse =
        endings.of(DepositCaller.tenant(), SavingsPolicy, accountId).toResponse()

    /** Places a term with what the account holds. */
    @PostMapping("/{savings_account_id}/terms")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Place a term",
        description =
            "Starts a term today with the whole balance, at the rate in force for that amount, " +
                "which it keeps to its end. `funding` first moves money in from another savings " +
                "account of the member, which also requires `savings.transfer`, with that " +
                "account's branch selected. While a term runs nothing enters or leaves the " +
                "account. Requires `savings.maintain` at the account's branch.",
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
            description = "The term runs",
            content = [Content(schema = Schema(implementation = DepositTermResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The account is no fixed or call deposit, is not open, holds nothing or already " +
                    "has a term, the member is leaving, or the regulatory pack states no tax on " +
                    "interest",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The length, the instruction or the funding is not admissible",
        ),
    )
    fun place(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: PlaceTermRequest,
    ): ResponseEntity<DepositTermResponse> =
        terms
            .place(DepositCaller.tenant(), SavingsPolicy, accountId, request.toCommand())
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toResponse()) }

    /** Changes what becomes of the money when the running term ends. */
    @PutMapping("/{savings_account_id}/running-term/maturity")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Change a term's instruction",
        description =
            "Replaces what becomes of the money when the running term ends. Requires " +
                "`savings.maintain` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The term as it now stands"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "No term runs, or it is a call deposit that was not called",
        ),
        ApiResponse(responseCode = "422", description = "The instruction is not admissible"),
    )
    fun instruct(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: TermMaturityRequest,
    ): DepositTermResponse =
        terms
            .instruct(DepositCaller.tenant(), SavingsPolicy, accountId, request.toMaturity())
            .toResponse()

    /** Calls a call deposit. */
    @PostMapping("/{savings_account_id}/running-term/call")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Call a call deposit",
        description =
            "Records today that the member wants the money. It earns until the notice it was " +
                "placed with is over, and is then moved or paid as stated here. Requires " +
                "`savings.maintain` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The term, with the day it ends"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "No call deposit runs on the account, or it was already called",
        ),
        ApiResponse(responseCode = "422", description = "The instruction is not admissible"),
    )
    fun call(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: TermMaturityRequest,
    ): DepositTermResponse =
        terms
            .call(DepositCaller.tenant(), SavingsPolicy, accountId, request.toMaturity())
            .toResponse()
}
