package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReconciliationRunResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RunReconciliationRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ListReconciliationRunsQuery
import com.finaxis.platform.accounting.application.reconciliation.RunReconciliationCommand
import com.finaxis.platform.common.web.api.ApiKeysetPage
import com.finaxis.platform.common.web.api.ApiProblem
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
 * REST controller for running a control-account reconciliation and listing its runs (ADR 0051,
 * issue #52).
 *
 * **The tolerance is policy, never input** (ADR 0046): the run body names an as-of date and an
 * optional branch, and the response reports the tolerance the deployment applied, read-only.
 * **Both routes are tenant-wide** (ADR 0051 decision 9): reconciliation is configuration-level
 * evidence, not a branch's own data. The caller is the ambient context, never the body. The run is
 * a SERIALIZABLE idempotent route whose service joins the transaction the accounting boundary
 * opened: a replayed key returns the stored answer and records no second run.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_CONTROL_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Reconciliation", description = "Control-account reconciliation APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class ControlAccountReconciliationController(
    private val contexts: AccountingContextLookup,
    private val reconciliation: ControlAccountReconciliationService,
) {
    /** Proves one control account and records the evidence, matched or broken. */
    @PostMapping("/{id}/reconciliation-runs")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('reconciliation.run')")
    @Operation(
        summary = "Run a control-account reconciliation",
        description =
            "Compares the control account's general-ledger balance with the owning module's " +
                "sub-ledger aggregate as of `as_of_date` (not after the business date), " +
                "tenant-wide or for one `branch_id`, and records the evidence: `MATCHED` or " +
                "`BREAK`. A run " +
                "never changes a journal. The tolerance is the deployment's policy " +
                "(`finaxis.accounting.reconciliation-tolerance`, zero by default) and is " +
                "reported on the run; the body cannot name one.",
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
            content = [Content(schema = Schema(implementation = ReconciliationRunResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request, or a field the contract does not have",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: reconciliation.run",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "No business date or functional currency, or retries exhausted",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "Not a control account, a future date, an unknown branch, or a provider answer " +
                    "outside its contract",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun run(
        @PathVariable id: UUID,
        @RequestBody @Valid request: RunReconciliationRequest,
    ): ResponseEntity<ReconciliationRunResponse> {
        val context = contexts.requireTenantContext()
        val run =
            reconciliation.run(
                RunReconciliationCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    accountId = id,
                    asOfDate = requireNotNull(request.asOfDate),
                    branchId = request.branchId,
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(run.toResponse())
    }

    /** Lists the runs of one control account, newest first. */
    @GetMapping("/{id}/reconciliation-runs")
    @PreAuthorize("hasAuthority('reconciliation.view')")
    @Operation(
        summary = "List reconciliation runs",
        description =
            "Lists the account's runs, newest first, one keyset page at a time. `cursor` is " +
                "the `next_cursor` of the previous page, the last run id returned; omit it for " +
                "the first page. `size` defaults to and is capped by the platform's pagination " +
                "properties.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Run page"),
        ApiResponse(
            responseCode = "400",
            description = "Invalid cursor or page size",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: reconciliation.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Account not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun runs(
        @PathVariable id: UUID,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) size: Int?,
    ): ApiKeysetPage<ReconciliationRunResponse> {
        val context = contexts.requireTenantContext()
        val page =
            reconciliation.listRuns(
                ListReconciliationRunsQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    accountId = id,
                    pageSize = size,
                    cursor = parseUuidCursor(cursor),
                ),
            )
        return ApiKeysetPage(
            items = page.items.map { it.toResponse() },
            nextCursor = page.nextCursor?.toString(),
            pageSize = page.pageSize,
        )
    }
}
