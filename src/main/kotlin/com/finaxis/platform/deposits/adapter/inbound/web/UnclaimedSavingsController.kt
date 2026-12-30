package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.UnclaimedCaseResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.UnclaimedCaseStateResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.UnclaimedNoticeRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.UnclaimedReasonRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.UnclaimedReclaimRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toStateResponse
import com.finaxis.platform.deposits.application.query.UnclaimedCaseQueryService
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCaseApproval
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCaseService
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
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
 * Savings their members no longer claim (#599, ADR 0068 N10). Cases are opened at night, never by a
 * route. The reads carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are
 * their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.UNCLAIMED_SAVINGS, version = ApiPaths.VERSION)
@Tag(name = "Unclaimed savings", description = "Savings nobody claims (#599)")
@SecurityRequirement(name = "bearer-key")
@Validated
class UnclaimedSavingsController(
    private val reads: UnclaimedCaseQueryService,
    private val cases: UnclaimedCaseService,
    private val approvals: UnclaimedCaseApproval,
) {
    /** Lists cases, newest first. */
    @GetMapping
    @Operation(
        summary = "List cases of unclaimed savings",
        description =
            "Lists cases, newest first; `status=PENDING` is what awaits a second person. " +
                "Requires `savings.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Case page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(required = false) status: UnclaimedCaseStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<UnclaimedCaseResponse> {
        val result = reads.list(DepositCaller.tenant(), status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one case. */
    @GetMapping("/{unclaimed_asset_case_id}")
    @Operation(
        summary = "Read a case of unclaimed savings",
        description = "Returns one case. Requires `savings.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The case"),
        ApiResponse(
            responseCode = "404",
            description = "No case has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
    ): UnclaimedCaseResponse = reads.get(DepositCaller.tenant(), caseId).toResponse()

    /** Reads the minute of the general meeting. */
    @GetMapping("/{unclaimed_asset_case_id}/meeting-minute")
    @Operation(
        summary = "Read the general meeting's minute on unclaimed savings",
        description =
            "Returns the file, sent as an attachment and never cached. Requires `savings.view` " +
                "at the account's branch.",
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
            description = "No case has this id, or it has no minute",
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
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
    ): ResponseEntity<ByteArray> {
        val file = reads.minute(DepositCaller.tenant(), caseId)
        return ResponseEntity
            .ok()
            .contentType(MediaType.parseMediaType(file.contentType))
            .cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
            .body(file.content)
    }

    /** Records who was told, and when. */
    @PostMapping("/{unclaimed_asset_case_id}/notices")
    @PreAuthorize("hasAuthority('${DepositPermissions.UNCLAIMED_ASSET_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Record the notice of unclaimed savings",
        description =
            "Records on which days the member and, when they cannot be reached, their next of " +
                "kin were told. The notice runs from the latest of them, for the days of the " +
                "law. Requires `unclaimed_asset.manage` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The notice is recorded"),
        ApiResponse(
            responseCode = "404",
            description = "No case has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The end is proposed or decided already"),
        ApiResponse(
            responseCode = "422",
            description = "No day is stated, or one is before the case or after today",
        ),
    )
    fun notify(
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
        @RequestBody @Valid request: UnclaimedNoticeRequest,
    ): UnclaimedCaseStateResponse =
        cases
            .notify(DepositCaller.tenant(), caseId, request.memberToldOn, request.kinToldOn)
            .toStateResponse()

    /** Attaches the minute of the general meeting. The body is the file. */
    @PostMapping("/{unclaimed_asset_case_id}/meeting-minute")
    @PreAuthorize("hasAuthority('${DepositPermissions.UNCLAIMED_ASSET_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Attach the general meeting's minute on unclaimed savings",
        description =
            "The body is the file itself (not multipart): a JPEG, PNG or PDF of at most 5 " +
                "MiB, named by `Content-Type`. The end is proposed without it only where the law " +
                "asks for no meeting. A new file replaces the earlier one, which is destroyed. " +
                "Requires `unclaimed_asset.manage` at the account's branch.",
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
            description = "No case has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The end is proposed or decided already"),
        ApiResponse(
            responseCode = "422",
            description = "The file is empty, not a JPEG, PNG or PDF, or not of its type",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun attachMinute(
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
        file: HttpEntity<ByteArray>,
    ): UnclaimedCaseStateResponse =
        cases
            .attachMinute(
                DepositCaller.tenant(),
                caseId,
                // No body is an empty file, which the store refuses.
                file.body ?: ByteArray(0),
                file.headers.contentType
                    ?.let { "${it.type}/${it.subtype}" }
                    .orEmpty(),
            ).toStateResponse()

    /** Proposes that the money leaves. */
    @PostMapping("/{unclaimed_asset_case_id}/propose")
    @PreAuthorize("hasAuthority('${DepositPermissions.UNCLAIMED_ASSET_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose the end of an unclaimed savings case",
        description =
            "Proposes that the balance goes where the law says, once the notice is over. A " +
                "second person decides. Requires `unclaimed_asset.manage` at the account's " +
                "branch.",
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
        ApiResponse(responseCode = "200", description = "The end awaits a decision"),
        ApiResponse(
            responseCode = "404",
            description = "No case has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The notice runs, or the meeting's minute is missing",
        ),
    )
    fun propose(
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
    ): UnclaimedCaseStateResponse = cases.propose(DepositCaller.tenant(), caseId).toStateResponse()

    /** Takes a proposal back. */
    @PostMapping("/{unclaimed_asset_case_id}/withdraw")
    @PreAuthorize("hasAuthority('${DepositPermissions.UNCLAIMED_ASSET_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw the proposed end of a case",
        description =
            "Takes back a proposal that awaits a decision; only the person who made it may. " +
                "Requires `unclaimed_asset.manage` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The proposal is withdrawn"),
        ApiResponse(responseCode = "403", description = "The caller did not propose it"),
        ApiResponse(
            responseCode = "404",
            description = "No case has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "Nothing awaits a decision"),
    )
    fun withdraw(
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
    ): UnclaimedCaseStateResponse = cases.withdraw(DepositCaller.tenant(), caseId).toStateResponse()

    /** Sends a proposal back, with a reason. */
    @PostMapping("/{unclaimed_asset_case_id}/reject")
    @PreAuthorize("hasAuthority('${DepositPermissions.UNCLAIMED_ASSET_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject the proposed end of a case",
        description =
            "Sends the proposal back for the stated reason; never by the person who made it. " +
                "Requires `unclaimed_asset.approve` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The proposal is sent back"),
        ApiResponse(responseCode = "403", description = "The caller proposed it"),
        ApiResponse(
            responseCode = "404",
            description = "No case has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "Nothing awaits a decision"),
        ApiResponse(responseCode = "422", description = "The reason is missing or too long"),
    )
    fun reject(
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
        @RequestBody @Valid request: UnclaimedReasonRequest,
    ): UnclaimedCaseStateResponse =
        cases.reject(DepositCaller.tenant(), caseId, request.reason).toStateResponse()

    /** Approves a proposal, which empties and closes the account. */
    @PostMapping("/{unclaimed_asset_case_id}/approve")
    @PreAuthorize("hasAuthority('${DepositPermissions.UNCLAIMED_ASSET_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Approve the proposed end of a case",
        description =
            "Adds the interest the account earned, moves the whole balance to the authority or " +
                "to the society's reserve, and closes the account, with the account's branch " +
                "selected. The person who proposed may approve only while " +
                "`require_maker_checker_for_unclaimed_assets` is off. Requires " +
                "`unclaimed_asset.approve` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The money left the account"),
        ApiResponse(responseCode = "403", description = "The caller proposed it"),
        ApiResponse(
            responseCode = "404",
            description = "No case has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The member used the account since, money of it is held, or it cannot be posted",
        ),
    )
    fun approve(
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
    ): UnclaimedCaseStateResponse =
        approvals.approve(DepositCaller.tenant(), caseId).toStateResponse()

    /** Records a claim with the authority. */
    @PostMapping("/{unclaimed_asset_case_id}/reclaim")
    @PreAuthorize("hasAuthority('${DepositPermissions.UNCLAIMED_ASSET_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Record that the member claimed from the authority",
        description =
            "Ends a case whose money went to the authority, once the member got it there. " +
                "Nothing is posted. Requires `unclaimed_asset.manage` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The claim is recorded"),
        ApiResponse(
            responseCode = "404",
            description = "No case has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The money did not go to the authority"),
        ApiResponse(
            responseCode = "422",
            description = "The authority's reference is missing or too long",
        ),
    )
    fun reclaim(
        @PathVariable("unclaimed_asset_case_id") caseId: UUID,
        @RequestBody @Valid request: UnclaimedReclaimRequest,
    ): UnclaimedCaseStateResponse =
        cases
            .reclaim(DepositCaller.tenant(), caseId, request.externalReference)
            .toStateResponse()
}
