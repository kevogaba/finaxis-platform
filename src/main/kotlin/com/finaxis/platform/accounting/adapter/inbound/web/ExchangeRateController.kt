package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ApproveExchangeRatesRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ExchangeRateBatchResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ExchangeRateReasonRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ExchangeRateResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ProposeExchangeRatesRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RejectExchangeRatesRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toProposed
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.rates.DecideExchangeRatesCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateFilter
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.rates.ListExchangeRatesQuery
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRatesCommand
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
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
 * REST controller for the reference exchange rates (ADR 0054, issue #444): a batch is proposed, a
 * second person approves or rejects each rate, only the proposer withdraws, and an approved rate
 * is never edited: a correction supersedes it, or a second person revokes it.
 *
 * The caller is the ambient accounting context, never the body. Each mutation is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened and whose
 * result is the row the act wrote. The services check the permission codes and the second-person
 * rules; the `@PreAuthorize` here is the coarse gate only.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_EXCHANGE_RATES, version = ApiPaths.VERSION)
@Tag(name = "Exchange rates", description = "Reference exchange-rate APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass")
class ExchangeRateController(
    private val contexts: AccountingContextLookup,
    private val rates: ExchangeRateService,
    private val actors: RecordActorQueryService,
) {
    /** Lists the tenant's reference rates. */
    @GetMapping
    @PreAuthorize("hasAuthority('exchange_rate.view')")
    @Operation(
        summary = "List reference exchange rates",
        description =
            "The tenant's reference rates, newest proposal first, one offset page at a time " +
                "(`page` from 0, `size`), optionally only those of one `currency_code`, " +
                "`rate_type` and/or `status`, whose `rate_date` lies within `from`..`to` " +
                "(`dd-MM-yyyy`, inclusive, either bound alone).",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Rate page"),
        ApiResponse(
            responseCode = "400",
            description = "Invalid currency, type, status, date, page or size",
        ),
        ApiResponse(
            responseCode = "422",
            description = "`to` is before `from` (`accounting.report_range_invalid`)",
        ),
    )
    // One explicit parameter per published filter: a parameter object is published under its
    // Kotlin property names (camelCase), not the snake_case names the wire carries.
    @Suppress("LongParameterList")
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
        @Parameter(description = "ISO 4217 code of the rate's currency.")
        @RequestParam(name = "currency_code", required = false) currencyCode: String?,
        @Parameter(description = "`DAILY` or `CLOSING`.")
        @RequestParam(name = "rate_type", required = false) rateType: ExchangeRateType?,
        @RequestParam(required = false) status: ExchangeRateStatus?,
        @Parameter(description = "Earliest `rate_date`, inclusive, as dd-MM-yyyy.")
        @RequestParam(required = false) from: String?,
        @Parameter(description = "Latest `rate_date`, inclusive, as dd-MM-yyyy.")
        @RequestParam(required = false) to: String?,
    ): ApiPage<ExchangeRateResponse> {
        val context = contexts.requireTenantContext()
        val result =
            rates.list(
                ListExchangeRatesQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    filter =
                        ExchangeRateFilter(
                            currencyCode = parseCurrencyFilter(currencyCode),
                            rateType = rateType,
                            status = status,
                            rateDateFrom = from?.let { parseQueryDate(it, "from") },
                            rateDateTo = to?.let { parseQueryDate(it, "to") },
                        ),
                    page = page,
                    pageSize = size,
                ),
            )
        val people =
            actors.people(
                context,
                AccountingPermissions.EXCHANGE_RATE_VIEW,
                result.items.flatMap { it.personIds() },
            )
        return apiPageOf(
            result.items.map { it.toResponse(people) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Reads one reference rate. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('exchange_rate.view')")
    @Operation(summary = "Get reference exchange rate", description = "Reads one rate.")
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Rate",
            content = [Content(schema = Schema(implementation = ExchangeRateResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Rate not found in the tenant"),
    )
    fun get(
        @PathVariable id: UUID,
    ): ExchangeRateResponse {
        val context = contexts.requireTenantContext()
        val record = rates.get(context.organisationId, id, context.actorId)
        return record.toResponse(
            actors.people(context, AccountingPermissions.EXCHANGE_RATE_VIEW, record.personIds()),
        )
    }

    /** Proposes a batch of reference rates. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate.propose')")
    @Operation(
        summary = "Propose reference exchange rates",
        description =
            "Proposes 1 to 100 rates, each a currency, a `DAILY` or `CLOSING` type, a date and " +
                "the functional units per one unit, all or none. Each lands `PENDING` until a " +
                "person other than the proposer approves or rejects it. A second pending rate " +
                "for a currency, type and date is a conflict.",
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
            description = "Rates proposed",
            content = [Content(schema = Schema(implementation = ExchangeRateBatchResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "A rate for a currency, type and date is already pending",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A rate, currency or the batch is not valid",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeExchangeRatesRequest,
    ): ResponseEntity<ExchangeRateBatchResponse> {
        val context = contexts.requireTenantContext()
        val proposed =
            rates.propose(
                ProposeExchangeRatesCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    rates = requireNotNull(request.rates).map { it.toProposed() },
                ),
            )
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(ExchangeRateBatchResponse(proposed.map { it.toResponse() }))
    }

    /** Approves a pending rate. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate.approve')")
    @Operation(
        summary = "Approve a reference exchange rate",
        description =
            "Approves a pending rate, which makes it the one in force for its currency, type " +
                "and date and supersedes an earlier approved one. The proposer cannot approve.",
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
            description = "Rate approved",
            content = [Content(schema = Schema(implementation = ExchangeRateResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Rate not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The rate was already decided"),
    )
    fun approve(
        @PathVariable id: UUID,
    ): ExchangeRateResponse {
        val context = contexts.requireTenantContext()
        return rates
            .approve(ExchangeRateDecisionCommand(context.organisationId, id, context.actorId))
            .toResponse()
    }

    /** Rejects a pending rate. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate.approve')")
    @Operation(
        summary = "Reject a reference exchange rate",
        description =
            "Rejects a pending rate with a reason, kept on the rate and never in the audit " +
                "trail. The proposer cannot reject.",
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
            description = "Rate rejected",
            content = [Content(schema = Schema(implementation = ExchangeRateResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Rate not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The rate was already decided"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: ExchangeRateReasonRequest?,
    ): ExchangeRateResponse {
        val context = contexts.requireTenantContext()
        return rates
            .reject(
                ExchangeRateDecisionCommand(
                    context.organisationId,
                    id,
                    context.actorId,
                    request?.reason,
                ),
            ).toResponse()
    }

    /** Approve several pending rates. */
    @PostMapping("/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate.approve')")
    @Operation(
        summary = "Approve several reference exchange rates",
        description =
            "Approves 1 to 100 pending rates, all or none, each as the single act does. A " +
                "refusal about one names it as `rate_ids[n]`.",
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
            description = "Rates approved",
            content = [Content(schema = Schema(implementation = ExchangeRateBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "A rate is not found in the tenant"),
        ApiResponse(responseCode = "409", description = "A rate was already decided"),
        ApiResponse(
            responseCode = "422",
            description = "A rate is named twice",
        ),
    )
    fun approveAll(
        @RequestBody @Valid request: ApproveExchangeRatesRequest,
    ): ExchangeRateBatchResponse {
        val context = contexts.requireTenantContext()
        val decided =
            rates.approveAll(
                DecideExchangeRatesCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    rateIds = requireNotNull(request.rateIds),
                ),
            )
        return ExchangeRateBatchResponse(decided.map { it.toResponse() })
    }

    /** Reject several pending rates. */
    @PostMapping("/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate.approve')")
    @Operation(
        summary = "Reject several reference exchange rates",
        description =
            "Rejects 1 to 100 pending rates for one reason, all or none. A refusal about one " +
                "names it as `rate_ids[n]`.",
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
            description = "Rates rejected",
            content = [Content(schema = Schema(implementation = ExchangeRateBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "A rate is not found in the tenant"),
        ApiResponse(responseCode = "409", description = "A rate was already decided"),
        ApiResponse(
            responseCode = "422",
            description = "A rate is named twice, or the reason is missing or too long",
        ),
    )
    fun rejectAll(
        @RequestBody @Valid request: RejectExchangeRatesRequest,
    ): ExchangeRateBatchResponse {
        val context = contexts.requireTenantContext()
        val decided =
            rates.rejectAll(
                DecideExchangeRatesCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    rateIds = requireNotNull(request.rateIds),
                    reason = request.reason,
                ),
            )
        return ExchangeRateBatchResponse(decided.map { it.toResponse() })
    }

    /** Revokes an approved rate. */
    @PostMapping("/{id}/revoke")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate.approve')")
    @Operation(
        summary = "Revoke a reference exchange rate",
        description =
            "Takes an approved rate out of force with nothing in its place, for a reason kept on " +
                "the rate. The person who approved it cannot. Posted journals do not change; a " +
                "period whose closing rate is revoked cannot close until another is approved.",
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
            description = "Rate revoked",
            content = [Content(schema = Schema(implementation = ExchangeRateResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Rate not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The rate is not approved"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun revoke(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: ExchangeRateReasonRequest?,
    ): ExchangeRateResponse {
        val context = contexts.requireTenantContext()
        return rates
            .revoke(
                ExchangeRateDecisionCommand(
                    context.organisationId,
                    id,
                    context.actorId,
                    request?.reason,
                ),
            ).toResponse()
    }

    /** Withdraws a pending rate. */
    @PostMapping("/{id}/withdraw")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate.propose')")
    @Operation(
        summary = "Withdraw a reference exchange rate",
        description = "Withdraws a pending rate. Only its proposer may.",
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
            description = "Rate withdrawn",
            content = [Content(schema = Schema(implementation = ExchangeRateResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Rate not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The rate was already decided"),
    )
    fun withdraw(
        @PathVariable id: UUID,
    ): ExchangeRateResponse {
        val context = contexts.requireTenantContext()
        return rates
            .withdraw(ExchangeRateDecisionCommand(context.organisationId, id, context.actorId))
            .toResponse()
    }
}

/** The `currency_code` filter, validated as a currency code is; anything else is a 400. */
internal fun parseCurrencyFilter(raw: String?): String? =
    if (raw.isNullOrEmpty()) {
        null
    } else {
        raw.takeIf { CURRENCY_FILTER.matches(it) }
            ?: throw InvalidRequestException(
                INVALID_PARAMETER,
                "The currency code must be three capital letters.",
            )
    }

private val CURRENCY_FILTER = Regex("^[A-Z]{3}$")
