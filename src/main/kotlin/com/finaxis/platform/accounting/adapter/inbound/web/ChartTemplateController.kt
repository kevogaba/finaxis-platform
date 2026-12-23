package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ChartTemplateAccountResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ChartTemplateResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.template.ChartTemplatePageQuery
import com.finaxis.platform.accounting.application.template.ChartTemplateQueryService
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

/** REST controller for the chart templates of the tenant's pack (#523). */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_CHART_TEMPLATES, version = ApiPaths.VERSION)
@Tag(name = "Chart templates", description = "Chart-of-accounts template APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class ChartTemplateController(
    private val contexts: AccountingContextLookup,
    private val queries: ChartTemplateQueryService,
) {
    /** Lists the templates the tenant may adopt. */
    @GetMapping
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "List chart templates",
        description =
            "The active, effective templates of the tenant's regulatory pack, one offset page " +
                "at a time. Empty when no pack is in force or it has no template.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Template page"),
        ApiResponse(responseCode = "400", description = "Invalid page or size"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ChartTemplateResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.offered(
                ChartTemplatePageQuery(context.organisationId, context.actorId, page, size),
            )
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Previews the accounts of one template. */
    @GetMapping("/{id}/accounts")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "Preview a chart template",
        description =
            "The accounts an adoption would create, named in `language_code`, by sort order " +
                "and code, one offset page at a time.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Account page"),
        ApiResponse(responseCode = "400", description = "Invalid page, size or language"),
        ApiResponse(responseCode = "404", description = "Template not offered to the tenant"),
        ApiResponse(responseCode = "422", description = "Not available in that language"),
    )
    fun accounts(
        @PathVariable id: UUID,
        @RequestParam(name = "language_code") languageCode: String,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ChartTemplateAccountResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.preview(
                ChartTemplatePageQuery(context.organisationId, context.actorId, page, size),
                id,
                languageCode,
            )
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }
}
