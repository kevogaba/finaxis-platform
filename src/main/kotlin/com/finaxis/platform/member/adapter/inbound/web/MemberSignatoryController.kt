package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberMandateResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberSignatoriesResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.ReplaceMemberSignatoriesRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.MemberSignatoryService
import com.finaxis.platform.member.application.ReplaceMemberSignatoriesCommand
import com.finaxis.platform.member.application.query.MemberSignatoryQueryService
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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The signatories and mandate of a joint, group or company member (ADR 0062). The read carries no
 * `@PreAuthorize`: the target-aware [MemberSignatoryQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberSignatoryController(
    private val signatories: MemberSignatoryService,
    private val members: MemberSignatoryQueryService,
) {
    /** Replaces a draft member's mandate rule and signatories, by its author. */
    @PutMapping("/{member_id}/signatories")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Replace a draft member's signatories",
        description =
            "Replaces the mandate rule and the whole set of signatories of a JOINT, GROUP or " +
                "CORPORATE member; a signatory left out is removed. Each signatory is an " +
                "individual member. A draft may hold too few: the count is checked at " +
                "submission. Only the person who captured the member may replace them. " +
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
            description = "Signatories replaced",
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
            description = "The member is not a draft, or `row_version` is stale",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The member is an individual, a signatory is repeated, or a signatory is not an " +
                    "individual member of the organisation",
        ),
    )
    fun replace(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: ReplaceMemberSignatoriesRequest,
    ): MemberMutationResponse =
        signatories
            .replace(
                ReplaceMemberSignatoriesCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    rowVersion = checkNotNull(request.rowVersion),
                    mandateRule = checkNotNull(request.mandateRule),
                    signatories = checkNotNull(request.signatories).map { it.toInput() },
                ),
            ).toMutationResponse()

    /** Reads a member's mandate and signatories. */
    @GetMapping("/{member_id}/signatories")
    @Operation(
        summary = "Read a member's signatories",
        description =
            "Returns the mandate rule and current signatories. A signatory who is suspended, " +
                "leaving or gone has `counts_towards_mandate` false, and `mandate_satisfied` is " +
                "false when too few remain for the rule. A signatory of a branch the caller " +
                "cannot view has no name or number. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The signatories"),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun getSignatories(
        @PathVariable("member_id") memberId: UUID,
    ): MemberSignatoriesResponse = members.signatories(MemberCaller.tenant(), memberId).toResponse()

    /** Lists the members a member signs for. */
    @GetMapping("/{member_id}/mandates")
    @Operation(
        summary = "List whom a member signs for",
        description =
            "Returns each member that currently records this one as a signatory, with the role " +
                "held, by name. Members of branches the caller cannot view are neither listed " +
                "nor counted. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Page of members signed for"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun getMandates(
        @PathVariable("member_id") memberId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<MemberMandateResponse> {
        val result = members.mandates(MemberCaller.tenant(), memberId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }
}
