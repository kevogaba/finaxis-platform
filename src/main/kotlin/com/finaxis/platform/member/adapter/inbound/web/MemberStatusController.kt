package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberStatusChangeRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberStatusMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberStatusRequestResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberStatusVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.RejectMemberStatusRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.application.query.MemberStatusRequestQueryService
import com.finaxis.platform.member.application.status.MemberStatusActCommand
import com.finaxis.platform.member.application.status.MemberStatusService
import com.finaxis.platform.member.application.status.RejectMemberStatusCommand
import com.finaxis.platform.member.application.status.RequestMemberStatusCommand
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val IDEMPOTENCY_DESCRIPTION =
    "Optional UUID; the server generates one when omitted."

private const val NOT_FOUND = "The member has no status change of this id"

/**
 * Suspension, its lifting and reactivation, each by request and a second person's decision
 * (ADR 0062 D9). The read carries no `@PreAuthorize`: the target-aware
 * [MemberStatusRequestQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberStatusController(
    private val statuses: MemberStatusService,
    private val reads: MemberStatusRequestQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists a member's status changes. */
    @GetMapping("/{member_id}/status-requests")
    @Operation(
        summary = "List a member's status changes",
        description = "Newest first. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Status change page"),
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
    ): ApiPage<MemberStatusRequestResponse> {
        val result = reads.list(MemberCaller.tenant(), memberId, page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Proposes a suspension, its lifting or a reactivation. */
    @PostMapping("/{member_id}/status-requests")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_CHANGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Request a member status change",
        description =
            "`SUSPEND` an active member, `LIFT` a suspension or `REACTIVATE` a dormant member, " +
                "with a reason, for a second person to decide. Nothing changes until approval; " +
                "one change waits per member. `row_version` is the member's. Requires " +
                "`member_status.change` at the home branch.",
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
        ApiResponse(responseCode = "201", description = "Status change waiting"),
        ApiResponse(
            responseCode = "409",
            description =
                "The member's state does not allow it, one already waits, or `row_version` is " +
                    "stale",
        ),
        ApiResponse(responseCode = "422", description = "The reason shows nothing"),
    )
    fun request(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: MemberStatusChangeRequest,
    ): MemberStatusMutationResponse =
        statuses
            .request(
                RequestMemberStatusCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    rowVersion = checkNotNull(request.rowVersion),
                    kind = checkNotNull(request.kind),
                    reason = checkNotNull(request.reason),
                ),
            ).toMutationResponse()

    /** Approves a waiting status change. */
    @PostMapping("/{member_id}/status-requests/{request_id}/approve")
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a member status change",
        description =
            "A second person. Applies the change; a suspension tells the member. `row_version` " +
                "is the status change's. Requires `member_status.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Change applied"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "No longer pending, `row_version` is stale, or the member's state no longer " +
                    "allows it",
        ),
    )
    fun approve(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("request_id") requestId: UUID,
        @RequestBody @Valid request: MemberStatusVersionRequest,
    ): MemberStatusMutationResponse =
        statuses
            .approve(act(memberId, requestId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Rejects a waiting status change. */
    @PostMapping("/{member_id}/status-requests/{request_id}/reject")
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a member status change",
        description =
            "A second person, with a reason. `row_version` is the status change's. Requires " +
                "`member_status.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Change rejected"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description = "No longer pending, or `row_version` is stale",
        ),
        ApiResponse(responseCode = "422", description = "The reason shows nothing"),
    )
    fun reject(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("request_id") requestId: UUID,
        @RequestBody @Valid request: RejectMemberStatusRequest,
    ): MemberStatusMutationResponse =
        statuses
            .reject(
                RejectMemberStatusCommand(
                    act(memberId, requestId, checkNotNull(request.rowVersion)),
                    checkNotNull(request.reason),
                ),
            ).toMutationResponse()

    /** Takes back a waiting status change. */
    @PostMapping("/{member_id}/status-requests/{request_id}/withdraw")
    @PreAuthorize("hasAuthority('${MemberPermissions.STATUS_CHANGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a member status change",
        description =
            "Only whoever asked. `row_version` is the status change's. Requires " +
                "`member_status.change` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Change withdrawn"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description = "No longer pending, or `row_version` is stale",
        ),
    )
    fun withdraw(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("request_id") requestId: UUID,
        @RequestBody @Valid request: MemberStatusVersionRequest,
    ): MemberStatusMutationResponse =
        statuses
            .withdraw(act(memberId, requestId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    private fun act(
        memberId: UUID,
        requestId: UUID,
        rowVersion: Long,
    ) = MemberStatusActCommand(MemberCaller.tenant(), memberId, requestId, rowVersion)
}
