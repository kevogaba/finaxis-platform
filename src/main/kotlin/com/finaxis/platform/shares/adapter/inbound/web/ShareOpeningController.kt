package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.ImportShareOpeningsRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareImportReportResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareOpeningLineResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareOpeningTotalsResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.StateShareOpeningLinesRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.toOpening
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.account.ShareOpeningService
import com.finaxis.platform.shares.application.imports.ShareOpeningImportService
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** What members had paid for shares, behind an opening-balance batch (#557, ADR 0064 S7). */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_OPENINGS, version = ApiPaths.VERSION)
@Tag(name = "Share openings", description = "Members' shares when the society moved in (#557)")
@SecurityRequirement(name = "bearer-key")
class ShareOpeningController(
    private val openings: ShareOpeningService,
    private val imports: ShareOpeningImportService,
) {
    /** Lists the detail of a batch, by account number. */
    @GetMapping("/{opening_balance_batch_id}/lines")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_VIEW}')")
    @Operation(
        summary = "List the members' shares of an opening batch",
        description =
            "Lists what each member opens with, by account number. " +
                "Requires `opening_balance.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share opening line page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
    )
    fun lines(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ShareOpeningLineResponse> {
        val result = openings.lines(ShareCaller.tenant(), batchId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Totals the detail of a batch by branch. */
    @GetMapping("/{opening_balance_batch_id}/totals")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_VIEW}')")
    @Operation(
        summary = "Total the members' shares of an opening batch",
        description =
            "Returns what the members open with in each branch, to compare with the batch's " +
                "`SHARE_CAPITAL` lines. Requires `opening_balance.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The totals; empty without a line"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
    )
    fun totals(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
    ): ShareOpeningTotalsResponse =
        ShareOpeningTotalsResponse(
            batchId,
            openings.totals(ShareCaller.tenant(), batchId).map { it.toResponse() },
        )

    /** States what some members had paid. */
    @PutMapping("/{opening_balance_batch_id}/lines")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "State the members' shares of an opening batch",
        description =
            "States what up to 500 members had paid for shares, for a DRAFT batch and by its " +
                "maker only. A member stated before is replaced, an amount of zero takes them " +
                "out, and everyone else stays, so a large society states its members in parts. " +
                "One bad line refuses them all. No share moves until the batch is approved, and " +
                "the batch is submitted only when these totals equal its `SHARE_CAPITAL` lines. " +
                "Requires `opening_balance.prepare`.",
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
        ApiResponse(responseCode = "200", description = "What the whole detail now totals"),
        ApiResponse(responseCode = "403", description = "Another person made the batch"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
        ApiResponse(responseCode = "409", description = "The batch is not a draft"),
        ApiResponse(
            responseCode = "422",
            description =
                "A line is refused and named: its product is unknown, its member is repeated, " +
                    "never admitted or leaving, or its amount or date is not admissible",
        ),
    )
    fun state(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
        @RequestBody @Valid request: StateShareOpeningLinesRequest,
    ): ShareOpeningTotalsResponse {
        val lines = checkNotNull(request.lines).map { it.toOpening() }
        val totals = openings.state(ShareCaller.tenant(), batchId, lines)
        return ShareOpeningTotalsResponse(batchId, totals.map { it.toResponse() })
    }

    /** Checks a file of what members had paid and, when asked, loads it. */
    @PostMapping("/{opening_balance_batch_id}/import")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Load the members' shares of an opening batch from a file",
        description =
            "Reads a CSV document in the `csv` field, of at most 2,000 rows, matched by member " +
                "number and product code, for a DRAFT batch and by its maker only. With " +
                "`check_only` it loads nothing and says what it would do. Otherwise it loads " +
                "all of the rows or, when any is at fault, none: read `loaded`. Rows replace " +
                "what was stated for the same member and product, so a large society sends " +
                "several files and a file can be sent again. The file has no approval of its " +
                "own; the batch's checker approves the figures. " +
                "Requires `opening_balance.prepare`.",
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
        ApiResponse(responseCode = "200", description = "What the file holds; see `loaded`"),
        ApiResponse(responseCode = "403", description = "Another person made the batch"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
        ApiResponse(responseCode = "409", description = "The batch is not a draft"),
    )
    fun import(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
        @RequestBody @Valid request: ImportShareOpeningsRequest,
    ): ShareImportReportResponse =
        imports
            .import(
                ShareCaller.tenant(),
                batchId,
                checkNotNull(request.csv),
                checkNotNull(request.checkOnly),
            ).toResponse()
}
