package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ClassificationDetailResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ClassificationResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReplaceClassificationsRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toDomain
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.classification.ClassificationQueryService
import com.finaxis.platform.accounting.application.classification.ClassifyGlAccountCommand
import com.finaxis.platform.accounting.application.classification.GlAccountClassificationService
import com.finaxis.platform.accounting.application.classification.ListAccountClassificationsQuery
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * REST controller for an account's classifications (#521): which reporting line of the tenant's
 * pack it sits on, under each scheme and return form. The set is replaced as a whole. The service
 * owns the rules; the `@PreAuthorize` here is the coarse gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_GL_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Account classification", description = "Reporting-line classification APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class GlAccountClassificationController(
    private val contexts: AccountingContextLookup,
    private val classifications: GlAccountClassificationService,
    private val queries: ClassificationQueryService,
) {
    /** Lists an account's classifications, one page at a time. */
    @GetMapping("/{id}/classifications")
    @PreAuthorize("hasAuthority('gl_account.view')")
    @Operation(
        summary = "List an account's classifications",
        description =
            "The account's reporting lines by scheme and statement code, one offset page at a " +
                "time. `in_force` is false for a line that is not of the pack in force today.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Classification page"),
        ApiResponse(responseCode = "400", description = "Invalid page or size"),
        ApiResponse(responseCode = "404", description = "Account not found in the tenant"),
    )
    fun list(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ClassificationDetailResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.classificationsOf(
                ListAccountClassificationsQuery(
                    context.organisationId,
                    id,
                    context.actorId,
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

    /** Replaces an account's classifications. */
    @PutMapping("/{id}/classifications")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('gl_account.update')")
    @Operation(
        summary = "Replace an account's classifications",
        description =
            "Replaces the whole set. A draft is classified by its author; an active or inactive " +
                "account in a single step, and it must keep every scheme its pack requires. Give " +
                "`expected_reporting_line_ids`, the lines the account was read with, not to " +
                "overwrite what somebody else saved since.",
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
        ApiResponse(responseCode = "200", description = "The new set"),
        ApiResponse(responseCode = "404", description = "Account not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description =
                "The account is submitted or cancelled, a set is given with no pack in force, or " +
                    "the account's lines are no longer the expected ones",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A line is not the pack's, a scheme does not apply, a scheme and statement " +
                    "code is repeated, or a required scheme is missing",
        ),
    )
    fun replace(
        @PathVariable id: UUID,
        @RequestBody @Valid request: ReplaceClassificationsRequest,
    ): List<ClassificationResponse> {
        val context = contexts.requireTenantContext()
        return classifications
            .classify(
                ClassifyGlAccountCommand(
                    context.organisationId,
                    context.actorId,
                    id,
                    request.toDomain(),
                    request.expectedReportingLineIds?.toSet(),
                ),
            ).map { it.toResponse() }
    }
}
