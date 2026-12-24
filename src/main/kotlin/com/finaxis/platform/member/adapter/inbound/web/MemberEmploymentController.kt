package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberEmploymentsResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.ReplaceMemberEmploymentsRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.MemberEmploymentService
import com.finaxis.platform.member.application.ReplaceMemberEmploymentsCommand
import com.finaxis.platform.member.application.query.MemberEmploymentQueryService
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
 * A member's employments (#540). The read carries no `@PreAuthorize`: the target-aware
 * [MemberEmploymentQueryService] is its only gate. It is the one answer that holds payroll
 * numbers, masked unless the reader is the author of a draft.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberEmploymentController(
    private val employments: MemberEmploymentService,
    private val reads: MemberEmploymentQueryService,
) {
    /** Replaces a draft member's employments, by its author. */
    @PutMapping("/{member_id}/employments")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Replace a draft member's employments",
        description =
            "Replaces the whole set; an employment left out is removed. Payroll numbers are " +
                "stored encrypted. An employer that is not ACTIVE takes no new employment, and " +
                "an existing one may only be kept or closed. Only the person who captured the " +
                "member may replace them. Requires `member.capture` at the home branch.",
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
            description = "Employments replaced",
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
                "The member is not a draft, `row_version` is stale, another open employment " +
                    "holds the payroll number, or no data key is usable",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A period is not valid or overlaps another of the same employer, a payroll " +
                    "number is not valid, or an employer does not take new employments",
        ),
    )
    fun replace(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: ReplaceMemberEmploymentsRequest,
    ): MemberMutationResponse =
        employments
            .replace(
                ReplaceMemberEmploymentsCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    rowVersion = checkNotNull(request.rowVersion),
                    employments = checkNotNull(request.employments).map { it.toInput() },
                ),
            ).toMutationResponse()

    /** Reads a member's current employments. */
    @GetMapping("/{member_id}/employments")
    @Operation(
        summary = "Read a member's employments",
        description =
            "Returns the current employments, each with its employer's code and name. Only " +
                "the person who captured a DRAFT member gets payroll numbers whole; otherwise " +
                "`masked` is true. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The employments"),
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
    fun getEmployments(
        @PathVariable("member_id") memberId: UUID,
    ): MemberEmploymentsResponse = reads.employments(MemberCaller.tenant(), memberId).toResponse()
}
