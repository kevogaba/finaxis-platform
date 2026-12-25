package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberChangeDocumentMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberChangeVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.change.MemberChangeActCommand
import com.finaxis.platform.member.application.change.MemberChangeDocumentService
import com.finaxis.platform.member.application.change.UploadChangeDocumentCommand
import com.finaxis.platform.member.application.query.MemberChangeQueryService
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
import jakarta.validation.constraints.Size
import org.springframework.http.CacheControl
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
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
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

private const val CHANGE_UPLOAD_PATH =
    "/{member_id}/changes/{change_id}/documents/{document_type}"

private const val MAX_REPLACED = 5

/**
 * The files proposed with a change to an admitted member (ADR 0062 D7, P12). The read carries no
 * `@PreAuthorize`: the target-aware [MemberChangeQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberChangeDocumentController(
    private val documents: MemberChangeDocumentService,
    private val reads: MemberChangeQueryService,
) {
    /** Attaches a file to a pending change, by its proposer. The body is the file's bytes. */
    @PostMapping(CHANGE_UPLOAD_PATH)
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Attach a file to a change",
        description =
            "The body is the file itself (not multipart): a JPEG, PNG or PDF of at most 5 MiB, " +
                "named by `Content-Type`. The change must have declared `documents`. A new " +
                "PHOTO or SIGNATURE replaces the proposed one; other types hold up to 5. " +
                "`replaces` names the member's current documents of the same type that the " +
                "file supersedes on approval; any other current document stays current (except " +
                "a PHOTO or SIGNATURE, which is always replaced). " +
                "`row_version` is the change's. Only the proposer may attach. Requires " +
                "`member.capture` at the home branch.",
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
            description = "File attached",
            content = [
                Content(
                    schema = Schema(implementation = MemberChangeDocumentMutationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "The member has no change of this id",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The change is not pending, `row_version` is stale, it declared no documents, " +
                    "or approval would leave the member more than 5 files of this type",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The file is empty, not a JPEG, PNG or PDF, or its bytes do not match its " +
                    "type, this kind of document is not attached to a change, or `replaces` " +
                    "names something that is not a current document of this member and type",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    @Suppress("LongParameterList") // Three path variables, three query parameters and the body.
    fun upload(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("change_id") changeId: UUID,
        @PathVariable("document_type") documentType: MemberDocumentType,
        @RequestParam("row_version") @Min(0) rowVersion: Long,
        @Parameter(description = "dd-MM-yyyy")
        @RequestParam("expires_on", required = false) expiresOn: String?,
        @Parameter(
            description =
                "Ids of the member's current documents of this type that the file replaces; " +
                    "repeat the parameter for each.",
        )
        @RequestParam("replaces", required = false)
        @Size(max = MAX_REPLACED)
        replaces: List<UUID>?,
        file: HttpEntity<ByteArray>,
    ): ResponseEntity<MemberChangeDocumentMutationResponse> {
        val change =
            documents.upload(
                UploadChangeDocumentCommand(
                    act =
                        MemberChangeActCommand(
                            MemberCaller.tenant(),
                            memberId,
                            changeId,
                            rowVersion,
                        ),
                    type = documentType,
                    expiresOn = expiresOn?.let(::parseExpiry),
                    // No body is an empty file, which the store refuses.
                    file =
                        UploadedFile(
                            mediaTypeOf(file.headers.contentType),
                            file.body ?: ByteArray(0),
                        ),
                    replaces = replaces.orEmpty().toSet(),
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(change.toResponse())
    }

    /** Takes a file off a pending change and destroys it. */
    @PostMapping("/{member_id}/changes/{change_id}/documents/{document_id}/remove")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Remove a file from a change",
        description =
            "Only the proposer, while the change is pending. `row_version` is the change's. " +
                "Requires `member.capture` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "File removed"),
        ApiResponse(
            responseCode = "404",
            description = "The change has no file of this id",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The change is not pending, or `row_version` is stale",
        ),
    )
    fun remove(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("change_id") changeId: UUID,
        @PathVariable("document_id") documentId: UUID,
        @RequestBody @Valid request: MemberChangeVersionRequest,
    ): MemberChangeDocumentMutationResponse =
        documents
            .remove(
                MemberChangeActCommand(
                    MemberCaller.tenant(),
                    memberId,
                    changeId,
                    checkNotNull(request.rowVersion),
                ),
                documentId,
            ).toResponse()

    /** Reads a proposed file. */
    @GetMapping("/{member_id}/changes/{change_id}/documents/{document_id}/content")
    @Operation(
        summary = "Read a file proposed with a change",
        description =
            "Returns the file, sent as an attachment and never cached. A PHOTO or SIGNATURE " +
                "needs `member.view`; any other type also needs `member_document.view` at the " +
                "home branch, and each opening is recorded in the audit log. Rate-limited by " +
                "`member-document-content`.",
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
            description = "The change has no file of this id",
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
        @PathVariable("change_id") changeId: UUID,
        @PathVariable("document_id") documentId: UUID,
    ): ResponseEntity<ByteArray> {
        val file = reads.content(MemberCaller.tenant(), memberId, changeId, documentId)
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
