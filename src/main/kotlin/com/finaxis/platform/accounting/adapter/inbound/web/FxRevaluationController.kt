package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.FxRevaluationPreviewResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FxRevaluationRunDetailResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FxRevaluationRunResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RunFxRevaluationRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.accounts
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordReferenceQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationCommand
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationService
import com.finaxis.platform.accounting.application.revaluation.GetFxRevaluationRunQuery
import com.finaxis.platform.accounting.application.revaluation.ListFxRevaluationRunsQuery
import com.finaxis.platform.accounting.domain.AccountingPermissions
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
 * REST controller for the period-end foreign-currency revaluation (ADR 0055, issue #445): a
 * preview that writes nothing, the run that posts the `REVALUATION` journals, and the evidence of
 * past runs.
 *
 * The caller is the ambient accounting context, never the body. The run is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened; the
 * `@PreAuthorize` is the coarse gate and the service checks the permission and its view
 * requirements.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_FX_REVALUATIONS, version = ApiPaths.VERSION)
@Tag(name = "FX revaluation", description = "Period-end foreign-currency revaluation APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class FxRevaluationController(
    private val contexts: AccountingContextLookup,
    private val revaluations: FxRevaluationService,
    private val actors: RecordActorQueryService,
    private val references: RecordReferenceQueryService,
) {
    /** Computes what the run of a period would do, writing nothing. */
    @GetMapping("/preview")
    @PreAuthorize("hasAuthority('fx_revaluation.view')")
    @Operation(
        summary = "Preview a period-end revaluation",
        description =
            "Every monetary foreign account and branch with a position at the period's last " +
                "day, its balances, the approved CLOSING rate dated that day, the target and " +
                "the adjustment a run would post. Writes nothing.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Preview",
            content = [
                Content(
                    schema = Schema(implementation = FxRevaluationPreviewResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Fiscal period not found in the tenant"),
    )
    fun preview(
        @RequestParam("fiscal_period_id") fiscalPeriodId: UUID,
    ): FxRevaluationPreviewResponse {
        val context = contexts.requireTenantContext()
        val preview =
            revaluations.preview(
                FxRevaluationCommand(context.organisationId, context.actorId, fiscalPeriodId),
            )
        val accounts = preview.plan.lines.map { it.position.accountId }
        return preview.toResponse(
            references.accounts(context, AccountingPermissions.FX_REVALUATION_VIEW, accounts),
        )
    }

    /** Runs the revaluation of a fiscal period. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fx_revaluation.run')")
    @Operation(
        summary = "Run a period-end revaluation",
        description =
            "Rolls every monetary foreign account's functional balance to the approved CLOSING " +
                "rate dated the period's last day, posting one REVALUATION journal per branch " +
                "scope with an adjustment, dated that day. A repeat posts only what changed " +
                "since the last run, which is nothing for an unchanged ledger.",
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
            description = "Run recorded",
            content = [
                Content(
                    schema = Schema(implementation = FxRevaluationRunDetailResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Fiscal period not found in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The period is closed, locked, not open or not ended, a CLOSING rate is " +
                    "missing, or a posting was refused",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The organisation has no FX revaluation account",
        ),
    )
    fun run(
        @RequestBody @Valid request: RunFxRevaluationRequest,
    ): ResponseEntity<FxRevaluationRunDetailResponse> {
        val context = contexts.requireTenantContext()
        val result =
            revaluations.runInTransaction(
                FxRevaluationCommand(
                    context.organisationId,
                    context.actorId,
                    requireNotNull(request.fiscalPeriodId),
                ),
            )
        val view = AccountingPermissions.FX_REVALUATION_VIEW
        val accounts = references.accounts(context, view, result.lines.map { it.accountId })
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(
                FxRevaluationRunDetailResponse(
                    run = result.run.toResponse(),
                    lines = result.lines.map { it.toResponse(accounts) },
                    page = 0,
                    pageSize = result.lines.size,
                    totalLines = result.lines.size.toLong(),
                ),
            )
    }

    /** Lists revaluation runs. */
    @GetMapping
    @PreAuthorize("hasAuthority('fx_revaluation.view')")
    @Operation(
        summary = "List revaluation runs",
        description =
            "Runs, newest first, one offset page at a time (`page` from 0, `size`), optionally " +
                "of one `fiscal_period_id`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Run page"),
        ApiResponse(responseCode = "400", description = "Invalid page or size"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
        @RequestParam("fiscal_period_id", required = false) fiscalPeriodId: UUID?,
    ): ApiPage<FxRevaluationRunResponse> {
        val context = contexts.requireTenantContext()
        val result =
            revaluations.listRuns(
                ListFxRevaluationRunsQuery(
                    context.organisationId,
                    context.actorId,
                    fiscalPeriodId,
                    page,
                    size,
                ),
            )
        val people =
            actors.people(
                context,
                AccountingPermissions.FX_REVALUATION_VIEW,
                result.items.flatMap { it.personIds() },
            )
        return apiPageOf(
            result.items.map { it.toResponse(people) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Reads one run with a page of its lines. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fx_revaluation.view')")
    @Operation(
        summary = "Get a revaluation run",
        description = "One run with a bounded page of the positions it considered.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Run",
            content = [
                Content(
                    schema = Schema(implementation = FxRevaluationRunDetailResponse::class),
                ),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Run not found in the tenant"),
    )
    fun get(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): FxRevaluationRunDetailResponse {
        val context = contexts.requireTenantContext()
        val detail =
            revaluations.getRun(
                GetFxRevaluationRunQuery(context.organisationId, context.actorId, id, page, size),
            )
        val view = AccountingPermissions.FX_REVALUATION_VIEW
        val accounts = references.accounts(context, view, detail.lines.items.map { it.accountId })
        return FxRevaluationRunDetailResponse(
            run = detail.run.toResponse(actors.people(context, view, detail.run.personIds())),
            lines = detail.lines.items.map { it.toResponse(accounts) },
            page = detail.lines.page,
            pageSize = detail.lines.pageSize,
            totalLines = detail.lines.totalItems,
        )
    }
}
