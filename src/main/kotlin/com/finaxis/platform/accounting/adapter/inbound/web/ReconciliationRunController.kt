package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReconciliationRunResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ResolveReconciliationRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ResolveReconciliationCommand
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * REST controller for signing off a reconciliation break (ADR 0051, issue #52).
 *
 * Tenant-wide and a SERIALIZABLE idempotent route, like the run. The caller is the ambient context;
 * the body carries only the reason, whose requirement, bound and `DENIED` audit the service owns.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_RECONCILIATION_RUNS, version = ApiPaths.VERSION)
@Tag(name = "Reconciliation", description = "Control-account reconciliation APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class ReconciliationRunController(
    private val contexts: AccountingContextLookup,
    private val reconciliation: ControlAccountReconciliationService,
) {
    /** Signs off a break after it was investigated and corrected through ordinary postings. */
    @PostMapping("/{id}/resolve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('reconciliation.resolve')")
    @Operation(
        summary = "Resolve a reconciliation break",
        description =
            "Marks a `BREAK` `RESOLVED` with a required reason of at most 500 characters. The " +
                "resolver is never the actor who ran the proof, and never a system actor. Only " +
                "the run row changes; the ledger was corrected, if it needed to be, by " +
                "ordinary postings that a later run proves.",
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
            description = "Break resolved",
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
            description =
                "Missing permission: reconciliation.resolve, or the caller ran the proof",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Run not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "The run is not a BREAK, or retries exhausted",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "A reason is missing or over 500 characters",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun resolve(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: ResolveReconciliationRequest?,
    ): ReconciliationRunResponse {
        val context = contexts.requireTenantContext()
        return reconciliation
            .resolve(
                ResolveReconciliationCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    runId = id,
                    reason = request?.reason.orEmpty(),
                ),
            ).toResponse()
    }
}
