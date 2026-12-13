package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.AddFiscalPeriodRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.CreateFiscalYearRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalPeriodResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalYearLayoutKind
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalYearLayoutRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.FiscalYearResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.requireConsistentFields
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.AddFiscalPeriodCommand
import com.finaxis.platform.accounting.application.CreateFiscalYearCommand
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalCalendarService
import com.finaxis.platform.accounting.application.ListFiscalYearsQuery
import com.finaxis.platform.accounting.application.MaterialiseFiscalYearCommand
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.ExplicitPeriod
import com.finaxis.platform.accounting.domain.FiscalYearLayout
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
import java.time.Month
import java.util.UUID

/**
 * REST controller for the fiscal calendar: years and the periods that divide them (ADR 0051,
 * issue #52). The caller is the ambient accounting context; every write is a SERIALIZABLE
 * idempotent route whose service joins the accounting boundary's transaction and reads its result
 * back through a gated read. The listings are small bounded configuration lists, so they use the
 * offset [ApiPage] the calendar's own pages already carry.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_FISCAL_YEARS, version = ApiPaths.VERSION)
@Tag(name = "Fiscal calendar", description = "Fiscal year and period creation APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass")
class FiscalCalendarController(
    private val contexts: AccountingContextLookup,
    private val calendar: FiscalCalendarService,
    private val queries: FiscalCalendarQueryService,
) {
    /** List fiscal years. */
    @GetMapping
    @PreAuthorize("hasAuthority('fiscal_period.view')")
    @Operation(
        summary = "List fiscal years",
        description =
            "Lists the tenant's fiscal years, newest first, one offset page at a time. Each " +
                "carries a " +
                "status derived from its periods.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Fiscal year page"),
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
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<FiscalYearResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.listYears(
                ListFiscalYearsQuery(context.organisationId, context.actorId, page, size),
            )
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Get fiscal year. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('fiscal_period.view')")
    @Operation(
        summary = "Get fiscal year",
        description =
            "Reads one fiscal year of the tenant with its derived status.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Fiscal year",
            content = [Content(schema = Schema(implementation = FiscalYearResponse::class))],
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
    ): FiscalYearResponse {
        val context = contexts.requireTenantContext()
        return queries.getYear(context.organisationId, id, context.actorId).toResponse()
    }

    /** Create fiscal year. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.open')")
    @Operation(
        summary = "Create fiscal year",
        description =
            "Creates a fiscal year from a layout: CALENDAR_MONTHS, WEEK_PATTERN and EXPLICIT " +
                "create the year with all its periods (each FUTURE); UNDIVIDED creates a year " +
                "with bounds and no periods, to be tiled with the add-period route. Each kind " +
                "accepts only its own " +
                "fields.",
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
            description = "Fiscal year created",
            content = [Content(schema = Schema(implementation = FiscalYearResponse::class))],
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
    fun create(
        @RequestBody @Valid request: CreateFiscalYearRequest,
    ): ResponseEntity<FiscalYearResponse> {
        val context = contexts.requireTenantContext()
        val layout = requireNotNull(request.layout)
        layout.requireConsistentFields()
        val id =
            if (layout.kind == FiscalYearLayoutKind.UNDIVIDED) {
                calendar.createYear(undivided(context, request, layout))
            } else {
                calendar.materialiseYear(materialised(context, request, layout)).fiscalYearId
            }
        val body = queries.getYear(context.organisationId, id, context.actorId).toResponse()
        return ResponseEntity
            .created(URI.create("${ApiPaths.ACCOUNTING_FISCAL_YEARS}/$id"))
            .body(body)
    }

    /** Add fiscal period. */
    @PostMapping("/{id}/periods")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('fiscal_period.open')")
    @Operation(
        summary = "Add fiscal period",
        description =
            "Appends one period to a year that is not fully divided. It must begin the day " +
                "after the " +
                "year's last period ends (or on the year's first day) and end inside the year.",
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
            description = "Period added",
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
    fun addPeriod(
        @PathVariable id: UUID,
        @RequestBody @Valid request: AddFiscalPeriodRequest,
    ): ResponseEntity<FiscalPeriodResponse> {
        val context = contexts.requireTenantContext()
        val added =
            calendar.addPeriod(
                AddFiscalPeriodCommand(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    fiscalYearId = id,
                    name = requireNotNull(request.name),
                    startDate = requireNotNull(request.startDate),
                    endDate = requireNotNull(request.endDate),
                ),
            )
        val body =
            queries
                .getPeriod(
                    context.organisationId,
                    added.key.fiscalPeriodId,
                    context.actorId,
                ).toResponse()
        return ResponseEntity
            .created(
                URI.create("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${added.key.fiscalPeriodId}"),
            ).body(body)
    }

    private fun undivided(
        context: AccountingContext,
        request: CreateFiscalYearRequest,
        layout: FiscalYearLayoutRequest,
    ) = CreateFiscalYearCommand(
        organisationId = context.organisationId,
        actorId = context.actorId,
        code = requireNotNull(request.code),
        name = requireNotNull(request.name),
        startDate = requireNotNull(layout.startDate),
        endDate = requireNotNull(layout.endDate),
    )

    private fun materialised(
        context: AccountingContext,
        request: CreateFiscalYearRequest,
        layout: FiscalYearLayoutRequest,
    ) = MaterialiseFiscalYearCommand(
        organisationId = context.organisationId,
        actorId = context.actorId,
        code = requireNotNull(request.code),
        name = requireNotNull(request.name),
        layout =
            when (layout.kind) {
                FiscalYearLayoutKind.CALENDAR_MONTHS -> {
                    FiscalYearLayout.CalendarMonths(
                        requireNotNull(layout.startYear),
                        Month.of(requireNotNull(layout.startMonth)),
                    )
                }

                FiscalYearLayoutKind.WEEK_PATTERN -> {
                    FiscalYearLayout.WeekPattern(
                        requireNotNull(layout.startDate),
                        requireNotNull(layout.pattern),
                        layout.fiftyThirdWeek ?: false,
                    )
                }

                else -> {
                    FiscalYearLayout.Explicit(
                        requireNotNull(layout.periods).map {
                            ExplicitPeriod(
                                requireNotNull(it.startDate),
                                requireNotNull(it.endDate),
                                it.name,
                            )
                        },
                    )
                }
            },
    )
}
