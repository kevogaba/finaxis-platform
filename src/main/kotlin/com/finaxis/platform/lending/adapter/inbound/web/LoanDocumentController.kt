package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanApplicationVersionRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanDocumentChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanDocumentsResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.applications.LoanDocumentService
import com.finaxis.platform.lending.application.applications.LoanFile
import com.finaxis.platform.lending.application.query.LoanDocumentQueryService
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanDocumentType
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

/**
 * The files of a loan application (#608, ADR 0069 N4). The reads carry no `@PreAuthorize`: the
 * target-aware [LoanDocumentQueryService] is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_APPLICATIONS, version = ApiPaths.VERSION)
@Tag(name = "Loan applications", description = "What members ask for and who decides (#608)")
@SecurityRequirement(name = "bearer-key")
@Validated
class LoanDocumentController(
    private val documents: LoanDocumentService,
    private val queries: LoanDocumentQueryService,
) {
    /** Lists them. */
    @GetMapping("/{loan_application_id}/documents")
    @Operation(
        summary = "List the files of a loan application",
        description =
            "Returns the kind and size of each file, never a file. Requires `loan.view`, " +
                "target-aware.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description =
                "The files",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such application; answered only to a tenant-wide holder. Any other caller " +
                    "gets the 403 for an unknown or invisible one.",
        ),
    )
    fun list(
        @PathVariable("loan_application_id") id: UUID,
    ): LoanDocumentsResponse = queries.list(LendingCaller.tenant(), id).toResponse()

    /** Adds one. The body is the file's bytes. */
    @PostMapping("/{loan_application_id}/documents/{document_type}")
    @PreAuthorize("hasAuthority('${LendingPermissions.APPLICATION_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Add a file to a loan application",
        description =
            "The body is the file itself (not multipart): a JPEG, PNG or PDF of at most 5 MiB, " +
                "named by `Content-Type`. APPLICATION_FORM, PROOF_OF_INCOME and OTHER are " +
                "added to a draft by the person who wrote it down; EMPLOYER_CONFIRMATION and " +
                "MINUTE while it is in review. At most 20 files. Requires " +
                "`loan_application.capture` at its branch.",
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
            description =
                "Added",
            content = [
                Content(
                    schema = Schema(implementation = LoanDocumentChangeResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such application; answered only to a tenant-wide holder. Any other caller " +
                    "gets the 403 for an unknown or invisible one.",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The state of the application does not allow it, `row_version` is stale, or it " +
                    "holds 20 files",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The file is empty or not what it says, or this kind is added otherwise",
        ),
        ApiResponse(
            responseCode = "503",
            description =
                "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun add(
        @PathVariable("loan_application_id") id: UUID,
        @PathVariable("document_type") documentType: LoanDocumentType,
        @RequestParam("row_version") @Min(0) rowVersion: Long,
        file: HttpEntity<ByteArray>,
    ): ResponseEntity<LoanDocumentChangeResponse> {
        val change =
            documents.add(
                LendingCaller.tenant(),
                LoanApplicationTarget(id, rowVersion),
                documentType,
                // No body is an empty file, which the store refuses.
                LoanFile(file.body ?: ByteArray(0), mediaTypeOf(file.headers.contentType)),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(change.toResponse())
    }

    /** Takes one off a draft. */
    @PostMapping("/{loan_application_id}/documents/{loan_document_id}/remove")
    @PreAuthorize("hasAuthority('${LendingPermissions.APPLICATION_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Remove a file of a loan application",
        description =
            "Takes a file off a draft and destroys it, by the person who wrote the draft down. " +
                "Requires `loan_application.capture` at its branch.",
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
                "Removed",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "The application has no such file, or there is no such application",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "It is no draft, or `row_version` is stale",
        ),
    )
    fun remove(
        @PathVariable("loan_application_id") id: UUID,
        @PathVariable("loan_document_id") documentId: UUID,
        @RequestBody @Valid request: LoanApplicationVersionRequest,
    ): LoanDocumentChangeResponse =
        documents
            .remove(
                LendingCaller.tenant(),
                LoanApplicationTarget(id, checkNotNull(request.rowVersion)),
                documentId,
            ).toResponse()

    /** Reads one. */
    @GetMapping("/{loan_application_id}/documents/{loan_document_id}/content")
    @Operation(
        summary = "Read a file of a loan application",
        description =
            "Returns the file as an attachment that is never cached. Requires `loan.view` and " +
                "`loan_finances.view` at the branch, or that you wrote the draft down. Each " +
                "opening is recorded in the audit log. Rate-limited by " +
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
        ApiResponse(responseCode = "404", description = "The application has no such file"),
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
        @PathVariable("loan_application_id") id: UUID,
        @PathVariable("loan_document_id") documentId: UUID,
    ): ResponseEntity<ByteArray> {
        val file = queries.content(LendingCaller.tenant(), id, documentId)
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
}
