package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.AcknowledgementMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.AcknowledgementVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.ConfirmAcknowledgementRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementActCommand
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementCodeService
import com.finaxis.platform.member.domain.MemberPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val ONE = "/{member_id}/acknowledgements/{acknowledgement_id}"
private const val NOT_FOUND = "The member has no request of this id"

/** The SMS code of a member's request to agree (#548b, ADR 0062 W6). */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
class AcknowledgementCodeController(
    private val codes: AcknowledgementCodeService,
) {
    /** Sends the member another code. */
    @PostMapping("$ONE/resend")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Send a member another confirmation code",
        description =
            "Ends the code held and its tries, and texts a new one to the member's phone. A " +
                "request is sent at most 5 codes. Requires `member.capture` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A code will be sent"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "The request is not pending, has expired or `row_version` is stale, a signed " +
                    "form waits, no text can reach the member, or every code has been sent",
        ),
        ApiResponse(responseCode = "422", description = "The member may not guarantee"),
    )
    fun resend(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("acknowledgement_id") acknowledgementId: UUID,
        @RequestBody @Valid request: AcknowledgementVersionRequest,
    ): AcknowledgementMutationResponse =
        codes
            .resend(act(memberId, acknowledgementId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Confirms a request with the code the member received. */
    @PostMapping("$ONE/confirm")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Confirm a member's agreement with their code",
        description =
            "Type in the code the member received. It lasts 15 minutes and takes 5 tries; " +
                "every try counts. The member must still be eligible. Has its own rate limit. " +
                "Requires `member.capture` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Agreement confirmed"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "The request is not pending, has expired or `row_version` is stale, a signed " +
                    "form waits, or the code is missing, expired or out of tries",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The code is wrong, or the member may not guarantee",
        ),
    )
    fun confirm(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("acknowledgement_id") acknowledgementId: UUID,
        @RequestBody @Valid request: ConfirmAcknowledgementRequest,
    ): AcknowledgementMutationResponse =
        codes
            .confirm(
                act(memberId, acknowledgementId, checkNotNull(request.rowVersion)),
                checkNotNull(request.code),
            ).toMutationResponse()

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
