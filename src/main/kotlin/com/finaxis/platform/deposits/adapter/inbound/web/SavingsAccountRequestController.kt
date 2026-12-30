package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositAccountRequestMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositAccountRequestResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositRequestReasonRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.account.DepositAccountRequestService
import com.finaxis.platform.deposits.application.query.DepositAccountQueryService
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositRequestStatus
import com.finaxis.platform.deposits.domain.SavingsPolicy
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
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
 * Requests for acts on accounts of withdrawable savings (FOSA) and their decisions (#588, ADR 0068
 * N13). The reads carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their
 * only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_ACCOUNT_REQUESTS, version = ApiPaths.VERSION)
@Tag(name = "Savings accounts", description = "Members' withdrawable savings (#588)")
@SecurityRequirement(name = "bearer-key")
@Validated
class SavingsAccountRequestController(
    private val reads: DepositAccountQueryService,
    private val requests: DepositAccountRequestService,
) {
    /** Lists requests, newest first. */
    @GetMapping
    @Operation(
        summary = "List requests about savings accounts",
        description =
            "Lists requests, newest first; `status=PENDING` is what awaits a second person. " +
                "Requires `savings.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Request page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(required = false) status: DepositRequestStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositAccountRequestResponse> {
        val result = reads.requests(DepositCaller.tenant(), SavingsPolicy, status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one request. */
    @GetMapping("/{savings_account_request_id}")
    @Operation(
        summary = "Read a request about a savings account",
        description =
            "Returns one request and its decision. Requires `savings.view` at the account's " +
                "branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The request"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("savings_account_request_id") requestId: UUID,
    ): DepositAccountRequestResponse =
        reads.request(DepositCaller.tenant(), SavingsPolicy, requestId).toResponse()

    /** Approves a request and does what it asks. */
    @PostMapping("/{savings_account_request_id}/approve")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Approve a request about a savings account",
        description =
            "Does what the request asks. Ending a term pays the member the part of its interest " +
                "the product lets them keep, and `REACTIVATE` gives back savings that went to " +
                "the reserve as unclaimed; both need the account's branch selected. The person " +
                "who asked may approve only while the setting " +
                "`require_maker_checker_for_deposit_accounts` is off. Requires " +
                "`savings.approve` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The act is done"),
        ApiResponse(responseCode = "403", description = "The caller made the request"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The request is not pending or cannot be done to the account now",
        ),
    )
    fun approve(
        @PathVariable("savings_account_request_id") requestId: UUID,
    ): DepositAccountRequestMutationResponse =
        requests.approve(DepositCaller.tenant(), SavingsPolicy, requestId).toMutationResponse()

    /** Refuses a request, with a reason. */
    @PostMapping("/{savings_account_request_id}/reject")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a request about a savings account",
        description =
            "Refuses the request; the account stays as it is. Never the person who asked. " +
                "Requires `savings.approve` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The request is rejected"),
        ApiResponse(responseCode = "403", description = "The caller made the request"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The request is not pending"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun reject(
        @PathVariable("savings_account_request_id") requestId: UUID,
        @RequestBody @Valid request: DepositRequestReasonRequest,
    ): DepositAccountRequestMutationResponse =
        requests
            .reject(DepositCaller.tenant(), SavingsPolicy, requestId, request.reason)
            .toMutationResponse()

    /** Withdraws one's own request. */
    @PostMapping("/{savings_account_request_id}/withdraw")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a request about a savings account",
        description =
            "Gives the request up; only the person who asked may. Requires " +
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
        ApiResponse(responseCode = "200", description = "The request is withdrawn"),
        ApiResponse(responseCode = "403", description = "The caller did not make the request"),
        ApiResponse(
            responseCode = "404",
            description = "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The request is not pending"),
    )
    fun withdraw(
        @PathVariable("savings_account_request_id") requestId: UUID,
    ): DepositAccountRequestMutationResponse =
        requests.withdraw(DepositCaller.tenant(), SavingsPolicy, requestId).toMutationResponse()
}
