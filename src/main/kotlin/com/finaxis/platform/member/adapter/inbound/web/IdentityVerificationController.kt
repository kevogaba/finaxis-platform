package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.IdentityVerificationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.RecordIdentityVerificationRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.IdentityVerificationService
import com.finaxis.platform.member.application.VerifyIdentifierCommand
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.application.query.MemberQueryService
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
import org.springframework.http.HttpStatus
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

/**
 * The checks of a member's identifiers (ADR 0062 D8). The read carries no `@PreAuthorize`: the
 * target-aware [MemberQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class IdentityVerificationController(
    private val verification: IdentityVerificationService,
    private val members: MemberQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Records a check of a submitted member's identifier. */
    @PostMapping("/{member_id}/identifiers/{identifier_id}/verifications")
    @PreAuthorize("hasAuthority('${MemberPermissions.IDENTITY_VERIFY}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Record an identity verification",
        description =
            "Records the check of a member's current identifier (not a phone number or email " +
                "address) against a document: of a SUBMITTED application, or of an ACTIVE, " +
                "DORMANT or SUSPENDED imported member whose number is not yet verified. To " +
                "verify, type the number from the document: it is normalised and must match " +
                "the recorded one. Whoever captured or submitted the application cannot verify " +
                "it unless the tenant's switch " +
                "`require_maker_checker_for_identity_verification` is off, nor can " +
                "whoever uploaded or approved an imported member's file unless the " +
                "tenant switched that second person off. Requires `member_identity.verify` at " +
                "the home branch.",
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
            responseCode = "201",
            description = "Verification recorded",
            content = [Content(schema = Schema(implementation = MemberMutationResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such member (answered only to a tenant-wide holder) or no such current " +
                    "identifier of the member",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The member is not open to the check, an imported member's number is already " +
                    "verified, `row_version` is stale, there is no business date, or no data " +
                    "key is usable (`data_keys.unavailable`)",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A phone or email identifier, a missing or invalid `document_number`, or one " +
                    "that does not match the recorded identifier",
        ),
    )
    fun record(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("identifier_id") identifierId: UUID,
        @RequestBody @Valid request: RecordIdentityVerificationRequest,
    ): ResponseEntity<MemberMutationResponse> {
        val member =
            verification.verify(
                VerifyIdentifierCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    identifierId = identifierId,
                    rowVersion = checkNotNull(request.rowVersion),
                    outcome = checkNotNull(request.outcome),
                    documentSeen = checkNotNull(request.documentSeen),
                    documentNumber = request.documentNumber,
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(member.toMutationResponse())
    }

    /** Lists the checks of one identifier, newest first. */
    @GetMapping("/{member_id}/identifiers/{identifier_id}/verifications")
    @Operation(
        summary = "List an identifier's verifications",
        description =
            "Lists the checks of one of the member's identifiers, current or superseded, newest " +
                "first. It holds no identifier value. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Verification page"),
        ApiResponse(
            responseCode = "404",
            description =
                "No such member (answered only to a tenant-wide holder) or no such identifier " +
                    "of the member",
        ),
    )
    fun list(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("identifier_id") identifierId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<IdentityVerificationResponse> {
        val result =
            members.verifications(MemberCaller.tenant(), memberId, identifierId, page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }
}
