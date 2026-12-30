package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.AgreeContributionRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.BosaAccountResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.BosaInterestRouteRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.ContributionPlanMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.ContributionPlanResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositAccountMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositAccountRequestMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositHoldResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositMovementResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.OpenBosaAccountRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.RequestDepositAccountActRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toBosaResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.account.DepositAccountFilter
import com.finaxis.platform.deposits.application.account.DepositAccountRequestService
import com.finaxis.platform.deposits.application.account.DepositAccountService
import com.finaxis.platform.deposits.application.account.DepositNumberFilter
import com.finaxis.platform.deposits.application.query.DepositAccountQueryService
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositPermissions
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
 * Members' accounts of non-withdrawable deposits (BOSA) and what moved them (#588, ADR 0068
 * D4). The reads carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their
 * only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BOSA_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "BOSA deposit accounts", description = "Members' non-withdrawable deposits (#588)")
@SecurityRequirement(name = "bearer-key")
@Validated
class BosaAccountController(
    private val reads: DepositAccountQueryService,
    private val accounts: DepositAccountService,
    private val requests: DepositAccountRequestService,
) {
    /** Lists the accounts by number. */
    @GetMapping
    @Operation(
        summary = "List BOSA deposit accounts",
        description =
            "Lists the accounts by number, for one member, product, branch, status or " +
                "number when given: an account's number or a member's, matched whole. " +
                "Requires `bosa_deposit.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Account page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    @Suppress("LongParameterList") // One parameter per query parameter of the route.
    fun list(
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam("bosa_product_id", required = false) productId: UUID?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam(required = false) status: DepositAccountStatus?,
        @RequestParam(required = false) number: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<BosaAccountResponse> {
        val filter =
            DepositAccountFilter(
                memberId = memberId,
                productId = productId,
                branchId = branchId,
                status = status,
                number = DepositNumberFilter.of(BosaPolicy, number),
            )
        val result = reads.list(DepositCaller.tenant(), BosaPolicy, filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toBosaResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one account. */
    @GetMapping("/{bosa_account_id}")
    @Operation(
        summary = "Read a BOSA deposit account",
        description =
            "Returns one account and its balance. Requires `bosa_deposit.view` at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The account"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("bosa_account_id") accountId: UUID,
    ): BosaAccountResponse =
        reads.get(DepositCaller.tenant(), BosaPolicy, accountId).account.toBosaResponse()

    /** Opens an account, empty. */
    @PostMapping
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_DEPOSIT_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Open a BOSA deposit account",
        description =
            "Opens an empty account in the member's home branch. The member is active with " +
                "identity documents in date, and the product's terms are in force. Requires " +
                "`bosa_deposit.maintain` at that branch.",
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
                "The member may not open an account, already has one or the product has no " +
                    "terms in force",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The product is unknown or what is stated does not suit it",
        ),
    )
    fun open(
        @RequestBody @Valid request: OpenBosaAccountRequest,
    ): ResponseEntity<DepositAccountMutationResponse> =
        accounts
            .open(DepositCaller.tenant(), BosaPolicy, request.toCommand())
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toMutationResponse()) }

    /** Records where the yearly interest goes. */
    @PutMapping("/{bosa_account_id}/interest-route")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_DEPOSIT_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Choose where an account's yearly interest goes",
        description =
            "Records the member's choice, used from the next yearly interest on. Null goes back " +
                "to the by-laws' default. Requires `bosa_deposit.maintain` at the account's " +
                "branch.",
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
        ApiResponse(responseCode = "200", description = "The choice is recorded"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The account is closed"),
    )
    fun interestRoute(
        @PathVariable("bosa_account_id") accountId: UUID,
        @RequestBody @Valid request: BosaInterestRouteRequest,
    ): DepositAccountMutationResponse =
        accounts
            .chooseInterestRoute(
                DepositCaller.tenant(),
                BosaPolicy,
                accountId,
                request.interestRoute,
            ).toMutationResponse()

    /** Lists what the member agreed to pay each month. */
    @GetMapping("/{bosa_account_id}/contribution-plans")
    @Operation(
        summary = "List the monthly amounts a member agreed to",
        description =
            "Lists them by the month they start, latest first; for one month the last stated " +
                "counts. Requires `bosa_deposit.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Contribution plan page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun contributionPlans(
        @PathVariable("bosa_account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ContributionPlanResponse> {
        val result = reads.plans(DepositCaller.tenant(), BosaPolicy, accountId, page, size)
        return apiPageOf(
            items = result.page.items.map { it.toResponse(result.account.currencyCode) },
            number = page,
            size = size,
            totalItems = result.page.totalItems,
        )
    }

    /** Records what the member agreed to pay each month from a month on. */
    @PostMapping("/{bosa_account_id}/contribution-plans")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_DEPOSIT_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "State the monthly amount a member agreed to",
        description =
            "Records the amount from the first day of this month or of a later one. Earlier " +
                "statements stay. Requires `bosa_deposit.maintain` at the account's branch.",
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
            description = "The amount is recorded",
            content = [
                Content(schema = Schema(implementation = ContributionPlanMutationResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The account is closed"),
        ApiResponse(
            responseCode = "422",
            description = "The amount or the month it starts is not admissible",
        ),
    )
    fun agreeContribution(
        @PathVariable("bosa_account_id") accountId: UUID,
        @RequestBody @Valid request: AgreeContributionRequest,
    ): ResponseEntity<ContributionPlanMutationResponse> {
        val plan =
            accounts.agreeContribution(
                DepositCaller.tenant(),
                BosaPolicy,
                accountId,
                checkNotNull(request.monthlyAmount).toBigDecimal(),
                checkNotNull(request.effectiveFrom),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(
            ContributionPlanMutationResponse(plan.id, plan.depositAccountId, plan.effectiveFrom),
        )
    }

    /** Lists what moved one account, newest first. */
    @GetMapping("/{bosa_account_id}/movements")
    @Operation(
        summary = "List the movements of a BOSA deposit account",
        description =
            "Lists them newest first, each naming its journal and what reversed it. Requires " +
                "`bosa_deposit.view` at the account's branch.",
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
        @PathVariable("bosa_account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositMovementResponse> {
        val result = reads.movements(DepositCaller.tenant(), BosaPolicy, accountId, page, size)
        return apiPageOf(
            items = result.page.items.map { it.toResponse(result.account.currencyCode) },
            number = page,
            size = size,
            totalItems = result.page.totalItems,
        )
    }

    /** Lists what holds money in one account, those in force first. */
    @GetMapping("/{bosa_account_id}/holds")
    @Operation(
        summary = "List the holds on a BOSA deposit account",
        description =
            "Lists loan pledges, guarantees and legal orders, those in force first. Requires " +
                "`bosa_deposit.view` at the account's branch.",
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
        @PathVariable("bosa_account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<DepositHoldResponse> {
        val result = reads.holds(DepositCaller.tenant(), BosaPolicy, accountId, page, size)
        return apiPageOf(
            items = result.page.items.map { it.toResponse(result.account.currencyCode) },
            number = page,
            size = size,
            totalItems = result.page.totalItems,
        )
    }

    /** Asks for an act that a second person approves. */
    @PostMapping("/{bosa_account_id}/requests")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_DEPOSIT_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask to freeze, hold or release a BOSA deposit account",
        description =
            "Records the request; the account stays as it is until it is approved. Requires " +
                "`bosa_deposit.maintain` at the account's branch.",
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
        @PathVariable("bosa_account_id") accountId: UUID,
        @RequestBody @Valid request: RequestDepositAccountActRequest,
    ): ResponseEntity<DepositAccountRequestMutationResponse> =
        requests
            .request(
                DepositCaller.tenant(),
                BosaPolicy,
                accountId,
                request.toAct(),
                request.reason,
            ).let { ResponseEntity.status(HttpStatus.CREATED).body(it.toMutationResponse()) }
}
