package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.StatementImportResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.StatementLineResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.reconciliation.StatementRematchService
import com.finaxis.platform.payments.application.statement.StatementImportFilter
import com.finaxis.platform.payments.application.statement.StatementImportService
import com.finaxis.platform.payments.application.statement.StatementQueryService
import com.finaxis.platform.payments.application.statement.UploadStatementCommand
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.StatementImportStatus
import com.finaxis.platform.payments.domain.StatementMatchStatus
import com.finaxis.platform.payments.domain.StatementPeriod
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.HttpEntity
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

/** The upload of a settlement account's statement (#571, ADR 0067 M9). */
@RestController
@RequestMapping(
    "${ApiPaths.Routes.SETTLEMENT_ACCOUNTS}/{settlement_account_id}/statement-imports",
    version = ApiPaths.VERSION,
)
@Tag(name = "Statements", description = "Bank and mobile-money statements (#571)")
@SecurityRequirement(name = "bearer-key")
@Validated
class StatementUploadController(
    private val imports: StatementImportService,
) {
    /** Uploads a statement. The body is the file's bytes. */
    @PostMapping(consumes = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
    @PreAuthorize("hasAuthority('${PaymentPermissions.STATEMENT_IMPORT}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Upload a statement",
        description =
            "The body is the file itself, at most 10 MiB and 150,000 transactions, laid out as " +
                "the account's statement profile says. It is read after the answer: read the " +
                "import until it is no longer UPLOADED. A file is kept whole or REFUSED, with " +
                "what is wrong by line, and a refused one is destroyed. A transaction that an " +
                "earlier file had is not kept twice, so periods may overlap. Requires " +
                "`statement.import` tenant-wide.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
        requestBody =
            OpenApiRequestBody(
                required = true,
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_OCTET_STREAM_VALUE,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                ],
            ),
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "201",
            description = "File stored; its reading is queued",
            content = [Content(schema = Schema(implementation = StatementImportResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The account is not approved, has no statement profile, or has this file already",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The period is not 1 to 366 days, or the file is empty or not text",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun upload(
        @PathVariable("settlement_account_id") accountId: UUID,
        @Parameter(description = "The first day the statement covers, as dd-MM-yyyy.")
        @RequestParam("period_from")
        periodFrom: String,
        @Parameter(description = "The last day the statement covers, as dd-MM-yyyy.")
        @RequestParam("period_to")
        periodTo: String,
        file: HttpEntity<ByteArray>,
    ): ResponseEntity<StatementImportResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(
                imports
                    .upload(
                        UploadStatementCommand(
                            actor = PaymentCaller.tenant(),
                            settlementAccountId = accountId,
                            period =
                                StatementPeriod(
                                    from = date("period_from", periodFrom),
                                    to = date("period_to", periodTo),
                                ),
                            content = file.body ?: ByteArray(0),
                        ),
                    ).toResponse(),
            )

    private fun date(
        name: String,
        raw: String,
    ): LocalDate =
        try {
            LocalDate.parse(raw, ApiDateFormats.DATE)
        } catch (_: DateTimeParseException) {
            throw InvalidRequestException(
                "invalid_parameter",
                "The $name parameter is not a dd-MM-yyyy date.",
            )
        }
}

/**
 * Reads statement imports and their lines (#571), and has them matched again (#579). The reads
 * carry no `@PreAuthorize`: the `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.STATEMENT_IMPORTS, version = ApiPaths.VERSION)
@Tag(name = "Statements", description = "Bank and mobile-money statements (#571)")
@SecurityRequirement(name = "bearer-key")
@Validated
class StatementImportController(
    private val reads: StatementQueryService,
    private val rematches: StatementRematchService,
) {
    /** Lists the tenant's statement imports, newest first. */
    @GetMapping
    @Operation(
        summary = "List statement imports",
        description =
            "Lists the tenant's statement imports, newest first, of one settlement account and " +
                "status when given. Requires `statement.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Statement import page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
    )
    fun list(
        @RequestParam("settlement_account_id", required = false) accountId: UUID?,
        @RequestParam(required = false) status: StatementImportStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<StatementImportResponse> {
        val result =
            reads.list(
                PaymentCaller.tenant(),
                StatementImportFilter(accountId, status),
                page,
                size,
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one statement import. */
    @GetMapping("/{statement_import_id}")
    @Operation(
        summary = "Read a statement import",
        description =
            "Returns one import with its counts, or why it was refused. Requires " +
                "`statement.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The statement import"),
        ApiResponse(
            responseCode = "404",
            description = "No statement import has this id in the tenant",
        ),
    )
    fun get(
        @PathVariable("statement_import_id") importId: UUID,
    ): StatementImportResponse = reads.get(PaymentCaller.tenant(), importId).toResponse()

    /** Has the lines that wait matched again. */
    @PostMapping("/{statement_import_id}/match")
    @PreAuthorize("hasAuthority('${PaymentPermissions.STATEMENT_IMPORT}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Match a statement again",
        description =
            "Queues another matching of the lines that nothing explains yet, once the transfer " +
                "or the open business day they waited for is there. It also happens every " +
                "night. Requires `statement.import` tenant-wide.",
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
            description = "The import; its matching is queued",
            content = [Content(schema = Schema(implementation = StatementImportResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No statement import has this id in the tenant",
        ),
        ApiResponse(responseCode = "409", description = "No line of it waits to be matched"),
    )
    fun match(
        @PathVariable("statement_import_id") importId: UUID,
    ): StatementImportResponse = rematches.request(PaymentCaller.tenant(), importId).toResponse()

    /** Lists the lines an import brought. */
    @GetMapping("/{statement_import_id}/lines")
    @Operation(
        summary = "List the lines of a statement import",
        description =
            "Lists the transactions the import brought, in the order of the file, of one match " +
                "status when given. One that an earlier file had is listed there. Requires " +
                "`statement.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Statement line page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
        ApiResponse(
            responseCode = "404",
            description = "No statement import has this id in the tenant",
        ),
    )
    fun lines(
        @PathVariable("statement_import_id") importId: UUID,
        @RequestParam("match_status", required = false) matchStatus: StatementMatchStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<StatementLineResponse> {
        val caller = PaymentCaller.tenant()
        val currency = reads.get(caller, importId).currencyCode
        val result = reads.lines(caller, importId, matchStatus, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse(currency) },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }
}
