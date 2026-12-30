package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositImportReportResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositOpeningTotalsResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.ImportDepositOpeningsRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.SavingsOpeningLineResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.StateSavingsOpeningLinesRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toOpening
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toSavingsResponse
import com.finaxis.platform.deposits.application.opening.DepositOpeningImportService
import com.finaxis.platform.deposits.application.opening.DepositOpeningService
import com.finaxis.platform.deposits.domain.SavingsPolicy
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

/** What members' savings accounts held, behind an opening batch (#591, ADR 0068 N14). */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_OPENINGS, version = ApiPaths.VERSION)
@Tag(name = "Savings openings", description = "Members' savings when the society moved in (#591)")
@SecurityRequirement(name = "bearer-key")
class SavingsOpeningController(
    private val openings: DepositOpeningService,
    private val imports: DepositOpeningImportService,
) {
    /** Lists the detail of a batch, by account number. */
    @GetMapping("/{opening_balance_batch_id}/lines")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_VIEW}')")
    @Operation(
        summary = "List the members' savings of an opening batch",
        description =
            "Lists what each account opens with, by account number. Requires " +
                "`opening_balance.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Opening line page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
    )
    fun lines(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<SavingsOpeningLineResponse> {
        val result = openings.lines(DepositCaller.tenant(), SavingsPolicy, batchId, page, size)
        return apiPageOf(
            items = result.items.map { it.toSavingsResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Totals the detail of a batch by branch. */
    @GetMapping("/{opening_balance_batch_id}/totals")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_VIEW}')")
    @Operation(
        summary = "Total the members' savings of an opening batch",
        description =
            "Returns what the accounts open with in each branch, to compare with the batch's " +
                "`SAVINGS_DEPOSITS` lines, and the interest they are owed, to compare with its " +
                "`ACCRUED_INTEREST_PAYABLE` lines. Requires `opening_balance.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The totals; empty without a line"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
    )
    fun totals(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
    ): DepositOpeningTotalsResponse =
        openings.totals(DepositCaller.tenant(), SavingsPolicy, batchId).toResponse(batchId)

    /** States what some accounts held. */
    @PutMapping("/{opening_balance_batch_id}/lines")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "State the members' savings of an opening batch",
        description =
            "States what up to 500 savings accounts held, each by its old number, for a DRAFT " +
                "batch and by its maker only. An account stated before is replaced, an amount " +
                "of zero takes it out, and every other stays. One bad line refuses them all. " +
                "The batch's approval opens the accounts, and the batch is submitted only when " +
                "these totals equal its `SAVINGS_DEPOSITS` and `ACCRUED_INTEREST_PAYABLE` " +
                "lines. A fixed or call deposit states the `term` it is in. Requires " +
                "`opening_balance.prepare`.",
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
                "A line is refused and named: its product is unknown or a term deposit, its " +
                    "old number is repeated, its member was never admitted or is leaving, or " +
                    "its amount or date is not admissible",
        ),
    )
    fun state(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
        @RequestBody @Valid request: StateSavingsOpeningLinesRequest,
    ): DepositOpeningTotalsResponse {
        val lines = checkNotNull(request.lines).map { it.toOpening() }
        return openings
            .state(DepositCaller.tenant(), SavingsPolicy, batchId, lines)
            .toResponse(batchId)
    }

    /** Checks a file of what the accounts held and, when asked, loads it. */
    @PostMapping("/{opening_balance_batch_id}/import")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Load the members' savings of an opening batch from a file",
        description =
            "Reads a CSV document in the `csv` field, of at most 2,000 rows under the header " +
                "`member_number,product_code,old_account_number,amount,last_activity_on," +
                "accrued_interest,rate_percent,placed_on,matures_on,instruction`, " +
                "for a DRAFT batch and by its maker only. With `check_only` it loads nothing " +
                "and says what the file holds. Otherwise it loads all of the rows or, when any " +
                "is at fault, none: read `loaded`. Rows replace what was stated for the same " +
                "account, so a large society sends several files and a file can be sent again. " +
                "The file has no approval of its own; the batch's checker approves the " +
                "figures. Requires `opening_balance.prepare`.",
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
        @RequestBody @Valid request: ImportDepositOpeningsRequest,
    ): DepositImportReportResponse =
        imports
            .import(
                DepositCaller.tenant(),
                SavingsPolicy,
                batchId,
                checkNotNull(request.csv),
                checkNotNull(request.checkOnly),
            ).toResponse()
}
