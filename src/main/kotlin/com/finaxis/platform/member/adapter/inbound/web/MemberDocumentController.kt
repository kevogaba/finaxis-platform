package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberDocumentMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberDocumentsResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.RemoveMemberDocumentRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.UpdateMemberDocumentRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.MemberDocumentService
import com.finaxis.platform.member.application.RemoveMemberDocumentCommand
import com.finaxis.platform.member.application.UpdateMemberDocumentCommand
import com.finaxis.platform.member.application.UploadMemberDocumentCommand
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.query.MemberDocumentQueryService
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
import org.springframework.http.CacheControl
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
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
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

private const val UPLOAD_PATH = "/{member_id}/documents/{document_type}"

/**
 * The documents of a member (ADR 0062 D7). The reads carry no `@PreAuthorize`: the target-aware
 * [MemberDocumentQueryService] is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberDocumentController(
    private val documents: MemberDocumentService,
    private val members: MemberDocumentQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Adds a file to a draft member, by its author. The body is the file's bytes. */
    @PostMapping(UPLOAD_PATH)
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Upload a draft member's document",
        description =
            "The body is the file itself (not multipart): a JPEG, PNG or PDF of at most 5 MiB, " +
                "named by `Content-Type`. A new PHOTO or SIGNATURE replaces the current one; " +
                "other types hold up to 5 current files. A replaced file is destroyed. " +
                "`row_version` is the member's, so uploads run one after another. Only the " +
                "person who captured the member may upload. Requires `member.capture` at the " +
                "home branch.",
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
        ApiResponse(
            responseCode = "201",
            description = "Document added",
            content = [
                Content(schema = Schema(implementation = MemberDocumentMutationResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the capture tenant-wide. " +
                    "Any other caller gets the 403 for an unknown or invisible member.",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The member is not a draft, `row_version` is stale, or it holds 5 files of " +
                    "this type",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The file is empty, not a JPEG, PNG or PDF, or its bytes do not match its " +
                    "type, or this kind of document is not added to an application",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun upload(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("document_type") documentType: MemberDocumentType,
        @RequestParam("row_version") @Min(0) rowVersion: Long,
        @Parameter(description = "dd-MM-yyyy")
        @RequestParam("expires_on", required = false) expiresOn: String?,
        file: HttpEntity<ByteArray>,
    ): ResponseEntity<MemberDocumentMutationResponse> {
        val change =
            documents.upload(
                UploadMemberDocumentCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    rowVersion = rowVersion,
                    type = documentType,
                    expiresOn = expiresOn?.let(::parseExpiry),
                    // No body is an empty file, which the store refuses.
                    file =
                        UploadedFile(
                            mediaTypeOf(file.headers.contentType),
                            file.body ?: ByteArray(0),
                        ),
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(change.toResponse())
    }

    /** States a document's expiry date and payment reference. */
    @PatchMapping("/{member_id}/documents/{document_id}")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Change a draft member's document",
        description =
            "Sets both the expiry date and the payment reference: one that is omitted or null " +
                "is cleared. Only a PROOF_OF_PAYMENT has a reference. Only the person who " +
                "captured the member may change it. Requires `member.capture` at the home " +
                "branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Document changed"),
        ApiResponse(
            responseCode = "404",
            description = "The member has no current document of this id",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The member is not a draft, or `row_version` is stale",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A reference on another kind of document, or one that is not valid",
        ),
    )
    fun update(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("document_id") documentId: UUID,
        @RequestBody @Valid request: UpdateMemberDocumentRequest,
    ): MemberDocumentMutationResponse =
        documents
            .update(
                UpdateMemberDocumentCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    documentId = documentId,
                    rowVersion = checkNotNull(request.rowVersion),
                    expiresOn = request.expiresOn,
                    paymentReference = request.paymentReference,
                ),
            ).toResponse()

    /** Removes a document from a draft member and destroys its file. */
    @PostMapping("/{member_id}/documents/{document_id}/remove")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Remove a draft member's document",
        description =
            "Takes the document off the draft and destroys its file. Only the person who " +
                "captured the member may remove it. Requires `member.capture` at the home " +
                "branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Document removed"),
        ApiResponse(
            responseCode = "404",
            description = "The member has no current document of this id",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The member is not a draft, or `row_version` is stale",
        ),
    )
    fun remove(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("document_id") documentId: UUID,
        @RequestBody @Valid request: RemoveMemberDocumentRequest,
    ): MemberDocumentMutationResponse =
        documents
            .remove(
                RemoveMemberDocumentCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    documentId = documentId,
                    rowVersion = checkNotNull(request.rowVersion),
                ),
            ).toResponse()

    /** Lists a member's current documents. */
    @GetMapping("/{member_id}/documents")
    @Operation(
        summary = "List a member's documents",
        description =
            "Returns the metadata of the current documents, never a file: its kind and size, " +
                "whether a payment reference is withheld, and whether you may open it. " +
                "Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The documents"),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun list(
        @PathVariable("member_id") memberId: UUID,
    ): MemberDocumentsResponse {
        val held = members.documents(MemberCaller.tenant(), memberId).toResponse()
        return held.copy(documents = people.name(held.documents))
    }

    /** Reads a document's file. */
    @GetMapping("/{member_id}/documents/{document_id}/content")
    @Operation(
        summary = "Read a member's document",
        description =
            "Returns the file, sent as an attachment and never cached. A PHOTO or SIGNATURE " +
                "needs `member.view`; any other type also needs `member_document.view` at the " +
                "home branch, except for the author of a draft, and each opening is recorded " +
                "in the audit log. Rate-limited by `member-document-content`.",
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
            description = "The member has no current document of this id",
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
    fun content(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("document_id") documentId: UUID,
    ): ResponseEntity<ByteArray> {
        val file = members.content(MemberCaller.tenant(), memberId, documentId)
        return ResponseEntity
            .ok()
            .contentType(MediaType.parseMediaType(file.contentType))
            .cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
            .body(file.content)
    }

    /** The media type without its parameters, or empty, which the store refuses. */
    private fun mediaTypeOf(declared: MediaType?): String =
        declared?.let { "${it.type}/${it.subtype}" }.orEmpty()

    private fun parseExpiry(raw: String): LocalDate =
        try {
            LocalDate.parse(raw, ApiDateFormats.DATE)
        } catch (_: DateTimeParseException) {
            throw InvalidRequestException(
                code = "invalid_parameter",
                safeDetail = "The expires_on parameter must be a date as dd-MM-yyyy.",
            )
        }
}
