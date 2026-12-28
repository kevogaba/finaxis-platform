package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberImportDetailResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberImportMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberImportResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberImportVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.RejectMemberImportRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.imports.MemberImportActCommand
import com.finaxis.platform.member.application.imports.MemberImportService
import com.finaxis.platform.member.application.imports.RejectMemberImportCommand
import com.finaxis.platform.member.application.query.MemberImportQueryService
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.ImportBatchStatus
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
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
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

private const val CSV = "text/csv"
private const val NOT_FOUND = "The society has no import of this id"
private const val MAY_READ =
    "hasAnyAuthority('${MemberPermissions.IMPORT}', '${MemberPermissions.IMPORT_APPROVE}')"
private const val READ_NOTE =
    "Requires `member.import` or `member.import_approve` tenant-wide."

/** Legacy member imports (#549): upload, dry run, report, withdraw and reject. */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBER_IMPORTS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberImportController(
    private val imports: MemberImportService,
    private val reads: MemberImportQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Uploads a file and asks for its dry run. The body is the file's bytes. */
    @PostMapping(consumes = [CSV])
    @PreAuthorize("hasAuthority('${MemberPermissions.IMPORT}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Upload a legacy member file",
        description =
            "The body is the file itself: UTF-8 CSV of at most 5 MiB and 2,000 members, in the " +
                "layout of `GET .../template`. The dry run runs after the answer: read the " +
                "import until it is no longer VALIDATING. A file with errors becomes INVALID " +
                "and is destroyed. One import is open at a time. Requires `member.import` " +
                "tenant-wide.",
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
                        mediaType = CSV,
                        schema = Schema(type = "string", format = "binary"),
                    ),
                ],
            ),
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "201",
            description = "File stored; the dry run is queued",
            content = [
                Content(schema = Schema(implementation = MemberImportMutationResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "An import is already open, or the society has no business date",
        ),
        ApiResponse(responseCode = "422", description = "The file is empty or not UTF-8 text"),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun upload(file: HttpEntity<ByteArray>): ResponseEntity<MemberImportMutationResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(
                imports
                    .upload(MemberCaller.tenant(), file.body ?: ByteArray(0))
                    .toMutationResponse(),
            )

    /** Lists the society's imports, newest first. */
    @GetMapping
    @PreAuthorize(MAY_READ)
    @Operation(summary = "List member imports", description = READ_NOTE)
    @ApiResponses(ApiResponse(responseCode = "200", description = "A page of imports"))
    fun list(
        @Parameter(description = "Only imports in this state.")
        @RequestParam("status", required = false) status: String?,
        @RequestParam("page", defaultValue = "0") page: Int,
        @RequestParam("size", defaultValue = "25") size: Int,
    ): ApiPage<MemberImportResponse> {
        val result = reads.list(MemberCaller.tenant(), parse(status), page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** The column notes a file is built from. */
    @GetMapping("/template", produces = [CSV])
    @PreAuthorize(MAY_READ)
    @Operation(
        summary = "Download the member import layout",
        description =
            "One comment line per record type naming its columns in order. Dates are " +
                "dd-MM-yyyy. The member line's `exit_reason` is optional, for an exited " +
                "member only; one stated as DECEASED is never sent a message. $READ_NOTE",
    )
    @ApiResponses(ApiResponse(responseCode = "200", description = "The layout"))
    fun template(): ResponseEntity<String> =
        download("member-import-template.csv", reads.template(MemberCaller.tenant()))

    /** One import with its counts. */
    @GetMapping("/{import_id}")
    @PreAuthorize(MAY_READ)
    @Operation(summary = "Read a member import", description = READ_NOTE)
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The import"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun detail(
        @PathVariable("import_id") importId: UUID,
    ): MemberImportDetailResponse {
        val detail = reads.detail(MemberCaller.tenant(), importId).toResponse()
        return detail.copy(batch = people.name(detail.batch))
    }

    /** The dry run's findings. */
    @GetMapping("/{import_id}/report", produces = [CSV])
    @PreAuthorize(MAY_READ)
    @Operation(
        summary = "Download a member import's dry-run report",
        description =
            "CSV of line, severity, code and column, at most 5,000 findings with errors first. " +
                "It holds no value of the file. $READ_NOTE",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The findings"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "The dry run has not finished"),
    )
    fun report(
        @PathVariable("import_id") importId: UUID,
    ): ResponseEntity<String> =
        download(
            "member-import-$importId.csv",
            reads.report(MemberCaller.tenant(), importId),
        )

    /** Takes back a file, by whoever uploaded it. */
    @PostMapping("/{import_id}/withdraw")
    @PreAuthorize("hasAuthority('${MemberPermissions.IMPORT}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a member import",
        description =
            "Only by whoever uploaded the file, while it is VALIDATING, PENDING or APPROVED " +
                "and not yet applied. The file is destroyed. Requires `member.import` " +
                "tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Withdrawn"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description = "Not VALIDATING, PENDING or APPROVED, or `row_version` is stale",
        ),
    )
    fun withdraw(
        @PathVariable("import_id") importId: UUID,
        @RequestBody @Valid request: MemberImportVersionRequest,
    ): MemberImportMutationResponse =
        imports.withdraw(act(importId, checkNotNull(request.rowVersion))).toMutationResponse()

    /** Approves a file that passed its dry run; it is applied after the answer. */
    @PostMapping("/{import_id}/approve")
    @PreAuthorize("hasAuthority('${MemberPermissions.IMPORT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a member import",
        description =
            "A second person unless the tenant's switch is off, while it is PENDING. The " +
                "file is applied after the answer, all of it or nothing: read the import until " +
                "it is APPLIED or FAILED. The file is checked again first, and an error " +
                "fails the batch. Requires `member.import_approve` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Approved; the apply is queued"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "Not PENDING, or `row_version` is stale"),
    )
    fun approve(
        @PathVariable("import_id") importId: UUID,
        @RequestBody @Valid request: MemberImportVersionRequest,
    ): MemberImportMutationResponse =
        imports.approve(act(importId, checkNotNull(request.rowVersion))).toMutationResponse()

    /** Refuses a file that passed its dry run. */
    @PostMapping("/{import_id}/reject")
    @PreAuthorize("hasAuthority('${MemberPermissions.IMPORT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a member import",
        description =
            "A second person unless the tenant's switch is off, with a reason, while it is " +
                "PENDING. The file is destroyed. Requires `member.import_approve` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Rejected"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "Not PENDING, or `row_version` is stale"),
        ApiResponse(responseCode = "422", description = "The reason shows nothing"),
    )
    fun reject(
        @PathVariable("import_id") importId: UUID,
        @RequestBody @Valid request: RejectMemberImportRequest,
    ): MemberImportMutationResponse =
        imports
            .reject(
                RejectMemberImportCommand(
                    act(importId, checkNotNull(request.rowVersion)),
                    checkNotNull(request.reason),
                ),
            ).toMutationResponse()

    private fun act(
        importId: UUID,
        rowVersion: Long,
    ) = MemberImportActCommand(MemberCaller.tenant(), importId, rowVersion)

    private fun download(
        name: String,
        csv: String,
    ): ResponseEntity<String> =
        ResponseEntity
            .ok()
            .contentType(MediaType("text", "csv", Charsets.UTF_8))
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition
                    .attachment()
                    .filename(name)
                    .build()
                    .toString(),
            ).cacheControl(CacheControl.noStore())
            .body(csv)

    private fun parse(status: String?): ImportBatchStatus? {
        if (status.isNullOrEmpty()) return null
        return ImportBatchStatus.entries.firstOrNull { it.name == status }
            ?: throw InvalidRequestException(
                "invalid_parameter",
                "The status parameter is not one the list takes.",
            )
    }
}
