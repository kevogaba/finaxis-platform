package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberIdentifiersResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.ReplaceMemberIdentifiersRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.MemberIdentifierService
import com.finaxis.platform.member.application.ReplaceMemberIdentifiersCommand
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * A member's identifiers (ADR 0062 D4). The read carries no `@PreAuthorize`: the target-aware
 * [MemberQueryService] is its only gate. It is the one answer that holds identifier values, masked
 * unless the reader is the author of a draft.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberIdentifierController(
    private val identifiers: MemberIdentifierService,
    private val members: MemberQueryService,
) {
    /** Replaces a draft member's identifiers, by its author. */
    @PutMapping("/{member_id}/identifiers")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Replace a draft member's identifiers",
        description =
            "Replaces the whole set; an identifier left out is removed. Values are normalised " +
                "(a phone number to E.164, in the organisation's country when it has no `+`) and " +
                "stored encrypted. Only the person who captured the member may replace them. " +
                "Requires `member.capture` at the home branch.",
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
            description = "Identifiers replaced",
            content = [Content(schema = Schema(implementation = MemberMutationResponse::class))],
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
                "The member is not a draft, `row_version` is stale, or no data key is usable " +
                    "(`data_keys.unavailable`)",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A value is not valid for its type, a type is repeated or not held by this kind " +
                    "of member, or an expiry date is on a type that does not expire",
        ),
    )
    fun replace(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: ReplaceMemberIdentifiersRequest,
    ): MemberMutationResponse =
        identifiers
            .replace(
                ReplaceMemberIdentifiersCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    rowVersion = checkNotNull(request.rowVersion),
                    identifiers = checkNotNull(request.identifiers).map { it.toInput() },
                ),
            ).toMutationResponse()

    /** Reads a member's current identifiers. */
    @GetMapping("/{member_id}/identifiers")
    @Operation(
        summary = "Read a member's identifiers",
        description =
            "Returns the current identifiers in their normalised form. Only the person who " +
                "captured a DRAFT member gets them whole; otherwise `masked` is true and each " +
                "value shows at most its last four characters (an email its first character " +
                "and domain). Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The identifiers"),
        ApiResponse(
            responseCode = "409",
            description = "The values cannot be opened (`data_keys.unavailable`)",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun getIdentifiers(
        @PathVariable("member_id") memberId: UUID,
    ): MemberIdentifiersResponse = members.identifiers(MemberCaller.tenant(), memberId).toResponse()
}
