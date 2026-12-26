package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberExitDocumentResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberExitMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberExitResolutionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberExitResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberExitVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.RejectMemberExitCancellationRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.RequestMemberExitRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.WithdrawMemberExitRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.exit.MemberExitActCommand
import com.finaxis.platform.member.application.exit.MemberExitCompletionService
import com.finaxis.platform.member.application.exit.MemberExitDocumentService
import com.finaxis.platform.member.application.exit.MemberExitService
import com.finaxis.platform.member.application.exit.MemberExitWithdrawalService
import com.finaxis.platform.member.application.exit.RecordExitResolutionCommand
import com.finaxis.platform.member.application.exit.RejectExitCancellationCommand
import com.finaxis.platform.member.application.exit.RequestMemberExitCommand
import com.finaxis.platform.member.application.exit.WithdrawMemberExitCommand
import com.finaxis.platform.member.application.query.MemberExitQueryService
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberPermissions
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
import jakarta.validation.constraints.Min
import org.springframework.http.HttpEntity
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

private const val IDEMPOTENCY_DESCRIPTION =
    "Optional UUID; the server generates one when omitted."

private const val NOT_FOUND = "The member has no exit of this id"

private const val STALE = "The exit is over, or `row_version` is stale"

/**
 * Exits of a member: request, evidence, cancellation and completion (ADR 0062 W5). The read
 * carries no `@PreAuthorize`: the target-aware [MemberExitQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberExitController(
    private val exits: MemberExitService,
    private val withdrawals: MemberExitWithdrawalService,
    private val documents: MemberExitDocumentService,
    private val completions: MemberExitCompletionService,
    private val reads: MemberExitQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists a member's exits. */
    @GetMapping("/{member_id}/exits")
    @Operation(
        summary = "List a member's exits",
        description = "Newest first. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Exit page"),
        ApiResponse(responseCode = "400", description = "An invalid page"),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun list(
        @PathVariable("member_id") memberId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<MemberExitResponse> {
        val result = reads.list(MemberCaller.tenant(), memberId, page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Requests an exit; the member is `EXITING` at once. */
    @PostMapping("/{member_id}/exits")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_CHANGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Request a member's exit",
        description =
            "`VOLUNTARY`, `DECEASED` (individual members only) or `EXPELLED`, of an active, " +
                "dormant or suspended member, who becomes `EXITING`. A voluntary exit takes " +
                "effect after the by-law notice; the others at once. Evidence is needed to " +
                "complete, not to request. A waiting status change is decided first. " +
                "`row_version` is the member's. Requires `member_status.change` at the home " +
                "branch.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = IDEMPOTENCY_DESCRIPTION,
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "Exit requested"),
        ApiResponse(
            responseCode = "409",
            description =
                "The member's state does not allow it, a status change waits, the society has " +
                    "no business date or by-laws stating `exit_notice_days`, or `row_version` " +
                    "is stale",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The kind does not fit the member, the notice date is out of range, or the " +
                    "resolution reference is not allowed or not valid",
        ),
    )
    fun request(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: RequestMemberExitRequest,
    ): MemberExitMutationResponse =
        exits
            .request(
                RequestMemberExitCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    rowVersion = checkNotNull(request.rowVersion),
                    kind = checkNotNull(request.kind),
                    noticeGivenOn = request.noticeGivenOn,
                    resolutionReference = request.resolutionReference,
                ),
            ).toMutationResponse()

    /** States the resolution that expelled the member. */
    @PostMapping("/{member_id}/exits/{exit_id}/resolution")
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_CHANGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "State an expulsion's resolution reference",
        description =
            "Of an open `EXPELLED` exit; replaces an earlier one. `row_version` is the exit's. " +
                "Requires `member_status.change` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Reference stored"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = STALE),
        ApiResponse(
            responseCode = "422",
            description = "Not an expulsion, or the reference is not valid",
        ),
    )
    fun resolution(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("exit_id") exitId: UUID,
        @RequestBody @Valid request: MemberExitResolutionRequest,
    ): MemberExitMutationResponse =
        exits
            .recordResolution(
                RecordExitResolutionCommand(
                    act(memberId, exitId, checkNotNull(request.rowVersion)),
                    checkNotNull(request.resolutionReference),
                ),
            ).toMutationResponse()

    /** Attaches the death record or the signed request. The body is the file's bytes. */
    @PostMapping("/{member_id}/exits/{exit_id}/documents/{document_type}")
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_CHANGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Attach an exit's evidence",
        description =
            "The body is the file itself (not multipart): a JPEG, PNG or PDF of at most 5 MiB, " +
                "named by `Content-Type`. `DEATH_RECORD` for a death, `SIGNED_FORM` for a " +
                "voluntary exit. A new file replaces and destroys the earlier one. " +
                "`row_version` is the exit's. Requires `member_status.change` at the home " +
                "branch; opening the file needs `member_document.view`.",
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
        ApiResponse(
            responseCode = "201",
            description = "File attached",
            content = [
                Content(schema = Schema(implementation = MemberExitDocumentResponse::class)),
            ],
        ),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = STALE),
        ApiResponse(
            responseCode = "422",
            description =
                "The file is empty, not a JPEG, PNG or PDF, its bytes do not match its type, or " +
                    "this kind of document is not evidence of this exit",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun upload(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("exit_id") exitId: UUID,
        @PathVariable("document_type") documentType: MemberDocumentType,
        @RequestParam("row_version") @Min(0) rowVersion: Long,
        file: HttpEntity<ByteArray>,
    ): ResponseEntity<MemberExitDocumentResponse> {
        val result =
            documents.upload(
                act(memberId, exitId, rowVersion),
                documentType,
                // No body is an empty file, which the store refuses.
                UploadedFile(mediaTypeOf(file.headers.contentType), file.body ?: ByteArray(0)),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(
            MemberExitDocumentResponse(
                result.exit.id,
                result.exit.memberId,
                result.documentId,
                result.exit.status,
                result.exit.rowVersion,
            ),
        )
    }

    /** Cancels an exit, or asks to when it has taken effect. */
    @PostMapping("/{member_id}/exits/{exit_id}/withdraw")
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_CHANGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Cancel a member's exit",
        description =
            "With a reason. Before the effective date the exit is `WITHDRAWN` at once and the " +
                "member returns to their earlier state. On or after it, the exit stays " +
                "`REQUESTED` until a second person approves the cancellation. `row_version` is " +
                "the exit's. Requires `member_status.change` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Cancelled, or waiting for approval"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description = "$STALE, or a cancellation already waits",
        ),
        ApiResponse(responseCode = "422", description = "The reason shows nothing"),
    )
    fun withdraw(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("exit_id") exitId: UUID,
        @RequestBody @Valid request: WithdrawMemberExitRequest,
    ): MemberExitMutationResponse =
        withdrawals
            .withdraw(
                WithdrawMemberExitCommand(
                    act(memberId, exitId, checkNotNull(request.rowVersion)),
                    checkNotNull(request.reason),
                ),
            ).toMutationResponse()

    /** Approves a waiting cancellation. */
    @PostMapping("/{member_id}/exits/{exit_id}/withdrawal/approve")
    @PreAuthorize("hasAuthority('${MemberPermissions.EXIT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve an exit's cancellation",
        description =
            "A second person. The exit is `WITHDRAWN` and the member returns to their earlier " +
                "state. `row_version` is the exit's. Requires `member_exit.approve` at the " +
                "home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Exit cancelled"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "$STALE, or no cancellation waits"),
    )
    fun approve(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("exit_id") exitId: UUID,
        @RequestBody @Valid request: MemberExitVersionRequest,
    ): MemberExitMutationResponse =
        withdrawals
            .approve(act(memberId, exitId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Refuses a waiting cancellation. */
    @PostMapping("/{member_id}/exits/{exit_id}/withdrawal/reject")
    @PreAuthorize("hasAuthority('${MemberPermissions.EXIT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject an exit's cancellation",
        description =
            "A second person, with a reason, which is kept. The exit goes on. `row_version` " +
                "is the exit's. Requires `member_exit.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Cancellation refused"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "$STALE, or no cancellation waits"),
        ApiResponse(responseCode = "422", description = "The reason shows nothing"),
    )
    fun reject(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("exit_id") exitId: UUID,
        @RequestBody @Valid request: RejectMemberExitCancellationRequest,
    ): MemberExitMutationResponse =
        withdrawals
            .reject(
                RejectExitCancellationCommand(
                    act(memberId, exitId, checkNotNull(request.rowVersion)),
                    checkNotNull(request.reason),
                ),
            ).toMutationResponse()

    /** Takes a waiting cancellation back. */
    @PostMapping("/{member_id}/exits/{exit_id}/withdrawal/cancel")
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_CHANGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Take back an exit's cancellation",
        description =
            "Only whoever asked for it. The exit goes on. `row_version` is the exit's. Requires " +
                "`member_status.change` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Cancellation taken back"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "$STALE, or no cancellation waits"),
    )
    fun cancel(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("exit_id") exitId: UUID,
        @RequestBody @Valid request: MemberExitVersionRequest,
    ): MemberExitMutationResponse =
        withdrawals
            .cancel(act(memberId, exitId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Completes an exit; the member is `EXITED`. */
    @PostMapping("/{member_id}/exits/{exit_id}/complete")
    @PreAuthorize("hasAuthority('${MemberPermissions.EXIT_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Complete a member's exit",
        description =
            "A second person, who neither recorded the exit nor its evidence while the tenant's " +
                "switch is on. On or after the effective date, with the evidence held, nothing " +
                "waiting for approval and every product cleared. The member becomes `EXITED`, " +
                "their identifiers and employments end, and the nominees of a member who died " +
                "are told. `row_version` is the exit's. Requires `member_exit.approve` at the " +
                "home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Member exited"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "$STALE, the notice has not ended, evidence is missing, a cancellation, status " +
                    "change or member change waits, or a product is not cleared " +
                    "(`member.exit_not_cleared`, naming each product's codes)",
        ),
    )
    fun complete(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("exit_id") exitId: UUID,
        @RequestBody @Valid request: MemberExitVersionRequest,
    ): MemberExitMutationResponse =
        completions
            .complete(act(memberId, exitId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** The media type without its parameters, or empty, which the store refuses. */
    private fun mediaTypeOf(declared: MediaType?): String =
        declared?.let { "${it.type}/${it.subtype}" }.orEmpty()

    private fun act(
        memberId: UUID,
        exitId: UUID,
        rowVersion: Long,
    ) = MemberExitActCommand(MemberCaller.tenant(), memberId, exitId, rowVersion)
}
