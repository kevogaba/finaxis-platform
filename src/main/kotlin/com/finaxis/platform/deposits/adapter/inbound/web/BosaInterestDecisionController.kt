package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.InterestDeclarationStateResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.InterestReasonRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toStateResponse
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationDecisions
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationQueryService
import com.finaxis.platform.deposits.application.declaration.InterestPaymentService
import com.finaxis.platform.deposits.application.declaration.InterestReversalService
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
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
 * The way of declared BOSA interest from a computed declaration to the members and back (#593, ADR
 * 0068 N6). Every act and read is checked tenant-wide.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BOSA_INTEREST_DECLARATIONS, version = ApiPaths.VERSION)
@Tag(name = "BOSA interest", description = "The yearly interest on member deposits (#593)")
@SecurityRequirement(name = "bearer-key")
class BosaInterestDecisionController(
    private val decisions: InterestDeclarationDecisions,
    private val payments: InterestPaymentService,
    private val reversals: InterestReversalService,
    private val reads: InterestDeclarationQueryService,
) {
    /** Takes back what the caller declared. */
    @PostMapping("/{interest_declaration_id}/withdraw")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_INTEREST_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw declared BOSA interest",
        description =
            "Ends a declaration that is not decided yet; only the person who declared it " +
                "may. Requires `bosa_interest.prepare`.",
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
        ApiResponse(responseCode = "200", description = "Declaration withdrawn"),
        ApiResponse(responseCode = "403", description = "The caller did not declare the interest"),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
        ApiResponse(responseCode = "409", description = "The declaration is decided already"),
    )
    fun withdraw(
        @PathVariable("interest_declaration_id") declarationId: UUID,
    ): InterestDeclarationStateResponse =
        decisions.withdraw(DepositCaller.tenant(), declarationId).toStateResponse()

    /** Refuses a declaration, with a reason. */
    @PostMapping("/{interest_declaration_id}/reject")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_INTEREST_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject declared BOSA interest",
        description =
            "Ends a declaration that waits for a decision, for the stated reason; never by " +
                "the person who declared it. Requires `bosa_interest.approve`.",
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
        ApiResponse(responseCode = "200", description = "Declaration rejected"),
        ApiResponse(responseCode = "403", description = "The caller declared the interest"),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The declaration does not wait for a decision",
        ),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun reject(
        @PathVariable("interest_declaration_id") declarationId: UUID,
        @RequestBody @Valid request: InterestReasonRequest,
    ): InterestDeclarationStateResponse =
        decisions.reject(DepositCaller.tenant(), declarationId, request.reason).toStateResponse()

    /** Approves a declaration, which posts a year. */
    @PostMapping("/{interest_declaration_id}/approve")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_INTEREST_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve declared BOSA interest",
        description =
            "Approves the declaration. The interest of a year is then posted in the " +
                "background as owed to the members, and `APPROVED` becomes `POSTED` when all of " +
                "it is in the ledger; an interim rate is only in force from its start. The " +
                "person who declared it may approve it only while the organisation has switched " +
                "`require_maker_checker_for_deposit_interest` off. Requires " +
                "`bosa_interest.approve`.",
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
        ApiResponse(responseCode = "200", description = "Declaration approved"),
        ApiResponse(responseCode = "403", description = "The caller declared the interest"),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The declaration does not wait for a decision, comes to more than its " +
                    "appropriation, or cannot be posted",
        ),
    )
    fun approve(
        @PathVariable("interest_declaration_id") declarationId: UUID,
    ): InterestDeclarationStateResponse =
        decisions.approve(DepositCaller.tenant(), declarationId).toStateResponse()

    /** Attaches the minute of the general meeting. The body is the file. */
    @PostMapping("/{interest_declaration_id}/meeting-minute")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_INTEREST_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Attach the general meeting's minute",
        description =
            "The body is the file itself (not multipart): a JPEG, PNG or PDF of at most 5 " +
                "MiB, named by `Content-Type`, in which the general meeting declares the rate. " +
                "Nothing is paid without it. A new file replaces the earlier one, which is " +
                "destroyed, until the first payment. Requires `bosa_interest.prepare`.",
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
        ApiResponse(responseCode = "200", description = "Minute attached"),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The declaration is an interim one, ended or being paid",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The file is empty, not a JPEG, PNG or PDF, or its bytes do not match its " +
                    "type",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun attachMinute(
        @PathVariable("interest_declaration_id") declarationId: UUID,
        file: HttpEntity<ByteArray>,
    ): InterestDeclarationStateResponse =
        payments
            .attachMinute(
                DepositCaller.tenant(),
                declarationId,
                // No body is an empty file, which the store refuses.
                file.body ?: ByteArray(0),
                file.headers.contentType
                    ?.let { "${it.type}/${it.subtype}" }
                    .orEmpty(),
            ).toStateResponse()

    /** Reads the minute of the general meeting. */
    @GetMapping("/{interest_declaration_id}/meeting-minute")
    @Operation(
        summary = "Read the general meeting's minute",
        description =
            "Returns the file, sent as an attachment and never cached. Requires " +
                "`bosa_deposit.view` tenant-wide.",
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
            description = "No declaration has this id in the tenant, or it has no minute",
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
    fun minute(
        @PathVariable("interest_declaration_id") declarationId: UUID,
    ): ResponseEntity<ByteArray> {
        val file = reads.minute(DepositCaller.tenant(), BosaPolicy, declarationId)
        return ResponseEntity
            .ok()
            .contentType(MediaType.parseMediaType(file.contentType))
            .cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
            .body(file.content)
    }

    /** Pays posted interest to the members. */
    @PostMapping("/{interest_declaration_id}/pay")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_INTEREST_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Pay declared BOSA interest",
        description =
            "Withholds the tax and pays each member the way their account says, else the way " +
                "the by-laws say, in the background. The first request fixes the tax rate. What " +
                "cannot be paid its way stays owed, is listed under `allocations`, and is tried " +
                "again when this is asked again. Requires `bosa_interest.approve`.",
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
        ApiResponse(responseCode = "200", description = "Payment asked for"),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The interest is not posted, has no minute, is all paid, or the regulatory " +
                    "pack states no tax rate",
        ),
    )
    fun pay(
        @PathVariable("interest_declaration_id") declarationId: UUID,
    ): InterestDeclarationStateResponse =
        payments.request(DepositCaller.tenant(), declarationId).toStateResponse()

    /** Reverses posted interest. */
    @PostMapping("/{interest_declaration_id}/reverse")
    @PreAuthorize("hasAuthority('${DepositPermissions.BOSA_INTEREST_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Reverse declared BOSA interest",
        description =
            "Reverses every journal of posted interest, until its payment is first asked " +
                "for. Never by the person who approved it, nor by the person who declared it " +
                "while `require_maker_checker_for_deposit_interest` is on. Requires " +
                "`bosa_interest.approve` and `journal.reverse`.",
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
        ApiResponse(responseCode = "200", description = "Interest reversed"),
        ApiResponse(
            responseCode = "403",
            description =
                "The caller declared or approved the interest, or may not reverse a journal",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No declaration of BOSA interest has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The interest is not posted, or its payment was asked for",
        ),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun reverse(
        @PathVariable("interest_declaration_id") declarationId: UUID,
        @RequestBody @Valid request: InterestReasonRequest,
    ): InterestDeclarationStateResponse =
        reversals.reverse(DepositCaller.tenant(), declarationId, request.reason).toStateResponse()
}
