package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.ApproveMemberChangeRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberChangeDetailResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberChangeMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberChangeSummaryResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberChangeVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.ProposeMemberChangeRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.RejectMemberChangeRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toSummaryResponse
import com.finaxis.platform.member.application.change.ApproveMemberChangeCommand
import com.finaxis.platform.member.application.change.MemberChangeActCommand
import com.finaxis.platform.member.application.change.MemberChangeApprovalService
import com.finaxis.platform.member.application.change.MemberChangeService
import com.finaxis.platform.member.application.change.ProposeMemberChangeCommand
import com.finaxis.platform.member.application.change.RejectMemberChangeCommand
import com.finaxis.platform.member.application.query.MemberChangeQueryService
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.MemberPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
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

private const val IDEMPOTENCY_DESCRIPTION =
    "Optional UUID; the server generates one when omitted."

/**
 * Changes to admitted members (ADR 0062 P12): propose, read, withdraw, approve and
 * reject. The reads carry
 * no `@PreAuthorize`: the target-aware [MemberChangeQueryService] is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberChangeController(
    private val changes: MemberChangeService,
    private val reads: MemberChangeQueryService,
    private val approvals: MemberChangeApprovalService,
    private val people: MemberPeopleQueryService,
) {
    /** Proposes a change to an admitted member. */
    @PostMapping("/{member_id}/changes")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose a change to a member",
        description =
            "Records new values for one or more sections of an ACTIVE, DORMANT, SUSPENDED or " +
                "EXITING member. The member does not change until a second person approves. " +
                "Each section stated replaces what the member holds there, and one equal to it " +
                "is refused. A member has at most one pending change. `row_version` is the " +
                "member's. Requires `member.capture` at the home branch, and at the new one " +
                "for a move.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = IDEMPOTENCY_DESCRIPTION,
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "Change proposed"),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the capture tenant-wide. " +
                    "Any other caller gets the 403 for an unknown or invisible member.",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The member cannot be changed in its state, `row_version` is stale, or a " +
                    "change is already pending",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "No section, a section equal to what the member holds, or a value the " +
                    "register does not accept",
        ),
    )
    fun propose(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: ProposeMemberChangeRequest,
    ): ResponseEntity<MemberChangeMutationResponse> =
        ResponseEntity.status(HttpStatus.CREATED).body(
            changes
                .propose(
                    ProposeMemberChangeCommand(
                        MemberCaller.tenant(),
                        memberId,
                        checkNotNull(request.rowVersion),
                        request.toProposal(),
                    ),
                ).toMutationResponse(),
        )

    /** Lists a member's changes. */
    @GetMapping("/{member_id}/changes")
    @Operation(
        summary = "List a member's changes",
        description =
            "Newest first, without values. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Change page"),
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
    ): ApiPage<MemberChangeSummaryResponse> {
        val result = reads.list(MemberCaller.tenant(), memberId, page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toSummaryResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one change with its old and new values. */
    @GetMapping("/{member_id}/changes/{change_id}")
    @Operation(
        summary = "Read a change",
        description =
            "Old and new values of each section, and the files waiting with it. Identifiers, " +
                "payroll numbers and related parties' contacts and numbers are masked; the " +
                "proposer sees the new values whole while the change is pending. Requires " +
                "`member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The change"),
        ApiResponse(
            responseCode = "409",
            description = "The values cannot be opened (`data_keys.unavailable`)",
        ),
        ApiResponse(responseCode = "404", description = "The member has no change of this id"),
    )
    fun detail(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("change_id") changeId: UUID,
    ): MemberChangeDetailResponse =
        people.name(reads.detail(MemberCaller.tenant(), memberId, changeId).toResponse())

    /** Takes back a pending change. */
    @PostMapping("/{member_id}/changes/{change_id}/withdraw")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a change",
        description =
            "Only the proposer. Files attached to the change are destroyed. `row_version` is " +
                "the change's. Requires `member.capture` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Change withdrawn"),
        ApiResponse(responseCode = "404", description = "The member has no change of this id"),
        ApiResponse(
            responseCode = "409",
            description = "The change is not pending, or `row_version` is stale",
        ),
    )
    fun withdraw(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("change_id") changeId: UUID,
        @RequestBody @Valid request: MemberChangeVersionRequest,
    ): MemberChangeMutationResponse =
        changes
            .withdraw(act(memberId, changeId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Approves and applies a pending change. */
    @PostMapping("/{member_id}/changes/{change_id}/approve")
    @PreAuthorize("hasAuthority('${MemberPermissions.CHANGE_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a change",
        description =
            "A second person, or the proposer while the tenant's switch " +
                "`require_maker_checker_for_member_changes` is off (and, when the change adds " +
                "a number a document proves, `require_maker_checker_for_identity_verification` " +
                "too). Applies the change to the member in one step, or nothing. The " +
                "approver types again every national ID, passport, tax number, registration " +
                "number and phone the change writes; a typed official number records a manual " +
                "verification. A new identity number needs an ID scan, a new registration " +
                "number its certificate, new signatories the signed mandate, and a change of " +
                "nominee, beneficiary or phone the member's signed request. `row_version` is " +
                "the change's. Requires `member_change.approve` at the home branch, and at the " +
                "new one for a move.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Change applied"),
        ApiResponse(responseCode = "404", description = "The member has no change of this id"),
        ApiResponse(
            responseCode = "409",
            description =
                "The change is not pending, `row_version` is stale, the member no longer holds " +
                    "the old values, cannot be changed in its state or was erased, or another " +
                    "member holds a new number",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A typed value missing, not expected or different, a missing or expired " +
                    "document, or a member that would be incomplete",
        ),
    )
    fun approve(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("change_id") changeId: UUID,
        @RequestBody @Valid request: ApproveMemberChangeRequest,
    ): MemberChangeMutationResponse =
        approvals
            .approve(
                ApproveMemberChangeCommand(
                    act(memberId, changeId, checkNotNull(request.rowVersion)),
                    request.toConfirmations(),
                ),
            ).toMutationResponse()

    /** Refuses a pending change. */
    @PostMapping("/{member_id}/changes/{change_id}/reject")
    @PreAuthorize("hasAuthority('${MemberPermissions.CHANGE_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a change",
        description =
            "A second person, or the proposer while the tenant's switch " +
                "`require_maker_checker_for_member_changes` is off, with a reason. The member " +
                "does not change and the files attached " +
                "to the change are destroyed. `row_version` is the change's. Requires " +
                "`member_change.approve` at the home branch, and at the new one for a move.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Change rejected"),
        ApiResponse(responseCode = "404", description = "The member has no change of this id"),
        ApiResponse(
            responseCode = "409",
            description = "The change is not pending, or `row_version` is stale",
        ),
        ApiResponse(responseCode = "422", description = "The reason shows nothing"),
    )
    fun reject(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("change_id") changeId: UUID,
        @RequestBody @Valid request: RejectMemberChangeRequest,
    ): MemberChangeMutationResponse =
        changes
            .reject(
                RejectMemberChangeCommand(
                    act(memberId, changeId, checkNotNull(request.rowVersion)),
                    checkNotNull(request.reason),
                ),
            ).toMutationResponse()

    private fun act(
        memberId: UUID,
        changeId: UUID,
        rowVersion: Long,
    ) = MemberChangeActCommand(MemberCaller.tenant(), memberId, changeId, rowVersion)
}
