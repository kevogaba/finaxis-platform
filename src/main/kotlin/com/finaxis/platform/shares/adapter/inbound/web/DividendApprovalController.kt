package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.DividendDeclarationStateResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.DividendReasonRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.SubmitDividendRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.toStateResponse
import com.finaxis.platform.shares.application.dividend.DividendApprovalService
import com.finaxis.platform.shares.application.dividend.DividendPayoutService
import com.finaxis.platform.shares.application.dividend.DividendReversalService
import com.finaxis.platform.shares.application.query.DividendQueryService
import com.finaxis.platform.shares.domain.SharePermissions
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
import org.springframework.http.CacheControl
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

/**
 * A dividend's way from a computed draft to the ledger and back (#562, ADR 0064 S6, S19, S21).
 * Every act and read is checked tenant-wide.
 */
@RestController
@RequestMapping(ApiPaths.Routes.DIVIDEND_DECLARATIONS, version = ApiPaths.VERSION)
@Tag(name = "Dividends", description = "Dividends on member shares (#559)")
@SecurityRequirement(name = "bearer-key")
class DividendApprovalController(
    private val approvals: DividendApprovalService,
    private val reversals: DividendReversalService,
    private val payouts: DividendPayoutService,
    private val dividends: DividendQueryService,
) {
    /** Attaches the statement of the society's capital to a draft. The body is the file. */
    @PostMapping("/{dividend_declaration_id}/capital-evidence")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Attach a dividend's capital evidence",
        description =
            "The body is the file itself (not multipart): a JPEG, PNG or PDF of at most 5 MiB, " +
                "named by `Content-Type`, that shows the society meets its capital requirements. " +
                "A new file replaces the earlier one, which is destroyed. Requires " +
                "`dividend.prepare`.",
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
                        mediaType = MediaType.IMAGE_JPEG_VALUE,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                    Content(
                        mediaType = MediaType.IMAGE_PNG_VALUE,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                    Content(
                        mediaType = MediaType.APPLICATION_PDF_VALUE,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                ],
            ),
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Evidence attached"),
        ApiResponse(responseCode = "404", description = "No dividend has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The dividend is not a draft"),
        ApiResponse(
            responseCode = "422",
            description =
                "The file is empty, not a JPEG, PNG or PDF, or its bytes do not match its type",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun attachEvidence(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
        file: HttpEntity<ByteArray>,
    ): DividendDeclarationStateResponse =
        approvals
            .attachEvidence(
                ShareCaller.tenant(),
                declarationId,
                // No body is an empty file, which the store refuses.
                file.body ?: ByteArray(0),
                file.headers.contentType
                    ?.let { "${it.type}/${it.subtype}" }
                    .orEmpty(),
            ).toStateResponse()

    /** Reads the statement of the society's capital. */
    @GetMapping("/{dividend_declaration_id}/capital-evidence")
    @Operation(
        summary = "Read a dividend's capital evidence",
        description =
            "Returns the file, sent as an attachment and never cached. Requires `dividend.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The file",
            content = [
                Content(
                    mediaType = MediaType.APPLICATION_OCTET_STREAM_VALUE,
                    schema = Schema(type = "string", format = "binary"),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No dividend has this id in the tenant, or it has no evidence",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The file could not be verified (`document_store.integrity_failed`)",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun capitalEvidence(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
    ): ResponseEntity<ByteArray> {
        val file = dividends.capitalEvidence(ShareCaller.tenant(), declarationId)
        return ResponseEntity
            .ok()
            .contentType(MediaType.parseMediaType(file.contentType))
            .cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
            .body(file.content)
    }

    /** Submits a computed draft for approval. */
    @PostMapping("/{dividend_declaration_id}/submit")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Submit a dividend",
        description =
            "Every gate has to hold: the figures are done and follow the by-laws in force, the " +
                "total fits the appropriation, the capital evidence is attached, the regulator's " +
                "approval is named where the regulatory pack asks for it, and each product's " +
                "mapping set covers the postings and draws on the reserve that was filled. " +
                "Requires `dividend.prepare`.",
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
            description =
                "Dividend submitted",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No dividend has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The dividend is not a draft, or a gate is not met",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The regulator's approval is missing or malformed",
        ),
    )
    fun submit(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
        @RequestBody @Valid request: SubmitDividendRequest,
    ): DividendDeclarationStateResponse =
        approvals
            .submit(ShareCaller.tenant(), declarationId, request.regulatorApprovalReference)
            .toStateResponse()

    /** Takes back what the caller submitted. */
    @PostMapping("/{dividend_declaration_id}/withdraw")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a dividend",
        description =
            "Makes a submitted dividend a draft again; only the person who submitted it may. " +
                "Requires `dividend.prepare`.",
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
            description =
                "Dividend is a draft again",
        ),
        ApiResponse(
            responseCode = "403",
            description =
                "The caller did not submit the dividend",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No dividend has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The dividend is not waiting for a decision",
        ),
    )
    fun withdraw(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
    ): DividendDeclarationStateResponse =
        approvals.withdraw(ShareCaller.tenant(), declarationId).toStateResponse()

    /** Returns a submitted dividend to its makers. */
    @PostMapping("/{dividend_declaration_id}/return")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Return a dividend",
        description =
            "Makes a submitted dividend a draft again, for the stated reason; never by a person " +
                "who declared or submitted it. Requires `dividend.approve`.",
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
            description =
                "Dividend is a draft again",
        ),
        ApiResponse(
            responseCode = "403",
            description =
                "The caller made the dividend",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No dividend has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The dividend is not waiting for a decision",
        ),
    )
    fun sendBack(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
        @RequestBody @Valid request: DividendReasonRequest,
    ): DividendDeclarationStateResponse =
        approvals
            .sendBack(ShareCaller.tenant(), declarationId, request.reason)
            .toStateResponse()

    /** Approves a submitted dividend, which posts it. */
    @PostMapping("/{dividend_declaration_id}/approve")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a dividend",
        description =
            "Judges every gate again, fixes the tax rate, and posts the dividend in the " +
                "background: `APPROVED` becomes `POSTED` when the last batch is in the ledger. A " +
                "person who declared or submitted it may approve it only while the organisation " +
                "has switched `require_maker_checker_for_dividends` off. Requires " +
                "`dividend.approve`.",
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
            description =
                "Dividend approved",
        ),
        ApiResponse(
            responseCode = "403",
            description =
                "The caller made the dividend",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No dividend has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The dividend is not waiting for a decision, or a gate is not met",
        ),
    )
    fun approve(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
    ): DividendDeclarationStateResponse =
        approvals.approve(ShareCaller.tenant(), declarationId).toStateResponse()

    /** Pays a posted dividend out to the members. */
    @PostMapping("/{dividend_declaration_id}/pay-out")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Pay a dividend out",
        description =
            "Pays a posted dividend out in the background, each member by the route they chose, " +
                "else by the by-laws' default. What cannot go that way stays payable and is " +
                "listed under `payout_route=PAYABLE`; asking again tries it once more. The " +
                "first member paid out makes the dividend final. Requires `dividend.approve`.",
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
        ApiResponse(responseCode = "200", description = "The payout is under way"),
        ApiResponse(responseCode = "404", description = "No dividend has this id in the tenant"),
        ApiResponse(
            responseCode = "409",
            description =
                "The dividend is not posted, every member was paid out, or a product's mapping " +
                    "set cannot turn this dividend into shares",
        ),
    )
    fun payOut(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
    ): DividendDeclarationStateResponse =
        payouts.request(ShareCaller.tenant(), declarationId).toStateResponse()

    /** Reverses a posted dividend whole. */
    @PostMapping("/{dividend_declaration_id}/reverse")
    @PreAuthorize("hasAuthority('${SharePermissions.DIVIDEND_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Reverse a dividend",
        description =
            "Reverses every journal of a posted dividend and frees its appropriation, until the " +
                "first member is paid out. Never by the person who approved it, nor by its " +
                "makers while `require_maker_checker_for_dividends` is on. Requires " +
                "`dividend.approve` and `journal.reverse`.",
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
            description =
                "Dividend reversed",
        ),
        ApiResponse(
            responseCode = "403",
            description =
                "The caller made or approved the dividend, or may not reverse a journal",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No dividend has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The dividend is not posted, or a member was already paid out",
        ),
    )
    fun reverse(
        @PathVariable("dividend_declaration_id") declarationId: UUID,
        @RequestBody @Valid request: DividendReasonRequest,
    ): DividendDeclarationStateResponse =
        reversals
            .reverse(ShareCaller.tenant(), declarationId, request.reason)
            .toStateResponse()
}
