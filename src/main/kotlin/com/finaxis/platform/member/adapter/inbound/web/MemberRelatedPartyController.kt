package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberRelatedPartiesResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.ReplaceMemberRelatedPartiesRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.MemberRelatedPartyService
import com.finaxis.platform.member.application.ReplaceRelatedPartiesCommand
import com.finaxis.platform.member.application.query.MemberRelatedPartyQueryService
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
 * A member's next of kin, nominees and beneficiaries (#539). The read carries no `@PreAuthorize`:
 * the target-aware [MemberRelatedPartyQueryService] is its only gate. Contacts and identification
 * numbers are masked unless the reader is the author of a draft.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberRelatedPartyController(
    private val parties: MemberRelatedPartyService,
    private val reads: MemberRelatedPartyQueryService,
) {
    /** Replaces a draft member's related parties, by its author. */
    @PutMapping("/{member_id}/related-parties")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Replace a draft member's next of kin, nominees and beneficiaries",
        description =
            "Replaces the whole set; a party left out is removed. A nominee needs a contact, a " +
                "share and a date of birth, and a guardian when under 18; shares may total less " +
                "than 100.00 while the member is a draft, never more. Contacts, dates of birth " +
                "and identification numbers are stored encrypted. Only the person who captured " +
                "the member may replace them. Requires `member.capture` at the home branch.",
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
            description = "Related parties replaced",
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
                "The member is not a draft, `row_version` is stale, there is no business date to " +
                    "judge a nominee's age on, or no data key is usable (`data_keys.unavailable`)",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A nominee is incomplete or has no guardian while under 18, a share is not " +
                    "allowed, invalid or takes the total over 100.00, or an identification is " +
                    "incomplete or invalid",
        ),
    )
    fun replace(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: ReplaceMemberRelatedPartiesRequest,
    ): MemberMutationResponse =
        parties
            .replace(
                ReplaceRelatedPartiesCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    rowVersion = checkNotNull(request.rowVersion),
                    parties = checkNotNull(request.relatedParties).map { it.toParty() },
                ),
            ).toMutationResponse()

    /** Reads a member's current related parties. */
    @GetMapping("/{member_id}/related-parties")
    @Operation(
        summary = "Read a member's next of kin, nominees and beneficiaries",
        description =
            "Returns the current related parties in the order they were added. Only the person " +
                "who captured a DRAFT member gets contacts and identification numbers whole; " +
                "otherwise `masked` is true and each shows at most its last four characters. " +
                "Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The related parties"),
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
    fun getRelatedParties(
        @PathVariable("member_id") memberId: UUID,
    ): MemberRelatedPartiesResponse =
        reads.relatedParties(MemberCaller.tenant(), memberId).toResponse()
}
