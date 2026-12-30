package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositAccountMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositAccountRequestMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositHoldResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositMovementResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.OpenSavingsAccountRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.RequestDepositAccountActRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.SavingsAccountDetailResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.SavingsAccountDetailsRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.SavingsAccountResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toSavingsResponse
import com.finaxis.platform.deposits.application.account.DepositAccountFilter
import com.finaxis.platform.deposits.application.account.DepositAccountRequestService
import com.finaxis.platform.deposits.application.account.DepositAccountService
import com.finaxis.platform.deposits.application.account.DepositNumberFilter
import com.finaxis.platform.deposits.application.query.DepositAccountQueryService
import com.finaxis.platform.deposits.domain.DepositAccountStatus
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
 * Members' accounts of withdrawable savings (FOSA) and what moved them (#588, ADR 0068
 * D4). The reads carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their
 * only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Savings accounts", description = "Members' withdrawable savings (#588)")
@SecurityRequirement(name = "bearer-key")
@Validated
class SavingsAccountController(
    private val reads: DepositAccountQueryService,
    private val accounts: DepositAccountService,
    private val requests: DepositAccountRequestService,
) {
    /** Lists the accounts by number. */
    @GetMapping
    @Operation(
        summary = "List savings accounts",
        description =
            "Lists the accounts by number, for one member, product, branch, status or " +
                "number when given: an account's number or a member's, matched whole. " +
                "Requires `savings.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Account page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    @Suppress("LongParameterList") // One parameter per query parameter of the route.
    fun list(
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam("savings_product_id", required = false) productId: UUID?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam(required = false) status: DepositAccountStatus?,
        @RequestParam(required = false) number: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<SavingsAccountResponse> {
        val filter =
            DepositAccountFilter(
                memberId = memberId,
                productId = productId,
                branchId = branchId,
                status = status,
                number = DepositNumberFilter.of(SavingsPolicy, number),
            )
        val result = reads.list(DepositCaller.tenant(), SavingsPolicy, filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toSavingsResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one account. */
    @GetMapping("/{savings_account_id}")
    @Operation(
        summary = "Read a savings account",
        description =
            "Returns one account and its balance. Requires `savings.view` at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The account"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("savings_account_id") accountId: UUID,
    ): SavingsAccountDetailResponse =
        reads.get(DepositCaller.tenant(), SavingsPolicy, accountId).toSavingsResponse()

    /** Opens an account, empty. */
    @PostMapping
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Open a savings account",
        description =
            "Opens an empty account in the member's home branch. The member is active with " +
                "identity documents in date, and the product's terms are in force. Requires " +
                "`savings.maintain` at that branch.",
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
            description = "The account is open",
            content = [
                Content(schema = Schema(implementation = DepositAccountMutationResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The member may not open an account, one was opened at the same moment or the " +
                    "product has no terms in force",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The product is unknown or what is stated does not suit it",
        ),
    )
    fun open(
        @RequestBody @Valid request: OpenSavingsAccountRequest,
    ): ResponseEntity<DepositAccountMutationResponse> =
        accounts
            .open(DepositCaller.tenant(), SavingsPolicy, request.toCommand())
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toMutationResponse()) }

    /** Replaces what is stated about an account. */
    @PutMapping("/{savings_account_id}/details")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Change what is stated about a savings account",
        description =
            "Replaces the name, the child and the target; what is left out is cleared. Requires " +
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
        ApiResponse(responseCode = "200", description = "The details are replaced"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The account is closed"),
        ApiResponse(responseCode = "422", description = "The details do not suit the product"),
    )
    fun details(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: SavingsAccountDetailsRequest,
    ): DepositAccountMutationResponse =
        accounts
            .changeDetails(
                DepositCaller.tenant(),
                SavingsPolicy,
                accountId,
                request.toDetails(),
            ).toMutationResponse()

    /** Lists what moved one account, newest first. */
    @GetMapping("/{savings_account_id}/movements")
    @Operation(
        summary = "List the movements of a savings account",
        description =
            "Lists them newest first, each naming its journal and what reversed it. Requires " +
                "`savings.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Movement page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun movements(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositMovementResponse> {
        val result = reads.movements(DepositCaller.tenant(), SavingsPolicy, accountId, page, size)
        return apiPageOf(
            items = result.page.items.map { it.toResponse(result.account.currencyCode) },
            number = page,
            size = size,
            totalItems = result.page.totalItems,
        )
    }

    /** Lists what holds money in one account, those in force first. */
    @GetMapping("/{savings_account_id}/holds")
    @Operation(
        summary = "List the holds on a savings account",
        description =
            "Lists loan pledges, guarantees and legal orders, those in force first. Requires " +
                "`savings.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Hold page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun holds(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositHoldResponse> {
        val result = reads.holds(DepositCaller.tenant(), SavingsPolicy, accountId, page, size)
        return apiPageOf(
            items = result.page.items.map { it.toResponse(result.account.currencyCode) },
            number = page,
            size = size,
            totalItems = result.page.totalItems,
        )
    }

    /** Asks for an act that a second person approves. */
    @PostMapping("/{savings_account_id}/requests")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask to freeze, hold or release a savings account",
        description =
            "Records the request; the account stays as it is until it is approved. Requires " +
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
        ApiResponse(
            responseCode = "201",
            description = "The request awaits a decision",
            content = [
                Content(
                    schema = Schema(implementation = DepositAccountRequestMutationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "It cannot be done to the account now, or a request already waits",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason or what the kind of request needs is missing or invalid",
        ),
    )
    fun request(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: RequestDepositAccountActRequest,
    ): ResponseEntity<DepositAccountRequestMutationResponse> =
        requests
            .request(
                DepositCaller.tenant(),
                SavingsPolicy,
                accountId,
                request.toAct(),
                request.reason,
            ).let { ResponseEntity.status(HttpStatus.CREATED).body(it.toMutationResponse()) }
}
