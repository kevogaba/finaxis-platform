package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ClassificationRequirementsResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.IncompleteAccountResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReportingLineResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.classification.ClassificationQueryService
import com.finaxis.platform.accounting.application.classification.ListIncompleteAccountsQuery
import com.finaxis.platform.accounting.application.classification.ListReportingLinesQuery
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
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
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * REST controller for the reads of classification (#521): the reporting lines of the tenant's
 * pack, what it requires, and the accounts that lack a line. A tenant with no pack in force gets
 * empty pages.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_CLASSIFICATIONS, version = ApiPaths.VERSION)
@Tag(name = "Account classification", description = "Reporting-line classification APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class ClassificationController(
    private val contexts: AccountingContextLookup,
    private val queries: ClassificationQueryService,
) {
    /** Lists the reporting lines of the tenant's pack in force. */
    @GetMapping("/reporting-lines")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "List reporting lines",
        description =
            "The lines of the pack in force, by scheme, statement code, sort order and code, one " +
                "offset page at a time.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Line page"),
        ApiResponse(responseCode = "400", description = "Invalid scheme, page or size"),
    )
    fun lines(
        @RequestParam(required = false) scheme: ClassificationScheme?,
        @RequestParam(name = "statement_code", required = false) statementCode: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ReportingLineResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.lines(
                ListReportingLinesQuery(
                    context.organisationId,
                    context.actorId,
                    scheme,
                    statementCode,
                    page,
                    size,
                ),
            )
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** What the tenant's pack requires. */
    @GetMapping("/requirements")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "Get classification requirements",
        description = "Whether a pack is in force and the schemes it requires.",
    )
    @ApiResponses(ApiResponse(responseCode = "200", description = "Requirements"))
    fun requirements(): ClassificationRequirementsResponse {
        val context = contexts.requireTenantContext()
        return queries.requirements(context.organisationId, context.actorId).toResponse()
    }

    /** Lists the accounts that lack a line. */
    @GetMapping("/incomplete")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "List unclassified accounts",
        description =
            "Postable active and inactive accounts, by code, that lack a line of the pack in " +
                "force: under `scheme` whether or not it is required, else under the required " +
                "schemes.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Account page"),
        ApiResponse(responseCode = "400", description = "Invalid scheme, page or size"),
    )
    fun incomplete(
        @RequestParam(required = false) scheme: ClassificationScheme?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<IncompleteAccountResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.incomplete(
                ListIncompleteAccountsQuery(
                    context.organisationId,
                    context.actorId,
                    scheme,
                    page,
                    size,
                ),
            )
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }
}
