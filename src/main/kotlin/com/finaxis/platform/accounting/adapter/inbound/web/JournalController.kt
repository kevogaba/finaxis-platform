package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.JournalLineageResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.JournalResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.JournalReversalResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.JournalSummaryResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ReverseJournalRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toSummaryResponse
import com.finaxis.platform.accounting.application.ledger.JournalLineageQuery
import com.finaxis.platform.accounting.application.ledger.JournalQueryService
import com.finaxis.platform.accounting.application.ledger.JournalSearchCursor
import com.finaxis.platform.accounting.application.ledger.JournalSearchQuery
import com.finaxis.platform.accounting.application.ledger.PostingLineageService
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.ApiKeysetPage
import com.finaxis.platform.common.web.api.ApiProblem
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
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.time.LocalDate
import java.util.UUID

/**
 * REST controller for posted journals: the bounded search, one journal by id or entry number, its
 * lineage, and its reversal (ADR 0051, issue #52).
 *
 * **The reads are branch-aware and carry no `@PreAuthorize` view gate** (ADR 0051 decision 9, ADR
 * 0030 point 5): a coarse `hasAuthority('journal.view')` would test the selected branch's
 * authority set and refuse a caller who holds the view through a role scoped to another branch,
 * so the services decide from the guard alone. A reader holding the view tenant-wide sees every
 * journal; a branch-scoped reader sees its own branch's, and gets one identical 403 for any other
 * journal, an unknown id included.
 *
 * **The reversal is tenant-wide** and a SERIALIZABLE idempotent route whose service joins the
 * transaction the accounting boundary opened: it calls [PostingService.reverseInTransaction],
 * never the self-opening `reverse`. The caller is the ambient context, and no identity or
 * tolerance field exists in the body. A retry of the key replays the stored response.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_JOURNALS, version = ApiPaths.VERSION)
@Tag(name = "Journals", description = "Posted-journal APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass")
class JournalController(
    private val contexts: AccountingContextLookup,
    private val queries: JournalQueryService,
    private val lineages: PostingLineageService,
    private val posting: PostingService,
) {
    /** Searches the tenant's posted journals over a bounded window. */
    @GetMapping
    @Operation(
        summary = "Search journals",
        description =
            "Lists the journals posted from `from` to `to` (dd-MM-yyyy, both included, at most " +
                "366 days), newest first, one keyset page at a time (`cursor` is the " +
                "`next_cursor` of the previous page, sent with the same filters). Optionally " +
                "only one `branch_id` or `fiscal_period_id`. Needs `journal.view`: tenant-wide " +
                "without `branch_id`, at that branch with one.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Journal page"),
        ApiResponse(
            responseCode = "400",
            description = "Missing or malformed date, cursor, identifier or page size",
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
        ApiResponse(
            responseCode = "422",
            description = "Window reversed or over 366 days, or the branch is not the tenant's",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    @Suppress("LongParameterList")
    fun search(
        @Parameter(
            description = "First posting date, dd-MM-yyyy, strict.",
            example = "01-01-2027",
            schema = Schema(type = "string", pattern = "^\\d{2}-\\d{2}-\\d{4}$"),
        )
        @RequestParam
        from: String,
        @Parameter(
            description = "Last posting date, dd-MM-yyyy, strict; at most 366 days after `from`.",
            example = "31-01-2027",
            schema = Schema(type = "string", pattern = "^\\d{2}-\\d{2}-\\d{4}$"),
        )
        @RequestParam
        to: String,
        @Parameter(
            description =
                "Only this branch's journals. A branch-scoped caller must pass it, and needs " +
                    "`journal.view` at that branch.",
        )
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
        @Parameter(description = "Only the journals of this fiscal period.")
        @RequestParam(required = false, name = "fiscal_period_id")
        fiscalPeriodId: UUID?,
        @Parameter(
            description = "The `next_cursor` of the previous page; omit for the first page.",
        )
        @RequestParam(required = false)
        cursor: String?,
        @Parameter(description = "Page size, at least 1 and at most the platform maximum.")
        @RequestParam(required = false)
        size: Int?,
    ): ApiKeysetPage<JournalSummaryResponse> {
        val context = contexts.requireTenantContext()
        val page =
            queries.search(
                JournalSearchQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    fromDate = parseQueryDate(from, "from"),
                    toDate = parseQueryDate(to, "to"),
                    branchId = branchId,
                    fiscalPeriodId = fiscalPeriodId,
                    after = parseJournalCursor(cursor),
                    pageSize = size,
                ),
            )
        return ApiKeysetPage(
            items = page.items.map { it.toSummaryResponse() },
            nextCursor = page.next?.let(::formatJournalCursor),
            pageSize = page.pageSize,
        )
    }

    /** Reads one posted journal with its lines. */
    @GetMapping("/{id}")
    @Operation(
        summary = "Get journal",
        description =
            "Reads one posted journal with its lines. Amounts are plain decimal strings; a " +
                "line's currency may differ from the journal's. Needs `journal.view` " +
                "tenant-wide, or at the journal's own branch.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Journal",
            content = [Content(schema = Schema(implementation = JournalResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description =
                "Missing permission: journal.view. A branch-scoped reader gets this for an " +
                    "unknown id and for another branch's journal alike.",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such journal in the tenant (tenant-wide readers)",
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
    ): JournalResponse {
        val context = contexts.requireTenantContext()
        return queries.get(context.organisationId, id, context.actorId).toResponse()
    }

    /** Reads one posted journal by its gapless entry number. */
    @GetMapping("/by-number/{entry_number}")
    @Operation(
        summary = "Get journal by entry number",
        description =
            "Reads one posted journal with its lines by the gapless entry number an accountant " +
                "quotes. Visibility is as for `GET /journals/{id}`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Journal",
            content = [Content(schema = Schema(implementation = JournalResponse::class))],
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
            description = "No journal with that number in the tenant (tenant-wide readers)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun getByNumber(
        @PathVariable("entry_number") entryNumber: Long,
    ): JournalResponse {
        val context = contexts.requireTenantContext()
        return queries
            .getByNumber(context.organisationId, entryNumber, context.actorId)
            .toResponse()
    }

    /** Reads a journal's lineage, back to its source and forward to what followed. */
    @GetMapping("/{id}/lineage")
    @Operation(
        summary = "Get journal lineage",
        description =
            "Reads the posting request a journal came from (its source module, entity and " +
                "reference, never its fingerprint or facts), the journal and its lines, and what " +
                "happened since: the reversal that cancelled it and the request that replaced " +
                "it. Visibility is as for `GET /journals/{id}`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Lineage",
            content = [Content(schema = Schema(implementation = JournalLineageResponse::class))],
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
            description = "No such journal in the tenant (tenant-wide readers)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun lineage(
        @PathVariable id: UUID,
    ): JournalLineageResponse {
        val context = contexts.requireTenantContext()
        return lineages
            .findByJournal(JournalLineageQuery(context.organisationId, context.actorId, id))
            ?.toResponse()
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.JOURNAL_NOT_FOUND,
                safeDetail = "No such journal exists for this organisation.",
            )
    }

    /** Reverses a posted journal with an equal-and-opposite one. */
    @PostMapping("/{id}/reversal")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @PreAuthorize("hasAuthority('journal.reverse')")
    @Operation(
        summary = "Reverse journal",
        description =
            "Posts an equal-and-opposite journal for a posted one, the only correction of " +
                "posted history. A reason is required. A reversal is booked to the branch of " +
                "the journal it reverses, from a session selected on that branch; the person " +
                "who posted or prepared a journal cannot reverse it; a reversal cannot be " +
                "reversed, and a journal is reversed once. A retry of the same reversal " +
                "answers the original with `replayed` true. `posting_date` is optional.",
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
            description = "Reversal posted",
            content = [Content(schema = Schema(implementation = JournalReversalResponse::class))],
        ),
        ApiResponse(
            responseCode = "200",
            description = "The reversal already existed; nothing was written",
            content = [Content(schema = Schema(implementation = JournalReversalResponse::class))],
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
            description = "Forbidden: permission, branch, or separation of duties",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Journal not found in the tenant",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Already reversed, or the transaction lost every serialization retry",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Refused by a reversal rule (reason, date, closed period)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun reverse(
        @PathVariable id: UUID,
        @RequestBody(required = false) @Valid request: ReverseJournalRequest?,
    ): ResponseEntity<JournalReversalResponse> {
        val context = contexts.requireTenantContext()
        val receipt =
            posting.reverseInTransaction(
                ReversePostingCommand(
                    context = context,
                    originalJournalEntryId = id,
                    reason = request?.reason.orEmpty(),
                    dates = PostingDateRequest(postingDate = request?.postingDate),
                ),
            )
        val body =
            JournalReversalResponse(
                reversal =
                    queries
                        .get(context.organisationId, receipt.journalEntryId, context.actorId)
                        .toResponse(),
                reversedJournalEntryId = id,
                replayed = receipt.replayed,
            )
        return if (receipt.replayed) {
            ResponseEntity.ok(body)
        } else {
            ResponseEntity
                .status(HttpStatus.CREATED)
                .location(URI.create("${ApiPaths.ACCOUNTING_JOURNALS}/${receipt.journalEntryId}"))
                .body(body)
        }
    }
}

/** The cursor a search page hands back: the posting date and id of its last journal. */
internal fun formatJournalCursor(cursor: JournalSearchCursor): String =
    "${cursor.postingDate}.${cursor.id}"

/**
 * Parses the `cursor` of the journal search exactly as [formatJournalCursor] wrote it. Null or
 * empty starts at the first page; anything else that is not a canonical ISO date and uuid is a
 * 400 `invalid_parameter`.
 */
internal fun parseJournalCursor(raw: String?): JournalSearchCursor? =
    if (raw.isNullOrEmpty()) {
        null
    } else {
        invalidParameterOnIllegalArgument("The cursor is not valid.") {
            val parts = raw.split('.')
            require(parts.size == 2)
            val date =
                try {
                    LocalDate.parse(parts[0])
                } catch (e: java.time.format.DateTimeParseException) {
                    throw IllegalArgumentException("not a date", e)
                }
            val id = UUID.fromString(parts[1])
            // fromString accepts short forms such as "1-1-1-1-1"; only a canonical id is issued.
            require(id.toString().equals(parts[1], ignoreCase = true))
            JournalSearchCursor(date, id)
        }
    }
