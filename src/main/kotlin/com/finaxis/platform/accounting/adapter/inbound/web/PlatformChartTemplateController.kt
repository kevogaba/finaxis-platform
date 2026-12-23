package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ChartTemplateAccountResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ChartTemplateResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReportingLineResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.template.ChartTemplateFilter
import com.finaxis.platform.accounting.application.template.PlatformChartTemplateQueryService
import com.finaxis.platform.accounting.application.template.PlatformReportingLineQuery
import com.finaxis.platform.accounting.domain.ChartTemplateStatus
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** The platform's reads of every pack's chart templates (#523). */
@RestController
@RequestMapping(ApiPaths.Routes.PLATFORM_CHART_TEMPLATES, version = ApiPaths.VERSION)
@Tag(name = "Platform chart templates", description = "Chart template reference data")
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformChartTemplateController(
    private val contexts: AccountingContextLookup,
    private val queries: PlatformChartTemplateQueryService,
) {
    /** Lists templates, optionally of one pack or in one status. */
    @GetMapping
    @PreAuthorize("hasAuthority('regulatory_pack.view')")
    @Operation(
        summary = "List chart templates of every pack",
        description = "By code and version, one offset page at a time.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Template page"),
        ApiResponse(responseCode = "400", description = "Invalid status, page or size"),
    )
    fun list(
        @RequestParam(name = "pack_id", required = false) packId: UUID?,
        @RequestParam(required = false) status: ChartTemplateStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ChartTemplateResponse> {
        val context = contexts.requirePlatformContext()
        val result =
            queries.templates(context.actorId, ChartTemplateFilter(packId, status), page, size)
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Reads one template. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('regulatory_pack.view')")
    @Operation(summary = "Get a chart template", description = "Reads one template.")
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Template"),
        ApiResponse(responseCode = "404", description = "Template not found"),
    )
    fun get(
        @PathVariable id: UUID,
    ): ChartTemplateResponse {
        val context = contexts.requirePlatformContext()
        return queries.template(context.actorId, id).toResponse()
    }

    /** Lists a template's accounts with every language. */
    @GetMapping("/{id}/accounts")
    @PreAuthorize("hasAuthority('regulatory_pack.view')")
    @Operation(
        summary = "List a chart template's accounts",
        description = "By sort order and code, with every language, one offset page at a time.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Account page"),
        ApiResponse(responseCode = "400", description = "Invalid page or size"),
        ApiResponse(responseCode = "404", description = "Template not found"),
    )
    fun accounts(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ChartTemplateAccountResponse> {
        val context = contexts.requirePlatformContext()
        val result = queries.accounts(context.actorId, id, page, size)
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }
}

/** The platform's read of a pack's reporting lines (#523). */
@RestController
@RequestMapping(ApiPaths.Routes.PLATFORM_REPORTING_LINES, version = ApiPaths.VERSION)
@Tag(name = "Platform chart templates", description = "Chart template reference data")
@SecurityRequirement(name = "bearer-key")
@Validated
class PlatformReportingLineController(
    private val contexts: AccountingContextLookup,
    private val queries: PlatformChartTemplateQueryService,
) {
    /** Lists the reporting lines of a pack in force on a date. */
    @GetMapping
    @PreAuthorize("hasAuthority('regulatory_pack.view')")
    @Operation(
        summary = "List a pack's reporting lines",
        description =
            "The lines in force on `as_of` (`dd-MM-yyyy`, today when omitted), one offset " +
                "page at a time.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Line page"),
        ApiResponse(responseCode = "400", description = "Invalid filter, date, page or size"),
    )
    @Suppress("LongParameterList")
    fun list(
        @RequestParam(name = "pack_id") packId: UUID,
        @RequestParam(required = false) scheme: ClassificationScheme?,
        @RequestParam(name = "statement_code", required = false) statementCode: String?,
        @RequestParam(name = "as_of", required = false) asOf: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ReportingLineResponse> {
        val context = contexts.requirePlatformContext()
        val query =
            PlatformReportingLineQuery(
                packId,
                scheme,
                statementCode,
                asOf?.let { parseQueryDate(it, "as_of") },
            )
        val result = queries.reportingLines(context.actorId, query, page, size)
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }
}
