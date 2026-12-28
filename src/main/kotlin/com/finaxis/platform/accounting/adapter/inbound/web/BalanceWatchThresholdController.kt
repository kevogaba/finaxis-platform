package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.BalanceWatchReasonRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.BalanceWatchThresholdResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ProposeBalanceWatchThresholdRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdDecisionCommand
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdService
import com.finaxis.platform.accounting.application.watch.ListBalanceWatchThresholdsQuery
import com.finaxis.platform.accounting.application.watch.ProposeBalanceWatchThresholdCommand
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.BalanceWatchThresholdStatus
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
import java.math.BigDecimal
import java.net.URI
import java.util.UUID

/**
 * REST controller for the balance-watch thresholds (#449): the approved largest absolute balance a
 * suspense or clearing account may hold before the proof sweep counts it. A threshold is proposed,
 * a second person approves or rejects it, and only the proposer withdraws.
 *
 * The caller is the ambient accounting context, never the body. Each mutation is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened. The
 * services check the permission codes and the second-person rules; the `@PreAuthorize` here is
 * the coarse gate only.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_BALANCE_WATCH_THRESHOLDS, version = ApiPaths.VERSION)
@Tag(name = "Balance watch", description = "Suspense and clearing balance threshold APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass")
class BalanceWatchThresholdController(
    private val contexts: AccountingContextLookup,
    private val thresholds: BalanceWatchThresholdService,
    private val actors: RecordActorQueryService,
) {
    /** Lists the tenant's balance-watch thresholds. */
    @GetMapping
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "List balance watch thresholds",
        description =
            "The tenant's thresholds, newest proposal first, one offset page at a time " +
                "(`page` from 0, `size`), optionally only those in one `status`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Threshold page"),
        ApiResponse(responseCode = "400", description = "Invalid status, page or size"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) status: BalanceWatchThresholdStatus?,
    ): ApiPage<BalanceWatchThresholdResponse> {
        val context = contexts.requireTenantContext()
        val result =
            thresholds.list(
                ListBalanceWatchThresholdsQuery(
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
                AccountingPermissions.GL_ACCOUNT_VIEW,
                result.items.flatMap { it.personIds() },
            )
        return apiPageOf(
            result.items.map { it.toResponse(people) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Reads one balance-watch threshold. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(summary = "Get balance watch threshold", description = "Reads one threshold.")
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Threshold",
            content = [
                Content(schema = Schema(implementation = BalanceWatchThresholdResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Threshold not found in the tenant"),
    )
    fun get(
        @PathVariable id: UUID,
    ): BalanceWatchThresholdResponse {
        val context = contexts.requireTenantContext()
        val record = thresholds.get(context.organisationId, id, context.actorId)
        return record.toResponse(
            actors.people(context, AccountingPermissions.GL_ACCOUNT_VIEW, record.personIds()),
        )
    }

    /** Proposes a balance-watch threshold. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('balance_watch_threshold.propose')")
    @Operation(
        summary = "Propose a balance watch threshold",
        description =
            "Proposes the largest absolute functional balance an account tagged `SUSPENSE` or " +
                "`CLEARING` may hold before the monitoring counts it. It lands `PENDING` until " +
                "a person other than the proposer approves or rejects it; approving replaces " +
                "the threshold in force for the kind.",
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
            description = "Threshold proposed",
            content = [
                Content(schema = Schema(implementation = BalanceWatchThresholdResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "409", description = "The kind already has a pending proposal"),
        ApiResponse(responseCode = "422", description = "The amount is not valid"),
    )
    fun propose(
        @RequestBody @Valid request: ProposeBalanceWatchThresholdRequest,
    ): ResponseEntity<BalanceWatchThresholdResponse> {
        val context = contexts.requireTenantContext()
        val proposed =
            thresholds.propose(
                ProposeBalanceWatchThresholdCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    watchKind = requireNotNull(request.watchKind),
                    thresholdAmount = BigDecimal(requireNotNull(request.thresholdAmount)),
                ),
            )
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create("${ApiPaths.ACCOUNTING_BALANCE_WATCH_THRESHOLDS}/${proposed.id}"))
            .body(proposed.toResponse())
    }

    /** Approve a balance-watch threshold. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('balance_watch_threshold.approve')")
    @Operation(
        summary = "Approve a balance watch threshold",
        description =
            "Approves a pending threshold, which makes it the one in force for its kind and " +
                "supersedes the one it replaces. The proposer cannot approve.",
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
            description = "Threshold approved",
            content = [
                Content(schema = Schema(implementation = BalanceWatchThresholdResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Threshold not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The threshold was already decided"),
    )
    fun approve(
        @PathVariable id: UUID,
    ): BalanceWatchThresholdResponse {
        val context = contexts.requireTenantContext()
        return thresholds
            .approve(
                BalanceWatchThresholdDecisionCommand(context.organisationId, id, context.actorId),
            ).toResponse()
    }

    /** Reject a balance-watch threshold. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('balance_watch_threshold.approve')")
    @Operation(
        summary = "Reject a balance watch threshold",
        description =
            "Rejects a pending threshold with a reason, kept on the row and never in the audit " +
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
            description = "Threshold rejected",
            content = [
                Content(schema = Schema(implementation = BalanceWatchThresholdResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Threshold not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The threshold was already decided"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: BalanceWatchReasonRequest?,
    ): BalanceWatchThresholdResponse {
        val context = contexts.requireTenantContext()
        return thresholds
            .reject(
                BalanceWatchThresholdDecisionCommand(
                    context.organisationId,
                    id,
                    context.actorId,
                    request?.reason,
                ),
            ).toResponse()
    }

    /** Withdraw a balance-watch threshold. */
    @PostMapping("/{id}/withdraw")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('balance_watch_threshold.propose')")
    @Operation(
        summary = "Withdraw a balance watch threshold",
        description = "Withdraws a pending threshold. Only its proposer may.",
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
            description = "Threshold withdrawn",
            content = [
                Content(schema = Schema(implementation = BalanceWatchThresholdResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Threshold not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The threshold was already decided"),
    )
    fun withdraw(
        @PathVariable id: UUID,
    ): BalanceWatchThresholdResponse {
        val context = contexts.requireTenantContext()
        return thresholds
            .withdraw(
                BalanceWatchThresholdDecisionCommand(context.organisationId, id, context.actorId),
            ).toResponse()
    }
}
