package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.AcknowledgementMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.AcknowledgementResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.AcknowledgementVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.GuarantorEligibilityResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementActCommand
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementDeskService
import com.finaxis.platform.member.application.query.AcknowledgementQueryService
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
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
import org.springframework.http.MediaType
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

private const val ONE = "/{member_id}/acknowledgements/{acknowledgement_id}"
private const val NOT_FOUND = "The member has no request of this id"
private const val REFUSED =
    "The request is not pending, has expired or `row_version` is stale"

/**
 * A member's requests to agree and whether they may guarantee (ADR 0062 D12, W6). A product opens
 * a request; staff record the answer here. The reads carry no `@PreAuthorize`: the target-aware
 * [AcknowledgementQueryService] is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class AcknowledgementController(
    private val desk: AcknowledgementDeskService,
    private val reads: AcknowledgementQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists a member's requests. */
    @GetMapping("/{member_id}/acknowledgements")
    @Operation(
        summary = "List a member's acknowledgement requests",
        description =
            "Newest first. A pending request past `expires_at` reads EXPIRED. Requires " +
                "`member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Request page"),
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
    ): ApiPage<AcknowledgementResponse> {
        val result = reads.list(MemberCaller.tenant(), memberId, page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse(result.smsAvailable) }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads whether a member may guarantee. */
    @GetMapping("/{member_id}/guarantor-eligibility")
    @Operation(
        summary = "Read whether a member may guarantee",
        description =
            "An individual member with no restriction on their standing and nothing held " +
                "against them by a product. It says nothing about an amount. Requires " +
                "`member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The eligibility"),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun eligibility(
        @PathVariable("member_id") memberId: UUID,
    ): GuarantorEligibilityResponse =
        reads.eligibility(MemberCaller.tenant(), memberId).toResponse()

    /** Uploads the scan of the form a member signed. The body is the file's bytes. */
    @PostMapping("$ONE/signed-form")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Upload a member's signed agreement form",
        description =
            "The body is the file itself (not multipart): a JPEG, PNG or PDF of at most 5 MiB, " +
                "named by `Content-Type`. Unless the tenant stores " +
                "`require_maker_checker_for_guarantor_forms` as false, the request then waits " +
                "for a second person; otherwise it is CONFIRMED. The member must be eligible. " +
                "`row_version` is the request's. Requires `member.capture` at the home branch.",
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
        ApiResponse(responseCode = "200", description = "Form recorded"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description = "$REFUSED, or a form already waits",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The member may not guarantee, or the file is not a JPEG, PNG or PDF",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun signedForm(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("acknowledgement_id") acknowledgementId: UUID,
        @RequestParam("row_version") @Min(0) rowVersion: Long,
        file: HttpEntity<ByteArray>,
    ): AcknowledgementMutationResponse {
        val declared =
            file.headers.contentType
                ?.let { "${it.type}/${it.subtype}" }
                .orEmpty()
        // No body is an empty file, which the store refuses.
        val upload = UploadedFile(declared, file.body ?: ByteArray(0))
        return desk
            .recordSignedForm(act(memberId, acknowledgementId, rowVersion), upload)
            .toMutationResponse()
    }

    /** Confirms a waiting form, as a second person. */
    @PostMapping("$ONE/signed-form/confirm")
    @PreAuthorize("hasAuthority('${MemberPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Confirm a signed agreement form",
        description =
            "A second person confirms the form another uploaded; the member must still be " +
                "eligible. Requires `member.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Agreement confirmed"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "$REFUSED, or no form waits"),
        ApiResponse(responseCode = "422", description = "The member may not guarantee"),
    )
    fun confirm(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("acknowledgement_id") acknowledgementId: UUID,
        @RequestBody @Valid request: AcknowledgementVersionRequest,
    ): AcknowledgementMutationResponse =
        desk
            .confirm(act(memberId, acknowledgementId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Sends a waiting form back. */
    @PostMapping("$ONE/signed-form/return")
    @PreAuthorize("hasAuthority('${MemberPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Return a signed agreement form",
        description =
            "Destroys the scan and leaves the request pending, for another upload. Requires " +
                "`member.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Form returned"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "$REFUSED, or no form waits"),
    )
    fun returnForm(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("acknowledgement_id") acknowledgementId: UUID,
        @RequestBody @Valid request: AcknowledgementVersionRequest,
    ): AcknowledgementMutationResponse =
        desk
            .returnForm(act(memberId, acknowledgementId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Records that a member declines. */
    @PostMapping("$ONE/decline")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Record that a member declines",
        description = "Requires `member.capture` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Declined"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = REFUSED),
    )
    fun decline(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("acknowledgement_id") acknowledgementId: UUID,
        @RequestBody @Valid request: AcknowledgementVersionRequest,
    ): AcknowledgementMutationResponse =
        desk
            .decline(act(memberId, acknowledgementId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Withdraws a request. */
    @PostMapping("$ONE/cancel")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Cancel an acknowledgement request",
        description = "Requires `member.capture` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Cancelled"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = REFUSED),
    )
    fun cancel(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("acknowledgement_id") acknowledgementId: UUID,
        @RequestBody @Valid request: AcknowledgementVersionRequest,
    ): AcknowledgementMutationResponse =
        desk
            .cancel(act(memberId, acknowledgementId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    private fun act(
        memberId: UUID,
        acknowledgementId: UUID,
        rowVersion: Long,
    ) = AcknowledgementActCommand(
        MemberCaller.tenant(),
        memberId,
        acknowledgementId,
        rowVersion,
    )
}
