package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.DailyBalanceRebuildResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.balances.DailyBalanceRebuildHistoryService
import com.finaxis.platform.accounting.application.balances.ListDailyBalanceRebuildsQuery
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.ApiProblem
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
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
import java.util.UUID

/**
 * REST controller for the daily-balance projection's rebuild history (ADR 0051, issue #52).
 *
 * History only: the rebuild itself has no route (ADR 0051 decision 11). Tenant-wide, read under
 * `reconciliation.view` by the gated service.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_DAILY_BALANCE_REBUILDS, version = ApiPaths.VERSION)
@Tag(name = "Reconciliation", description = "Control-account reconciliation APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class DailyBalanceRebuildController(
    private val contexts: AccountingContextLookup,
    private val rebuilds: DailyBalanceRebuildHistoryService,
    private val actors: RecordActorQueryService,
) {
    /** Reads why, by whom and over what an account's daily-balance projection was rebuilt. */
    @GetMapping
    @PreAuthorize("hasAuthority('reconciliation.view')")
    @Operation(
        summary = "List daily-balance rebuilds",
        description =
            "The operator rebuilds of one account's daily-balance projection, newest first, with " +
                "the reason given: history only, the rebuild itself has no route. Offset-paged " +
                "(`page` from 0, `size`), because it is bounded by the one account.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Rebuild history page"),
        ApiResponse(
            responseCode = "400",
            description = "Missing or malformed account, page or size out of range",
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: reconciliation.view",
        ),
    )
    fun dailyBalanceRebuilds(
        @RequestParam("account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<DailyBalanceRebuildResponse> {
        val context = contexts.requireTenantContext()
        val result =
            rebuilds.list(
                ListDailyBalanceRebuildsQuery(
                    organisationId = context.organisationId,
                    accountId = accountId,
                    actorId = context.actorId,
                    page = page,
                    pageSize = size,
                ),
            )
        val people =
            actors.people(
                context,
                AccountingPermissions.RECONCILIATION_VIEW,
                result.items.flatMap { it.personIds() },
            )
        return apiPageOf(
            result.items.map { it.toResponse(people) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }
}
