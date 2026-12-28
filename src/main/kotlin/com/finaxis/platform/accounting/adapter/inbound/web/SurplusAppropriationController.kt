package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.AmendSurplusAppropriationRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.AppropriationReasonRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.CreateSurplusAppropriationRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostedJournalResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RecordVersionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReverseSurplusAppropriationRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.SurplusAppropriationResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.accounts
import com.finaxis.platform.accounting.adapter.inbound.web.dto.journals
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toInput
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordReferenceQueryService
import com.finaxis.platform.accounting.application.appropriation.AppropriationPostingService
import com.finaxis.platform.accounting.application.appropriation.AppropriationPreparationService
import com.finaxis.platform.accounting.application.appropriation.AppropriationQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AppropriationStatus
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
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * REST controller for surplus appropriations (#524, ADR 0061 D11): after the AGM one person
 * prepares the appropriation of a year's surplus and a second approves it, which posts it.
 *
 * The caller is the ambient accounting context, never the body. Each mutation is an idempotent
 * SERIALIZABLE route, whose service joins the transaction the accounting boundary opened; reads
 * go through [AppropriationQueryService]'s gated methods. The `@PreAuthorize` here is the coarse
 * gate only: the services check the permission codes, the maker and checker rules and the limits.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_SURPLUS_APPROPRIATIONS, version = ApiPaths.VERSION)
@Tag(name = "Surplus appropriations", description = "Surplus appropriation APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass", "TooManyFunctions")
class SurplusAppropriationController(
    private val contexts: AccountingContextLookup,
    private val queries: AppropriationQueryService,
    private val preparation: AppropriationPreparationService,
    private val posting: AppropriationPostingService,
    private val actors: RecordActorQueryService,
    private val references: RecordReferenceQueryService,
) {
    /** Lists the tenant's appropriations, newest first, optionally of one status. */
    @GetMapping
    @PreAuthorize("hasAuthority('appropriation.view')")
    @Operation(
        summary = "List surplus appropriations",
        description = "The tenant's appropriations, newest first, without their lines.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Appropriation page"),
        ApiResponse(responseCode = "400", description = "Invalid status, page or size"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) status: AppropriationStatus?,
    ): ApiPage<SurplusAppropriationResponse> {
        val context = contexts.requireTenantContext()
        val result = queries.list(context.organisationId, context.actorId, status, page, size)
        val people =
            actors.people(
                context,
                AccountingPermissions.APPROPRIATION_VIEW,
                result.items.flatMap { it.personIds() },
            )
        return apiPageOf(
            result.items.map { it.toResponse(withLines = false, people = people) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Reads one appropriation with its lines. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('appropriation.view')")
    @Operation(summary = "Get surplus appropriation", description = "Reads one with its lines.")
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Appropriation",
            content = [
                Content(schema = Schema(implementation = SurplusAppropriationResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Appropriation not found in the tenant"),
    )
    fun get(
        @PathVariable id: UUID,
    ): SurplusAppropriationResponse {
        val context = contexts.requireTenantContext()
        val record = queries.get(context.organisationId, context.actorId, id)
        val view = AccountingPermissions.APPROPRIATION_VIEW
        return record.toResponse(
            journal = references.journals(context, view, record.postingRequestId).firstOrNull(),
            people = actors.people(context, view, record.personIds()),
            accounts = references.accounts(context, view, record.lines.map { it.accountId }),
            limits = queries.limits(context.actorId, record),
        )
    }

    /** Prepares a draft. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('appropriation.prepare')")
    @Operation(
        summary = "Prepare a surplus appropriation",
        description =
            "Creates a draft that appropriates the surplus of the year ending " +
                "`year_end_date`. For `LEDGER` the surplus is read from the year-end close; " +
                "`DECLARED` is only for a year on or before the opening balances.",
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
            description = "Draft prepared",
            content = [
                Content(
                    schema = Schema(implementation = SurplusAppropriationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "The year is not closed",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The dates, lines or source are refused",
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateSurplusAppropriationRequest,
    ): ResponseEntity<SurplusAppropriationResponse> {
        val context = contexts.requireTenantContext()
        val created = preparation.create(context, request.toInput())
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create("${ApiPaths.ACCOUNTING_SURPLUS_APPROPRIATIONS}/${created.id}"))
            .body(created.toResponse())
    }

    /** Replaces a draft whole. */
    @PutMapping("/{id}")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('appropriation.prepare')")
    @Operation(
        summary = "Replace a surplus appropriation draft",
        description =
            "Replaces a DRAFT by its maker only. `row_version` must be the current one.",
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
            description = "Draft replaced",
            content = [
                Content(
                    schema = Schema(implementation = SurplusAppropriationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Appropriation not found in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft, or changed since it was read",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The dates, lines or source are refused",
        ),
    )
    fun amend(
        @PathVariable id: UUID,
        @RequestBody @Valid request: AmendSurplusAppropriationRequest,
    ): SurplusAppropriationResponse {
        val context = contexts.requireTenantContext()
        return preparation
            .amend(context, id, request.toInput(), requireNotNull(request.rowVersion))
            .toResponse()
    }

    /** Submits a draft for a checker. */
    @PostMapping("/{id}/submit")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('appropriation.prepare')")
    @Operation(
        summary = "Submit a surplus appropriation",
        description =
            "Submits a DRAFT by its maker once the statutory minimum, the retained earnings " +
                "and the year allow it.",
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
            description = "Appropriation submitted",
            content = [
                Content(
                    schema = Schema(implementation = SurplusAppropriationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Appropriation not found in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft, or refused by a rule",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A rule refuses it",
        ),
    )
    fun submit(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: RecordVersionRequest?,
    ): SurplusAppropriationResponse {
        val context = contexts.requireTenantContext()
        return preparation.submit(context, id, request?.rowVersion).toResponse()
    }

    /** Withdraws a draft. Only its maker may. */
    @PostMapping("/{id}/cancel")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('appropriation.prepare')")
    @Operation(
        summary = "Cancel a surplus appropriation draft",
        description =
            "Withdraws a DRAFT by its maker, with an optional reason.",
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
            description = "Draft cancelled",
            content = [
                Content(
                    schema = Schema(implementation = SurplusAppropriationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Appropriation not found in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft",
        ),
    )
    fun cancel(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: AppropriationReasonRequest?,
    ): SurplusAppropriationResponse {
        val context = contexts.requireTenantContext()
        return preparation.cancel(context, id, request?.reason).toResponse()
    }

    /** Cancels a draft whose maker can no longer act (break-glass). */
    @PostMapping("/{id}/cancel-stranded")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('accounting_draft.cancel')")
    @Operation(
        summary = "Cancel a stranded surplus appropriation draft",
        description =
            "An administrator's break-glass cancellation of a DRAFT whose maker has left, with a " +
                "mandatory reason. Also requires `appropriation.view`.",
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
            description = "Draft cancelled",
            content = [
                Content(schema = Schema(implementation = SurplusAppropriationResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Appropriation not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not a draft"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun cancelStranded(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: AppropriationReasonRequest?,
    ): SurplusAppropriationResponse {
        val context = contexts.requireTenantContext()
        return preparation.cancelStranded(context, id, request?.reason.orEmpty()).toResponse()
    }

    /** Approves a pending appropriation and posts its journal. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('appropriation.approve')")
    @Operation(
        summary = "Approve a surplus appropriation",
        description =
            "Posts one head-office `APPROPRIATION` journal out of retained earnings. The " +
                "maker and the submitter may not approve; every rule is applied again.",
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
            description = "Appropriation posted, with its journal",
            content = [
                Content(
                    schema = Schema(implementation = SurplusAppropriationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Own appropriation or over the limit",
        ),
        ApiResponse(
            responseCode = "404",
            description = "Appropriation not found in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not pending, or refused by a rule",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A rule refuses it",
        ),
    )
    fun approve(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: AppropriationReasonRequest?,
    ): SurplusAppropriationResponse {
        val context = contexts.requireTenantContext()
        val result = posting.approve(context, id, request?.reason, request?.rowVersion)
        return result.appropriation.toResponse(journal = journalOf(result.receipt))
    }

    /** Rejects a pending appropriation back to draft. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('appropriation.approve')")
    @Operation(
        summary = "Reject a surplus appropriation",
        description =
            "Returns a pending appropriation to draft with a reason. The maker and the " +
                "submitter may not reject it.",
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
            description = "Appropriation returned to draft",
            content = [
                Content(
                    schema = Schema(implementation = SurplusAppropriationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Appropriation not found in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not pending",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or too long",
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: AppropriationReasonRequest?,
    ): SurplusAppropriationResponse {
        val context = contexts.requireTenantContext()
        return posting
            .reject(context, id, request?.reason.orEmpty(), request?.rowVersion)
            .toResponse()
    }

    /** Reverses a posted appropriation. */
    @PostMapping("/{id}/reverse")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('journal.reverse')")
    @Operation(
        summary = "Reverse a surplus appropriation",
        description =
            "Mirrors the journal, with a reason. Its maker, submitter and approver may not " +
                "reverse it, and the reversal is never dated before the original.",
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
            description = "Appropriation reversed, with the reversal journal",
            content = [
                Content(
                    schema = Schema(implementation = SurplusAppropriationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Own appropriation or over the limit",
        ),
        ApiResponse(
            responseCode = "404",
            description = "Appropriation not found in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not posted",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or the date is refused",
        ),
    )
    fun reverse(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: ReverseSurplusAppropriationRequest?,
    ): SurplusAppropriationResponse {
        val context = contexts.requireTenantContext()
        val result =
            posting.reverse(context, id, request?.reason.orEmpty(), request?.postingDate)
        return result.appropriation.toResponse(journal = journalOf(result.receipt))
    }

    /** The one head-office journal the act wrote. */
    private fun journalOf(receipt: PostingReceipt): PostedJournalResponse {
        val journal = receipt.journals.single()
        return PostedJournalResponse(
            journalEntryId = journal.journalEntryId,
            entryNumber = journal.entryNumber.toString(),
            branchId = journal.branchId,
        )
    }
}
