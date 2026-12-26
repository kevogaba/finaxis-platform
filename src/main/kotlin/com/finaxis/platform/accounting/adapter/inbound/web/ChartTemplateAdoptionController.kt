package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ChartTemplateAdoptionReasonRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ChartTemplateAdoptionResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RequestChartTemplateAdoptionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.template.ChartTemplateAdoptionService
import com.finaxis.platform.accounting.application.template.ChartTemplatePageQuery
import com.finaxis.platform.accounting.application.template.ChartTemplateQueryService
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionStatus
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
 * REST controller for the adoption of a chart template (#523, ADR 0061 D8): one person requests
 * it, a second approves it and the approval creates the whole chart, and only the requester
 * withdraws. Each mutation is a SERIALIZABLE idempotent route whose service joins the
 * transaction the accounting boundary opened. The services check the permission codes and the
 * second-person rules; the `@PreAuthorize` here is the coarse gate only.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_CHART_TEMPLATE_ADOPTIONS, version = ApiPaths.VERSION)
@Tag(name = "Chart templates", description = "Chart-of-accounts template APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass")
class ChartTemplateAdoptionController(
    private val contexts: AccountingContextLookup,
    private val adoptions: ChartTemplateAdoptionService,
    private val queries: ChartTemplateQueryService,
    private val actors: RecordActorQueryService,
) {
    /** Lists the tenant's adoptions. */
    @GetMapping
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "List chart template adoptions",
        description =
            "The tenant's adoption requests, newest first, one offset page at a time, " +
                "optionally only those in one `status`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Adoption page"),
        ApiResponse(responseCode = "400", description = "Invalid status, page or size"),
    )
    fun list(
        @RequestParam(required = false) status: ChartTemplateAdoptionStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ChartTemplateAdoptionResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.adoptions(
                ChartTemplatePageQuery(context.organisationId, context.actorId, page, size),
                status,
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

    /** Reads one adoption. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(summary = "Get chart template adoption", description = "Reads one adoption.")
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Adoption",
            content = [
                Content(schema = Schema(implementation = ChartTemplateAdoptionResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Adoption not found in the tenant"),
    )
    fun get(
        @PathVariable id: UUID,
    ): ChartTemplateAdoptionResponse {
        val context = contexts.requireTenantContext()
        val record = queries.adoption(context.organisationId, id, context.actorId)
        return record.toResponse(
            actors.people(context, AccountingPermissions.GL_ACCOUNT_VIEW, record.personIds()),
        )
    }

    /** Requests the adoption of a template. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('chart_template.adopt')")
    @Operation(
        summary = "Request a chart template adoption",
        description =
            "Requests a template of the tenant's pack in one language. Nothing is created " +
                "until a second person approves. Materialise the fiscal calendar first: a " +
                "tenant with approved accounts and no fiscal year cannot advance its business " +
                "date.",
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
            description = "Adoption requested",
            content = [
                Content(schema = Schema(implementation = ChartTemplateAdoptionResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Template not found"),
        ApiResponse(
            responseCode = "409",
            description =
                "No pack, template not active or too large, chart not empty, or a " +
                    "request exists",
        ),
        ApiResponse(
            responseCode = "422",
            description = "Template of another pack, or language not available",
        ),
    )
    fun request(
        @RequestBody @Valid request: RequestChartTemplateAdoptionRequest,
    ): ResponseEntity<ChartTemplateAdoptionResponse> {
        val context = contexts.requireTenantContext()
        val requested =
            adoptions.request(
                context.organisationId,
                context.actorId,
                requireNotNull(request.chartTemplateId),
                requireNotNull(request.languageCode),
            )
        val location = "${ApiPaths.ACCOUNTING_CHART_TEMPLATE_ADOPTIONS}/${requested.id}"
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create(location))
            .body(requested.toResponse())
    }

    /** Approves an adoption, which creates the chart. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('chart_template.approve')")
    @Operation(
        summary = "Approve a chart template adoption",
        description =
            "Creates, classifies, submits and approves every account of the template in one " +
                "transaction, parents first; any refusal leaves none. The requester cannot " +
                "approve. Materialise the fiscal calendar first: a tenant with approved " +
                "accounts and no fiscal year cannot advance its business date.",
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
            description = "Chart created",
            content = [
                Content(schema = Schema(implementation = ChartTemplateAdoptionResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Adoption not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description = "Already decided, chart not empty, or the template or a line is refused",
        ),
        ApiResponse(
            responseCode = "422",
            description = "An account is unclassified, or the language is not available",
        ),
    )
    fun approve(
        @PathVariable id: UUID,
    ): ChartTemplateAdoptionResponse {
        val context = contexts.requireTenantContext()
        return adoptions.approve(context.organisationId, context.actorId, id).toResponse()
    }

    /** Rejects a pending adoption. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('chart_template.approve')")
    @Operation(
        summary = "Reject a chart template adoption",
        description =
            "Rejects a pending request with a reason, kept on the row and never in the audit " +
                "trail. The requester cannot reject.",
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
            description = "Adoption rejected",
            content = [
                Content(schema = Schema(implementation = ChartTemplateAdoptionResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Adoption not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The adoption was already decided"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: ChartTemplateAdoptionReasonRequest?,
    ): ChartTemplateAdoptionResponse {
        val context = contexts.requireTenantContext()
        return adoptions
            .reject(context.organisationId, context.actorId, id, request?.reason)
            .toResponse()
    }

    /** Withdraws a pending adoption. */
    @PostMapping("/{id}/withdraw")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('chart_template.adopt')")
    @Operation(
        summary = "Withdraw a chart template adoption",
        description = "Withdraws a pending request. Only its requester may.",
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
            description = "Adoption withdrawn",
            content = [
                Content(schema = Schema(implementation = ChartTemplateAdoptionResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Adoption not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The adoption was already decided"),
    )
    fun withdraw(
        @PathVariable id: UUID,
    ): ChartTemplateAdoptionResponse {
        val context = contexts.requireTenantContext()
        return adoptions.withdraw(context.organisationId, context.actorId, id).toResponse()
    }
}
