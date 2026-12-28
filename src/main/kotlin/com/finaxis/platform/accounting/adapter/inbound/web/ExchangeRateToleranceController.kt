package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ExchangeRateReasonRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ExchangeRateToleranceResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ProposeExchangeRateToleranceRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceService
import com.finaxis.platform.accounting.application.rates.ListExchangeRateTolerancesQuery
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRateToleranceCommand
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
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
import java.net.URI
import java.util.UUID

/**
 * REST controller for the exchange-rate tolerance (ADR 0054, issue #444): the approved band a
 * declared foreign rate may differ from the reference by. A band is proposed, a second person
 * approves or rejects it, only the proposer withdraws, and an approved band is retired by someone
 * other than the person who approved it. A band is policy and never input (ADR 0046).
 *
 * The caller is the ambient accounting context, never the body. Each mutation is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened. The
 * services check the permission codes and the second-person rules; the `@PreAuthorize` here is
 * the coarse gate only.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_EXCHANGE_RATE_TOLERANCES, version = ApiPaths.VERSION)
@Tag(name = "Exchange rates", description = "Reference exchange-rate APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass")
class ExchangeRateToleranceController(
    private val contexts: AccountingContextLookup,
    private val tolerances: ExchangeRateToleranceService,
    private val actors: RecordActorQueryService,
) {
    /** Lists the tenant's exchange-rate tolerances. */
    @GetMapping
    @PreAuthorize("hasAuthority('exchange_rate.view')")
    @Operation(
        summary = "List exchange rate tolerances",
        description =
            "The tenant's tolerances, newest proposal first, one offset page at a time " +
                "(`page` from 0, `size`), optionally only those in one `status`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Tolerance page"),
        ApiResponse(responseCode = "400", description = "Invalid status, page or size"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) status: ExchangeRateToleranceStatus?,
    ): ApiPage<ExchangeRateToleranceResponse> {
        val context = contexts.requireTenantContext()
        val result =
            tolerances.list(
                ListExchangeRateTolerancesQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    status = status,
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

    /** Reads one exchange-rate tolerance. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('exchange_rate.view')")
    @Operation(summary = "Get exchange rate tolerance", description = "Reads one tolerance.")
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Tolerance",
            content = [
                Content(schema = Schema(implementation = ExchangeRateToleranceResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Tolerance not found in the tenant"),
    )
    fun get(
        @PathVariable id: UUID,
    ): ExchangeRateToleranceResponse {
        val context = contexts.requireTenantContext()
        val record = tolerances.get(context.organisationId, id, context.actorId)
        return record.toResponse(
            actors.people(context, AccountingPermissions.EXCHANGE_RATE_VIEW, record.personIds()),
        )
    }

    /** Proposes an exchange-rate tolerance. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate_tolerance.propose')")
    @Operation(
        summary = "Propose an exchange rate tolerance",
        description =
            "Proposes a band, in basis points, a declared rate may differ from the approved " +
                "reference by, and how old the reference may be, for one currency or, with no " +
                "`currency_code`, the tenant default. Approving the tenant default turns the " +
                "posting check on. It lands `PENDING` until a person other than the proposer " +
                "approves or rejects it.",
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
            description = "Tolerance proposed",
            content = [
                Content(schema = Schema(implementation = ExchangeRateToleranceResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "A tolerance for the scope is already pending",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The band, the age or the currency is not valid",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeExchangeRateToleranceRequest,
    ): ResponseEntity<ExchangeRateToleranceResponse> {
        val context = contexts.requireTenantContext()
        val proposed =
            tolerances.propose(
                ProposeExchangeRateToleranceCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    currencyCode = request.currencyCode,
                    toleranceBps = requireNotNull(request.bandBps),
                    maxRateAgeDays = request.maxRateAgeDays ?: 0,
                ),
            )
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create("${ApiPaths.ACCOUNTING_EXCHANGE_RATE_TOLERANCES}/${proposed.id}"))
            .body(proposed.toResponse())
    }

    /** Approve an exchange rate tolerance. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate_tolerance.approve')")
    @Operation(
        summary = "Approve an exchange rate tolerance",
        description =
            "Approves a pending band, which makes it the one in force for its scope and " +
                "retires the one it replaces. The proposer cannot approve, nor can the person " +
                "who approved the band being replaced.",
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
            description = "Tolerance approved",
            content = [
                Content(schema = Schema(implementation = ExchangeRateToleranceResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Tolerance not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The tolerance was already decided"),
    )
    fun approve(
        @PathVariable id: UUID,
    ): ExchangeRateToleranceResponse {
        val context = contexts.requireTenantContext()
        return tolerances
            .approve(
                ExchangeRateToleranceDecisionCommand(context.organisationId, id, context.actorId),
            ).toResponse()
    }

    /** Reject an exchange rate tolerance. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate_tolerance.approve')")
    @Operation(
        summary = "Reject an exchange rate tolerance",
        description =
            "Rejects a pending band with a reason, kept on the band and never in the audit " +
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
            description = "Tolerance rejected",
            content = [
                Content(schema = Schema(implementation = ExchangeRateToleranceResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Tolerance not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The tolerance was already decided"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: ExchangeRateReasonRequest?,
    ): ExchangeRateToleranceResponse {
        val context = contexts.requireTenantContext()
        return tolerances
            .reject(
                ExchangeRateToleranceDecisionCommand(
                    context.organisationId,
                    id,
                    context.actorId,
                    request?.reason,
                ),
            ).toResponse()
    }

    /** Withdraw an exchange rate tolerance. */
    @PostMapping("/{id}/withdraw")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate_tolerance.propose')")
    @Operation(
        summary = "Withdraw an exchange rate tolerance",
        description =
            "Withdraws a pending band. Only its proposer may.",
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
            description = "Tolerance withdrawn",
            content = [
                Content(schema = Schema(implementation = ExchangeRateToleranceResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Tolerance not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The tolerance was already decided"),
    )
    fun withdraw(
        @PathVariable id: UUID,
    ): ExchangeRateToleranceResponse {
        val context = contexts.requireTenantContext()
        return tolerances
            .withdraw(
                ExchangeRateToleranceDecisionCommand(context.organisationId, id, context.actorId),
            ).toResponse()
    }

    /** Retire an exchange rate tolerance. */
    @PostMapping("/{id}/retire")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('exchange_rate_tolerance.approve')")
    @Operation(
        summary = "Retire an exchange rate tolerance",
        description =
            "Retires an approved band. Retiring the only tenant default turns the posting " +
                "check off, so the person who approved the band cannot retire it, and the reason " +
                "is required and kept on the band.",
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
            description = "Tolerance retired",
            content = [
                Content(schema = Schema(implementation = ExchangeRateToleranceResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Tolerance not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The tolerance is not approved"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun retire(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: ExchangeRateReasonRequest?,
    ): ExchangeRateToleranceResponse {
        val context = contexts.requireTenantContext()
        return tolerances
            .retire(
                ExchangeRateToleranceDecisionCommand(
                    context.organisationId,
                    id,
                    context.actorId,
                    request?.reason,
                ),
            ).toResponse()
    }
}
