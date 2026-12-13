package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.AccountBalanceResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.reporting.AccountBalanceReadQuery
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.common.web.api.ApiProblem
import com.finaxis.platform.common.web.versioning.ApiPaths
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The one-account balance read (ADR 0053 decision 9): an account's balance as of the tenant's
 * business date, in the functional currency and in the account's own.
 *
 * Authorised like the reports, not like the chart: `accounting_report.view`, tenant-wide or at the
 * `branch_id` it names, decided by the service alone, so it carries no `@PreAuthorize` view gate
 * (ADR 0051 decision 9). It is a separate route from `GET /gl-accounts/{id}` on purpose: the chart
 * detail needs `gl_account.view`, which says nothing about who may see a balance.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_GL_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Accounting reports", description = "Trial balance, ledger and statement APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class AccountBalanceController(
    private val contexts: AccountingContextLookup,
    private val ledgerReports: LedgerReportingService,
) {
    /** One account's balance as of the business date, optionally of one branch. */
    @GetMapping("/{id}/balance")
    @Operation(
        summary = "Account balance",
        description =
            "The account's signed balance as of the tenant's business date, in the functional " +
                "currency and beside it in the account's own currency (equal for a " +
                "functional-currency account), both from one snapshot. Needs " +
                "`accounting_report.view`: tenant-wide without `branch_id`, at that branch with " +
                "one.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Account balance",
            content = [Content(schema = Schema(implementation = AccountBalanceResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Malformed identifier",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: accounting_report.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such account",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The organisation has no initialised business date " +
                    "(accounting.business_date_unavailable), or the read did not run in the " +
                    "snapshot isolation it requires",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "A branch that is not the tenant's",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun accountBalance(
        @Parameter(description = "The account whose balance is read.")
        @PathVariable
        id: UUID,
        @Parameter(description = BRANCH_DESCRIPTION)
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
    ): AccountBalanceResponse {
        val context = contexts.requireTenantContext()
        return ledgerReports
            .accountBalance(
                AccountBalanceReadQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    accountId = id,
                    branchId = branchId,
                ),
            ).toResponse()
    }

    private companion object {
        const val BRANCH_DESCRIPTION =
            "Only this branch. A branch-scoped caller must pass it, and needs " +
                "`accounting_report.view` at that branch."
    }
}
