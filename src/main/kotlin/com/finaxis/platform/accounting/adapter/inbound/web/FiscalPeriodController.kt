package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalPeriodCloseActRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalPeriodCloseEvidenceResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalPeriodCloseRequestResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalPeriodReasonRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalPeriodResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalPeriodCloseDecisionCommand
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestService
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.ListFiscalPeriodCloseRequestsQuery
import com.finaxis.platform.accounting.application.ListFiscalPeriodsQuery
import com.finaxis.platform.accounting.application.RequestFiscalPeriodCloseCommand
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.ApiProblem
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
 * REST controller for the fiscal-period lifecycle and the close request (ADR 0051, ADR 0048,
 * issue #52). The caller is the ambient accounting context, never the body. Each act is a
 * SERIALIZABLE idempotent route that calls the service's joining entry and reads the result back
 * through a gated read; the services own every rule (reasons, break-glass, separation of duties)
 * and record their refusals, so the bodies carry no constraint that would answer first.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING, version = ApiPaths.VERSION)
@Tag(name = "Fiscal periods", description = "Fiscal period lifecycle and close request APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass", "TooManyFunctions")
class FiscalPeriodController(
    private val contexts: AccountingContextLookup,
    private val queries: FiscalCalendarQueryService,
    private val lifecycle: FiscalPeriodLifecycleService,
    private val closeRequests: FiscalPeriodCloseRequestService,
) {
    /** List fiscal periods. */
    @GetMapping("/fiscal-periods")
    @PreAuthorize("hasAuthority('fiscal_period.view')")
    @Operation(
        summary = "List fiscal periods",
        description =
            "Lists the tenant's periods in date order, one offset page at a time, optionally " +
                "those of " +
                "one fiscal year or one status. An unknown fiscal year is a 404.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Fiscal period page"),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun list(
        @RequestParam(required = false, name = "fiscal_year_id") fiscalYearId: UUID?,
        @RequestParam(required = false) status: FiscalPeriodStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<FiscalPeriodResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.listPeriods(
                ListFiscalPeriodsQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    fiscalYearId = fiscalYearId,
                    status = status,
                    page = page,
                    pageSize = size,
                ),
            )
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Get fiscal period. */
    @GetMapping("/fiscal-periods/{id}")
    @PreAuthorize("hasAuthority('fiscal_period.view')")
    @Operation(
        summary = "Get fiscal period",
        description =
            "Reads the state of one period of the tenant: its dates and status.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Fiscal period",
            content = [Content(schema = Schema(implementation = FiscalPeriodResponse::class))],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun get(
        @PathVariable id: UUID,
    ): FiscalPeriodResponse {
        val context = contexts.requireTenantContext()
        return queries.getPeriod(context.organisationId, id, context.actorId).toResponse()
    }

    /** Get close evidence. */
    @GetMapping("/fiscal-periods/{id}/close-evidence")
    @PreAuthorize("hasAuthority('fiscal_period.view')")
    @Operation(
        summary = "Get close evidence",
        description =
            "What the period's latest close recorded: its movement totals as decimal strings. " +
                "204 when " +
                "the period was never closed.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "204", description = "The period was never closed"),
        ApiResponse(
            responseCode = "200",
            description = "Close evidence",
            content = [
                Content(schema = Schema(implementation = FiscalPeriodCloseEvidenceResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun closeEvidence(
        @PathVariable id: UUID,
    ): ResponseEntity<FiscalPeriodCloseEvidenceResponse> {
        val context = contexts.requireTenantContext()
        val evidence = queries.closeEvidence(key(context.organisationId, id), context.actorId)
        return if (evidence == null) {
            ResponseEntity.noContent().build()
        } else {
            ResponseEntity.ok(evidence.toResponse())
        }
    }

    /** Open fiscal period. */
    @PostMapping("/fiscal-periods/{id}/open")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.open')")
    @Operation(
        summary = "Open fiscal period",
        description =
            "Moves a FUTURE period to OPEN.",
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
            description = "Period opened",
            content = [Content(schema = Schema(implementation = FiscalPeriodResponse::class))],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Conflicts with the current state",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun open(
        @PathVariable id: UUID,
    ): FiscalPeriodResponse {
        val context = contexts.requireTenantContext()
        val key = key(context.organisationId, id)
        lifecycle.open(FiscalPeriodStateChangeCommand(key, context.actorId))
        return queries.getPeriod(context.organisationId, id, context.actorId).toResponse()
    }

    /** Close fiscal period. */
    @PostMapping("/fiscal-periods/{id}/close")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.close')")
    @Operation(
        summary = "Close fiscal period",
        description =
            "Closes an OPEN period directly, with a reason, when the tenant has not required a " +
                "request " +
                "and approval for closes and no request is pending. " +
                "`close_before_period_end` " +
                "overrides the guard that the business date must have passed the last day.",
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
            description = "Period closed",
            content = [Content(schema = Schema(implementation = FiscalPeriodResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Conflicts with the current state",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun close(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: FiscalPeriodCloseActRequest?,
    ): FiscalPeriodResponse {
        val context = contexts.requireTenantContext()
        val key = key(context.organisationId, id)
        lifecycle.close(
            FiscalPeriodStateChangeCommand(
                key = key,
                actorId = context.actorId,
                reason = request?.reason,
                closeBeforePeriodEnd = request?.closeBeforePeriodEnd ?: false,
            ),
        )
        return queries.getPeriod(context.organisationId, id, context.actorId).toResponse()
    }

    /** Reopen fiscal period. */
    @PostMapping("/fiscal-periods/{id}/reopen")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.reopen')")
    @Operation(
        summary = "Reopen fiscal period",
        description =
            "Reopens a CLOSED period. A break-glass act: it needs a reason and a person other " +
                "than the one who last closed it.",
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
            description = "Period reopened",
            content = [Content(schema = Schema(implementation = FiscalPeriodResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Conflicts with the current state",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun reopen(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: FiscalPeriodReasonRequest?,
    ): FiscalPeriodResponse {
        val context = contexts.requireTenantContext()
        val key = key(context.organisationId, id)
        lifecycle.reopen(FiscalPeriodStateChangeCommand(key, context.actorId, request?.reason))
        return queries.getPeriod(context.organisationId, id, context.actorId).toResponse()
    }

    /** Lock fiscal period. */
    @PostMapping("/fiscal-periods/{id}/lock")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.lock')")
    @Operation(
        summary = "Lock fiscal period",
        description =
            "Locks a CLOSED period for good; it can never be reopened. A break-glass act: it " +
                "needs a reason and a person other than the one who last closed it.",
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
            description = "Period locked",
            content = [Content(schema = Schema(implementation = FiscalPeriodResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Conflicts with the current state",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun lock(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: FiscalPeriodReasonRequest?,
    ): FiscalPeriodResponse {
        val context = contexts.requireTenantContext()
        val key = key(context.organisationId, id)
        lifecycle.lock(FiscalPeriodStateChangeCommand(key, context.actorId, request?.reason))
        return queries.getPeriod(context.organisationId, id, context.actorId).toResponse()
    }

    /** Request a period close. */
    @PostMapping("/fiscal-periods/{id}/close-requests")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.close')")
    @Operation(
        summary = "Request a period close",
        description =
            "Asks for an OPEN period's close, with a reason; a second person approves or " +
                "rejects it " +
                "and only the requester withdraws it. One PENDING request per period.",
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
            description = "Close requested",
            content = [
                Content(schema = Schema(implementation = FiscalPeriodCloseRequestResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Conflicts with the current state",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun requestClose(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: FiscalPeriodCloseActRequest?,
    ): ResponseEntity<FiscalPeriodCloseRequestResponse> {
        val context = contexts.requireTenantContext()
        val created =
            closeRequests.request(
                RequestFiscalPeriodCloseCommand(
                    key = key(context.organisationId, id),
                    actorId = context.actorId,
                    reason = request?.reason,
                    closeBeforePeriodEnd = request?.closeBeforePeriodEnd ?: false,
                ),
            )
        val body = closeRequests.get(context.organisationId, created.id, context.actorId)
        return ResponseEntity
            .created(
                URI.create("${ApiPaths.ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS}/${created.id}"),
            ).body(body.toResponse())
    }

    /** List close requests. */
    @GetMapping("/fiscal-periods/{id}/close-requests")
    @PreAuthorize("hasAuthority('fiscal_period.view')")
    @Operation(
        summary = "List close requests",
        description =
            "The period's close requests, newest first, one offset page at a time, each with " +
                "its reasons " +
                "and people.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Close request page"),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun listCloseRequests(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<FiscalPeriodCloseRequestResponse> {
        val context = contexts.requireTenantContext()
        val key = key(context.organisationId, id)
        // A period the tenant does not have is a 404, not an empty page.
        queries.getPeriod(context.organisationId, id, context.actorId)
        val result =
            closeRequests.list(ListFiscalPeriodCloseRequestsQuery(key, context.actorId, page, size))
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Approve a close request. */
    @PostMapping("/fiscal-period-close-requests/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.close')")
    @Operation(
        summary = "Approve a close request",
        description =
            "Approves a pending request, which is the close: the same readiness checks, log " +
                "row and " +
                "proof as a direct close. The requester cannot approve.",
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
            description = "Period closed",
            content = [Content(schema = Schema(implementation = FiscalPeriodResponse::class))],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Conflicts with the current state",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun approve(
        @PathVariable id: UUID,
    ): FiscalPeriodResponse {
        val context = contexts.requireTenantContext()
        val closed =
            lifecycle.approveCloseRequest(decision(context.organisationId, id, context.actorId))
        return queries
            .getPeriod(context.organisationId, closed.key.fiscalPeriodId, context.actorId)
            .toResponse()
    }

    /** Reject a close request. */
    @PostMapping("/fiscal-period-close-requests/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.close')")
    @Operation(
        summary = "Reject a close request",
        description =
            "Rejects a pending request with a reason, leaving its period OPEN. The requester " +
                "cannot " +
                "reject.",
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
            description = "Request rejected",
            content = [
                Content(schema = Schema(implementation = FiscalPeriodCloseRequestResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Conflicts with the current state",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: FiscalPeriodReasonRequest?,
    ): FiscalPeriodCloseRequestResponse {
        val context = contexts.requireTenantContext()
        val decided =
            closeRequests.reject(
                decision(context.organisationId, id, context.actorId, request?.reason),
            )
        return closeRequests.get(context.organisationId, decided.id, context.actorId).toResponse()
    }

    /** Withdraw a close request. */
    @PostMapping("/fiscal-period-close-requests/{id}/withdraw")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.close')")
    @Operation(
        summary = "Withdraw a close request",
        description =
            "Withdraws a pending request, leaving its period OPEN. Only its requester may.",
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
            description = "Request withdrawn",
            content = [
                Content(schema = Schema(implementation = FiscalPeriodCloseRequestResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Conflicts with the current state",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun withdraw(
        @PathVariable id: UUID,
    ): FiscalPeriodCloseRequestResponse {
        val context = contexts.requireTenantContext()
        val decided =
            closeRequests.withdraw(decision(context.organisationId, id, context.actorId))
        return closeRequests.get(context.organisationId, decided.id, context.actorId).toResponse()
    }

    private fun key(
        organisationId: UUID,
        periodId: UUID,
    ) = FiscalPeriodKey(organisationId, periodId)

    private fun decision(
        organisationId: UUID,
        requestId: UUID,
        actorId: UUID,
        reason: String? = null,
    ) = FiscalPeriodCloseDecisionCommand(organisationId, requestId, actorId, reason)
}
