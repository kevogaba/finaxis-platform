package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.PendingAccountingApprovalCountResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PendingAccountingApprovalResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.approvals.AccountingApprovalQueryService
import com.finaxis.platform.accounting.application.approvals.AccountingApprovalType
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * REST controller for what awaits an accounting approval by the caller (ADR 0038, amended).
 *
 * There is deliberately no `@PreAuthorize`: any one of eleven approve permissions opens the list,
 * so [AccountingApprovalQueryService] decides which types the caller sees and refuses who holds
 * none.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_APPROVALS, version = ApiPaths.VERSION)
@Tag(name = "Accounting approvals", description = "What awaits an accounting approval")
@SecurityRequirement(name = "bearer-key")
@Validated
class AccountingApprovalController(
    private val contexts: AccountingContextLookup,
    private val approvals: AccountingApprovalQueryService,
) {
    /** Lists the records awaiting the caller's decision. */
    @GetMapping
    @Operation(
        summary = "List pending accounting approvals",
        description =
            "Every accounting record awaiting approval that the caller may approve, oldest " +
                "submission first, optionally of one `type`. The caller's own records (made or " +
                "last submitted by them) are left out. An approval limit, another branch or " +
                "having approved the tolerance being replaced can still refuse the approval, " +
                "which is taken on the record's own route.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Approval page"),
        ApiResponse(responseCode = "400", description = "Unknown type, or page or size invalid"),
        ApiResponse(
            responseCode = "403",
            description = "The caller may approve none of the types, or not the one asked for",
        ),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) type: AccountingApprovalType?,
    ): ApiPage<PendingAccountingApprovalResponse> {
        val context = contexts.requireTenantContext()
        val result = approvals.list(context.organisationId, context.actorId, type, page, size)
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Counts the records awaiting the caller's decision. */
    @GetMapping("/pending-count")
    @Operation(
        summary = "Count pending accounting approvals",
        description =
            "The number of records the list holds, in all and by type. A type the caller may " +
                "not approve is absent.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Approval counts",
            content = [
                Content(
                    schema =
                        Schema(implementation = PendingAccountingApprovalCountResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller may approve none of the types",
        ),
    )
    fun pendingCount(): PendingAccountingApprovalCountResponse {
        val context = contexts.requireTenantContext()
        val byType = approvals.pendingCounts(context.organisationId, context.actorId)
        return PendingAccountingApprovalCountResponse(byType.values.sum(), byType)
    }
}
