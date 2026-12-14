package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.AmendManualJournalRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.CreateManualJournalRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ManualJournalApprovalResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ManualJournalResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ManualJournalRevisionResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ManualJournalSummaryResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ManualJournalTransitionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toLines
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toPatch
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toSummaryResponse
import com.finaxis.platform.accounting.application.manual.AmendManualJournalCommand
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ListManualJournalRevisionsQuery
import com.finaxis.platform.accounting.application.manual.ListManualJournalsQuery
import com.finaxis.platform.accounting.application.manual.ManualJournalDraftContent
import com.finaxis.platform.accounting.application.manual.ManualJournalDraftPatchService
import com.finaxis.platform.accounting.application.manual.ManualJournalQueryService
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.manual.PatchManualJournalCommand
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiKeysetPage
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
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * REST controller for manual journals: the draft, its amendment, the maker-checker lifecycle and
 * the approval that posts it (ADR 0051, issue #52).
 *
 * The caller is the ambient accounting context, never the body. Each mutation is a SERIALIZABLE
 * idempotent route whose service joins the transaction the accounting boundary opened and reads
 * the draft back through the gated [ManualJournalService.get]. Approval calls
 * [ManualJournalService.approveInTransaction], never the self-opening `approve`, which would
 * refuse to nest in that transaction; a replay of the key returns the stored response, so the
 * journal is posted once.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_MANUAL_JOURNALS, version = ApiPaths.VERSION)
@Tag(name = "Manual journals", description = "Manual-journal APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass", "TooManyFunctions")
class ManualJournalController(
    private val contexts: AccountingContextLookup,
    private val journals: ManualJournalService,
    private val drafts: ManualJournalDraftPatchService,
    private val queries: ManualJournalQueryService,
) {
    /** Lists the tenant's manual journals. */
    @GetMapping
    @PreAuthorize("hasAuthority('journal.view')")
    @Operation(
        summary = "List manual journals",
        description =
            "Lists the tenant's manual journals, newest first, one keyset page at a time " +
                "(`cursor` is the `next_cursor` of the previous page), optionally only those in " +
                "one `status` and/or whose `posting_date` lies within `from`..`to` " +
                "(`dd-MM-yyyy`, inclusive, either bound alone). A date filter excludes drafts " +
                "with no posting date.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Manual-journal page",
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid cursor, status, date or page size",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "`to` is before `from` (`accounting.report_range_invalid`)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: journal.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun list(
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) status: ManualJournalStatus?,
        @Parameter(
            description =
                "Earliest `posting_date`, inclusive, as dd-MM-yyyy. A draft with no posting " +
                    "date is excluded when `from` or `to` is given.",
            example = "15-01-2027",
        )
        @RequestParam(required = false)
        from: String?,
        @Parameter(
            description = "Latest `posting_date`, inclusive, as dd-MM-yyyy.",
            example = "31-01-2027",
        )
        @RequestParam(required = false)
        to: String?,
    ): ApiKeysetPage<ManualJournalSummaryResponse> {
        val context = contexts.requireTenantContext()
        val result =
            queries.list(
                ListManualJournalsQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    status = status,
                    beforeId = parseUuidCursor(cursor),
                    pageSize = size,
                    fromDate = from?.let { parseQueryDate(it, "from") },
                    toDate = to?.let { parseQueryDate(it, "to") },
                ),
            )
        return ApiKeysetPage(
            items = result.items.map { it.toSummaryResponse() },
            nextCursor = result.nextId?.toString(),
            pageSize = result.pageSize,
        )
    }

    /** Reads one manual journal with its lines. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('journal.view')")
    @Operation(
        summary = "Get manual journal",
        description = "Reads one manual journal of the tenant with its lines, from one snapshot.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Manual journal",
            content = [Content(schema = Schema(implementation = ManualJournalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Manual journal not found in the tenant",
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
    ): ManualJournalResponse {
        val context = contexts.requireTenantContext()
        return detail(context.organisationId, id, context.actorId)
    }

    /** Lists the versions an amendment replaced. */
    @GetMapping("/{id}/revisions")
    @PreAuthorize("hasAuthority('journal.view')")
    @Operation(
        summary = "List manual-journal revisions",
        description =
            "Lists the versions of a draft that amendments replaced, oldest first, with their " +
                "lines: what the draft said before, which the current version cannot show. " +
                "A draft never amended has an empty page.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Revision page",
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: journal.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Manual journal not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Page or size out of range",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun revisions(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<ManualJournalRevisionResponse> {
        val context = contexts.requireTenantContext()
        val result =
            journals.revisions(
                ListManualJournalRevisionsQuery(
                    organisationId = context.organisationId,
                    journalId = id,
                    actorId = context.actorId,
                    page = page,
                    pageSize = size,
                ),
            )
        return apiPageOf(
            result.items.map { it.toResponse() },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Creates a draft manual journal. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('journal.create_manual')")
    @Operation(
        summary = "Create manual journal",
        description =
            "Creates a DRAFT manual journal with its lines. The caller is its maker. Amounts " +
                "are plain " +
                "decimal strings; lines are numbered by position; debits must equal credits.",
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
            description = "Manual journal created",
            content = [Content(schema = Schema(implementation = ManualJournalResponse::class))],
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
            responseCode = "422",
            description = "Refused by a manual-journal rule",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun create(
        @RequestBody @Valid request: CreateManualJournalRequest,
    ): ResponseEntity<ManualJournalResponse> {
        val context = contexts.requireTenantContext()
        val created =
            journals.create(
                CreateManualJournalCommand(
                    context = context,
                    content =
                        ManualJournalDraftContent(
                            title = requireNotNull(request.title),
                            externalReference = request.externalReference,
                            narrative = requireNotNull(request.narrative),
                            branchId = request.branchId,
                            transactionDate = request.transactionDate,
                            valueDate = request.valueDate,
                            postingDate = request.postingDate,
                            lines = requireNotNull(request.lines).toLines(),
                        ),
                ),
            )
        val body = detail(context.organisationId, created.id, context.actorId)
        return ResponseEntity
            .created(URI.create("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${created.id}"))
            .body(body)
    }

    /** Amends a draft. */
    @PatchMapping("/{id}")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('journal.create_manual')")
    @Operation(
        summary = "Update manual journal",
        description =
            "Amends a DRAFT manual journal by its maker only. `row_version` is required and " +
                "must be the draft's current one, or the amendment is refused as stale. Absent " +
                "fields are unchanged; `lines` replaces the whole line set; an explicit null " +
                "clears `external_reference`, `branch_id` and the three dates, and is refused " +
                "for other fields. The replaced version is kept and readable under `/revisions`.",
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
            description = "Manual journal amended",
            content = [Content(schema = Schema(implementation = ManualJournalResponse::class))],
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
            description = "Manual journal not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition or stale view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Refused by a manual-journal rule",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun update(
        @PathVariable id: UUID,
        @RequestBody @Valid request: AmendManualJournalRequest,
    ): ManualJournalResponse {
        val context = contexts.requireTenantContext()
        if (request.isEmpty()) {
            throw InvalidRequestException("validation_failed", "At least one field is required.")
        }
        drafts.patch(
            PatchManualJournalCommand(
                context = context,
                journalId = id,
                expectedRowVersion = requireNotNull(request.rowVersion),
                title = request.title,
                narrative = request.narrative,
                lines = request.lines?.toLines(),
                externalReference = request.externalReference.toPatch(),
                branchId = request.branchId.toPatch(),
                transactionDate = request.transactionDate.toPatch(),
                valueDate = request.valueDate.toPatch(),
                postingDate = request.postingDate.toPatch(),
            ),
        )
        return detail(context.organisationId, id, context.actorId)
    }

    /** Submits a draft for approval. */
    @PostMapping("/{id}/submit")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('journal.submit')")
    @Operation(
        summary = "Submit manual journal",
        description = "Submits a DRAFT for approval, by its maker only.",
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
            description = "Manual journal moved",
            content = [Content(schema = Schema(implementation = ManualJournalResponse::class))],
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
            description = "Manual journal not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition or stale view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Refused by a manual-journal rule",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun submit(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: ManualJournalTransitionRequest?,
    ): ManualJournalResponse = transition(id, request?.reason) { journals.submit(it) }

    /** Approves, and so posts, a submitted manual journal. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('journal.approve')")
    @Operation(
        summary = "Approve manual journal",
        description =
            "Approves a submitted manual journal, which posts it through the posting engine as " +
                "an ordinary immutable journal (period, accounts, balance and gapless number " +
                "checked). Neither its maker nor its latest submitter may. Approve from a " +
                "session selected on the journal's branch (selecting a branch needs a branch " +
                "assignment); another session is 403 manual_journal_branch_mismatch. The " +
                "response carries the posted journal's id and entry number. Replaying the key " +
                "returns the same response and posts once.",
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
            description = "Manual journal approved and posted",
            content = [
                Content(schema = Schema(implementation = ManualJournalApprovalResponse::class)),
            ],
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
            description = "Manual journal not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition or stale view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Refused by a manual-journal rule",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun approve(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: ManualJournalTransitionRequest?,
    ): ManualJournalApprovalResponse {
        val context = contexts.requireTenantContext()
        val approval =
            journals.approveInTransaction(
                ManualJournalTransitionCommand(context, id, request?.reason),
            )
        return ManualJournalApprovalResponse(
            manualJournal = detail(context.organisationId, id, context.actorId),
            journalEntryId = approval.receipt.journalEntryId,
            entryNumber = approval.receipt.journalReference,
            businessDate = approval.receipt.businessDate,
            lineCount = approval.receipt.lineCount,
        )
    }

    /** Rejects a submitted manual journal back to DRAFT. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('journal.approve')")
    @Operation(
        summary = "Reject manual journal",
        description =
            "Returns a submitted manual journal to DRAFT. A reason is required.",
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
            description = "Manual journal moved",
            content = [Content(schema = Schema(implementation = ManualJournalResponse::class))],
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
            description = "Manual journal not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition or stale view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Refused by a manual-journal rule",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: ManualJournalTransitionRequest?,
    ): ManualJournalResponse = transition(id, request?.reason) { journals.reject(it) }

    /** Withdraws a draft. */
    @PostMapping("/{id}/cancel")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('journal.create_manual')")
    @Operation(
        summary = "Cancel manual journal",
        description =
            "Withdraws a draft, by its maker only. Terminal.",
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
            description = "Manual journal moved",
            content = [Content(schema = Schema(implementation = ManualJournalResponse::class))],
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
            description = "Manual journal not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition or stale view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Refused by a manual-journal rule",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun cancel(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: ManualJournalTransitionRequest?,
    ): ManualJournalResponse = transition(id, request?.reason) { journals.cancel(it) }

    /** Cancels a stranded draft, an administrator's act. */
    @PostMapping("/{id}/cancel-stranded")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('accounting_draft.cancel')")
    @Operation(
        summary = "Cancel stranded manual journal",
        description =
            "Cancels a DRAFT whose maker can no longer act: an administrator's break-glass act " +
                "that needs `accounting_draft.cancel` and a reason, and is audited.",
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
            description = "Manual journal moved",
            content = [Content(schema = Schema(implementation = ManualJournalResponse::class))],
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
            description = "Manual journal not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Illegal transition or stale view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Refused by a manual-journal rule",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun cancelStranded(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: ManualJournalTransitionRequest?,
    ): ManualJournalResponse = transition(id, request?.reason) { journals.cancelStranded(it) }

    private fun detail(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    ): ManualJournalResponse = journals.get(organisationId, id, actorId).toResponse()

    private fun transition(
        id: UUID,
        reason: String?,
        act: (ManualJournalTransitionCommand) -> Unit,
    ): ManualJournalResponse {
        val context = contexts.requireTenantContext()
        act(ManualJournalTransitionCommand(context, id, reason))
        return detail(context.organisationId, id, context.actorId)
    }
}
