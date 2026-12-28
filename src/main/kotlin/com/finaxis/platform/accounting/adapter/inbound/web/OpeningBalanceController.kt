package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.AmendOpeningBatchRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.CreateOpeningBatchRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ImportOpeningCsvRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.OpeningBalanceReasonRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.OpeningBatchReadinessResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.OpeningBatchResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.OpeningLineResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostedJournalResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.RecordVersionRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReplaceOpeningLinesRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.accounts
import com.finaxis.platform.accounting.adapter.inbound.web.dto.journals
import com.finaxis.platform.accounting.adapter.inbound.web.dto.people
import com.finaxis.platform.accounting.adapter.inbound.web.dto.personIds
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toInput
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toReadiness
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordReferenceQueryService
import com.finaxis.platform.accounting.application.opening.OpeningBatchPostingService
import com.finaxis.platform.accounting.application.opening.OpeningBatchPreparationService
import com.finaxis.platform.accounting.application.opening.OpeningBatchQueryService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.ReceiptJournal
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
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
import org.springframework.web.bind.annotation.PatchMapping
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
 * REST controller for the opening-balance batches (#520, ADR 0061 D4, B4): a maker prepares one
 * batch of opening lines by JSON or CSV and submits it, a second person approves it and it posts
 * one `OPENING` journal per branch, and an administrator reverses it before trading.
 *
 * The caller is the ambient accounting context, never the body. Each mutation is an idempotent
 * SERIALIZABLE route, whose service joins the transaction the accounting boundary opened; reads
 * go through [OpeningBatchQueryService]'s gated methods. The `@PreAuthorize` here is the coarse
 * gate only: the services check the permission codes, the maker and checker rules and the reasons.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_OPENING_BALANCES, version = ApiPaths.VERSION)
@Tag(name = "Opening balances", description = "Opening-balance batch APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass", "TooManyFunctions")
class OpeningBalanceController(
    private val contexts: AccountingContextLookup,
    private val queries: OpeningBatchQueryService,
    private val preparation: OpeningBatchPreparationService,
    private val posting: OpeningBatchPostingService,
    private val actors: RecordActorQueryService,
    private val references: RecordReferenceQueryService,
) {
    /** Lists the tenant's opening-balance batches, newest first, optionally of one status. */
    @GetMapping
    @PreAuthorize("hasAuthority('opening_balance.view')")
    @Operation(
        summary = "List opening-balance batches",
        description =
            "The tenant's batches, newest first, one offset page at a time (`page` from 0, " +
                "`size`), optionally only those in one `status`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Batch page"),
        ApiResponse(responseCode = "400", description = "Invalid status, page or size"),
    )
    fun list(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) status: OpeningBatchStatus?,
    ): ApiPage<OpeningBatchResponse> {
        val context = contexts.requireTenantContext()
        val result = queries.list(context.organisationId, context.actorId, status, page, size)
        val people =
            actors.people(
                context,
                AccountingPermissions.OPENING_BALANCE_VIEW,
                result.items.flatMap { it.personIds() },
            )
        return apiPageOf(
            result.items.map { it.toResponse(people = people) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Reads one batch with its line count and functional totals. */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('opening_balance.view')")
    @Operation(
        summary = "Get opening-balance batch",
        description =
            "Reads one batch with its line count, its functional debit and credit and the " +
                "journals its approval posted.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Batch",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
    )
    fun get(
        @PathVariable id: UUID,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        val view = AccountingPermissions.OPENING_BALANCE_VIEW
        val detail = queries.get(context.organisationId, context.actorId, id)
        return detail.batch.toResponse(
            lineCount = detail.lineCount,
            totalDebit = detail.totalDebit,
            totalCredit = detail.totalCredit,
            journals = references.journals(context, view, detail.batch.postingRequestId),
            people = actors.people(context, view, detail.batch.personIds()),
        )
    }

    /** Says what submitting or approving the batch would refuse now. */
    @GetMapping("/{id}/readiness")
    @PreAuthorize("hasAuthority('opening_balance.view')")
    @Operation(
        summary = "Check an opening-balance batch",
        description =
            "Everything that submitting a DRAFT, or approving a batch that waits, would refuse " +
                "now, by the same rules. It changes nothing, and the act checks again.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "What is wrong, or nothing",
            content = [
                Content(schema = Schema(implementation = OpeningBatchReadinessResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Neither a draft nor waiting"),
    )
    fun readiness(
        @PathVariable id: UUID,
    ): OpeningBatchReadinessResponse {
        val context = contexts.requireTenantContext()
        return queries.problems(context.organisationId, context.actorId, id).toReadiness()
    }

    /** Lists one page of a batch's lines in line-number order. */
    @GetMapping("/{id}/lines")
    @PreAuthorize("hasAuthority('opening_balance.view')")
    @Operation(summary = "List opening-balance lines", description = "One page of the lines.")
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Line page"),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
    )
    fun lines(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(required = false) size: Int?,
    ): ApiPage<OpeningLineResponse> {
        val context = contexts.requireTenantContext()
        val result = queries.lines(context.organisationId, context.actorId, id, page, size)
        val accounts =
            references.accounts(
                context,
                AccountingPermissions.OPENING_BALANCE_VIEW,
                result.items.map { it.accountId },
            )
        return apiPageOf(
            result.items.map { it.toResponse(accounts) },
            result.page,
            result.pageSize,
            result.totalItems,
        )
    }

    /** Opens a draft batch. */
    @PostMapping
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.prepare')")
    @Operation(
        summary = "Create an opening-balance batch",
        description =
            "Opens a draft batch dated `opening_date` (absent: the business date less one day), " +
                "refused once any journal other than an opening exists and while another batch " +
                "of the tenant is open.",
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
            description = "Batch opened",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "A batch is open, or the tenant has traded",
        ),
        ApiResponse(responseCode = "422", description = "The opening date is not before the date"),
    )
    fun create(
        @RequestBody(required = false) request: CreateOpeningBatchRequest?,
    ): ResponseEntity<OpeningBatchResponse> {
        val context = contexts.requireTenantContext()
        val batch =
            preparation.create(
                context,
                request?.openingDate,
                request?.description,
            )
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create("${ApiPaths.ACCOUNTING_OPENING_BALANCES}/${batch.id}"))
            .body(batch.toResponse())
    }

    /** Amends a draft's date and description. */
    @PatchMapping("/{id}")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.prepare')")
    @Operation(
        summary = "Amend an opening-balance draft",
        description =
            "Amends a DRAFT by its maker only. `row_version` is required and must be the " +
                "batch's current one, or the amendment is refused as stale. An absent field is " +
                "unchanged; a blank `description` clears it.",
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
            description = "Draft amended",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft, or amended since it was read",
        ),
    )
    fun amend(
        @PathVariable id: UUID,
        @RequestBody @Valid request: AmendOpeningBatchRequest,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        return preparation
            .amend(
                context,
                id,
                request.openingDate,
                request.description,
                requireNotNull(request.rowVersion),
            ).toResponse()
    }

    /** Replaces every line of a draft from a JSON list. */
    @PutMapping("/{id}/lines")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.prepare')")
    @Operation(
        summary = "Replace the lines of an opening-balance draft",
        description =
            "Replaces every line of a DRAFT by its maker only, from 1 to 2,000 lines numbered by " +
                "position. Every line is judged; one bad line refuses the whole replacement. The " +
                "rate and functional amount are derived here, never supplied.",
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
            description = "Lines replaced",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft, or amended since it was read",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A line is refused; the detail names rows and codes, never a cell",
        ),
    )
    fun replaceLines(
        @PathVariable id: UUID,
        @RequestBody @Valid request: ReplaceOpeningLinesRequest,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        val inputs =
            requireNotNull(request.lines).mapIndexed { index, line -> line.toInput(index + 1) }
        return preparation
            .replaceLines(context, id, inputs, requireNotNull(request.rowVersion))
            .toResponse()
    }

    /** Replaces every line of a draft from a CSV document carried in a JSON field (R2). */
    @PostMapping("/{id}/import")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.prepare')")
    @Operation(
        summary = "Import the lines of an opening-balance draft",
        description =
            "Replaces every line of a DRAFT from a CSV document in the `csv` field, with the " +
                "header `account_code,branch_code,currency,direction,amount,exchange_rate," +
                "subledger_item_count`. Any bad row refuses the whole file, naming row numbers " +
                "and codes, never a cell.",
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
            description = "Lines imported",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft, or amended since it was read",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A row is refused; the detail names row numbers and codes",
        ),
    )
    fun importCsv(
        @PathVariable id: UUID,
        @RequestBody @Valid request: ImportOpeningCsvRequest,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        return preparation
            .importCsv(context, id, requireNotNull(request.csv), requireNotNull(request.rowVersion))
            .toResponse()
    }

    /** Submits a draft for a checker. */
    @PostMapping("/{id}/submit")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.prepare')")
    @Operation(
        summary = "Submit an opening-balance draft",
        description =
            "Submits a DRAFT by its maker. The batch must be postable now: balanced in the " +
                "functional currency, dated before the business date, with no other journal.",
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
            description = "Batch submitted",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft, or the batch is not postable",
        ),
        ApiResponse(responseCode = "422", description = "The batch is empty or unbalanced"),
    )
    fun submit(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: RecordVersionRequest?,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        return preparation.submit(context, id, request?.rowVersion).toResponse()
    }

    /** Approves a pending batch and posts its opening journals. */
    @PostMapping("/{id}/approve")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.approve')")
    @Operation(
        summary = "Approve an opening-balance batch",
        description =
            "Approves a pending batch, which posts one `OPENING` journal per branch dated the " +
                "opening date. The maker and the submitter may not approve. The lines and the " +
                "sub-ledger detail are judged again at approval.",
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
            description = "Batch posted, with the journals it wrote",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "403", description = "The maker may not approve the batch"),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not pending, or a journal came first"),
        ApiResponse(responseCode = "422", description = "The batch is no longer postable"),
    )
    fun approve(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: OpeningBalanceReasonRequest?,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        val result = posting.approve(context, id, request?.reason, request?.rowVersion)
        return result.batch.toResponse(journals = result.receipt.journals.map(::journalOf))
    }

    /** Rejects a pending batch back to draft, with its reason. */
    @PostMapping("/{id}/reject")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.approve')")
    @Operation(
        summary = "Reject an opening-balance batch",
        description =
            "Returns a PENDING batch to draft with a reason, kept on the row. The maker and the " +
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
            description = "Batch returned to draft",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(responseCode = "409", description = "The batch is not pending"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun reject(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: OpeningBalanceReasonRequest?,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        return posting
            .reject(context, id, request?.reason.orEmpty(), request?.rowVersion)
            .toResponse()
    }

    /** Takes a batch that waits for a checker back to draft, by its maker. */
    @PostMapping("/{id}/withdraw")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.prepare')")
    @Operation(
        summary = "Withdraw a submitted opening-balance batch",
        description =
            "Takes a batch that waits for approval back to DRAFT, by its maker, who can then " +
                "correct it and submit it again.",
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
            description = "Batch is a draft again",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "403", description = "Only the maker may withdraw the batch"),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not waiting for approval, or changed"),
    )
    fun withdraw(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: RecordVersionRequest?,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        return preparation.withdraw(context, id, request?.rowVersion).toResponse()
    }

    /** Withdraws a draft. Only its maker may. */
    @PostMapping("/{id}/cancel")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.prepare')")
    @Operation(
        summary = "Cancel an opening-balance draft",
        description = "Withdraws a DRAFT by its maker. The batch is terminal and cannot reopen.",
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
            description = "Draft withdrawn",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not a draft"),
    )
    fun cancel(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: OpeningBalanceReasonRequest?,
    ): OpeningBatchResponse {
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
        summary = "Cancel a stranded opening-balance draft",
        description =
            "An administrator's break-glass cancellation of a DRAFT whose maker has left, with a " +
                "mandatory reason. Also requires `opening_balance.view`, because it answers with " +
                "the batch.",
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
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not a draft"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun cancelStranded(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: OpeningBalanceReasonRequest?,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        return preparation.cancelStranded(context, id, request?.reason.orEmpty()).toResponse()
    }

    /** Reverses a posted batch before trading, as break-glass. */
    @PostMapping("/{id}/reverse")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('opening_balance.reverse')")
    @Operation(
        summary = "Reverse an opening-balance batch",
        description =
            "Mirrors every journal of a POSTED batch in one reversal dated the opening date, " +
                "before any other journal exists. Break-glass: the reason is mandatory, and the " +
                "approver of the batch may not reverse it.",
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
            description = "Batch reversed, with the reversal journals it wrote",
            content = [Content(schema = Schema(implementation = OpeningBatchResponse::class))],
        ),
        ApiResponse(responseCode = "403", description = "The approver may not reverse the batch"),
        ApiResponse(responseCode = "404", description = "Batch not found in the tenant"),
        ApiResponse(responseCode = "409", description = "Not posted, or trading has begun"),
        ApiResponse(responseCode = "422", description = "The reversal reason is missing"),
    )
    fun reverse(
        @PathVariable id: UUID,
        @RequestBody(required = false) request: OpeningBalanceReasonRequest?,
    ): OpeningBatchResponse {
        val context = contexts.requireTenantContext()
        val result = posting.reverse(context, id, request?.reason.orEmpty())
        return result.batch.toResponse(journals = result.receipt.journals.map(::journalOf))
    }

    private fun journalOf(journal: ReceiptJournal) =
        PostedJournalResponse(
            journalEntryId = journal.journalEntryId,
            entryNumber = journal.entryNumber.toString(),
            branchId = journal.branchId,
        )
}
