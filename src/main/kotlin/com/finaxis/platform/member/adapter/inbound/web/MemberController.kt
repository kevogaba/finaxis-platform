package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.BodyCarriedRead
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.adapter.inbound.web.dto.AmendMemberRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.CaptureMemberRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberSummaryResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.SearchMembersRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.AmendMemberCommand
import com.finaxis.platform.member.application.CaptureMemberCommand
import com.finaxis.platform.member.application.MemberDraftService
import com.finaxis.platform.member.application.query.MemberListFilter
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.application.query.MemberQueryService
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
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
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The SACCO member register (ADR 0062): capture, amend, read and search members.
 *
 * The reads carry no `@PreAuthorize`: the target-aware [MemberQueryService] is their only gate. A
 * mutation carries `member.capture`, and the service checks it again at the home branch. A
 * mutation answers with id, status and `row_version` only (ADR 0062 P11).
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberController(
    private val drafts: MemberDraftService,
    private val members: MemberQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Captures a draft member. */
    @PostMapping
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Capture a draft member",
        description =
            "Captures an application as a DRAFT of a type the by-laws admit: an INDIVIDUAL " +
                "states a `person`, any other a `name`. No member number is allocated. " +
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
            responseCode = "201",
            description = "Member captured (DRAFT)",
            content = [Content(schema = Schema(implementation = MemberMutationResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "No usable data key for a date of birth (`data_keys.unavailable`), a language " +
                    "other than `en` with no business date, binding or pack version in force, or " +
                    "a type other than INDIVIDUAL with no business date or by-laws in force",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The by-laws do not admit the member type, `person` or `name` does not fit it, " +
                    "the home branch is not an active branch of the tenant, the language is not " +
                    "supported, two addresses share a type, or the name exceeds 200 characters",
        ),
    )
    fun capture(
        @RequestBody @Valid request: CaptureMemberRequest,
    ): ResponseEntity<MemberMutationResponse> {
        val member =
            drafts.capture(
                CaptureMemberCommand(
                    actor = MemberCaller.tenant(),
                    memberType = checkNotNull(request.memberType),
                    draft = request.toDraft(),
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(member.toMutationResponse())
    }

    /** Replaces a draft member, by its author. */
    @PutMapping("/{member_id}")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Amend a draft member",
        description =
            "Replaces a DRAFT member's details; the member type cannot change. Only the person " +
                "who captured the member may amend it. Moving the home branch needs " +
                "`member.capture` at both branches.",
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
            description = "Member amended",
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
                "The member is not a draft, `row_version` is stale, no data key is usable " +
                    "(`data_keys.unavailable`), or a language other than `en` with no business " +
                    "date, binding or pack version in force",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "`person` or `name` does not fit the member type, the new home branch is not an " +
                    "active branch of the tenant, the language is not supported, two addresses " +
                    "share a type, or the name exceeds 200 characters",
        ),
    )
    fun amend(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: AmendMemberRequest,
    ): MemberMutationResponse =
        drafts
            .amend(
                AmendMemberCommand(
                    actor = MemberCaller.tenant(),
                    memberId = memberId,
                    rowVersion = checkNotNull(request.rowVersion),
                    draft = request.toDraft(),
                ),
            ).toMutationResponse()

    /** Lists the members the caller may see, by name then id. */
    @GetMapping
    @Operation(
        summary = "List members",
        description =
            "Lists members by name then id, filtered by home branch, status and member type; " +
                "`captured_by_me=true` keeps the members the caller captured. A member whose " +
                "personal data was erased is left out unless `include_erased=true`. A queue of " +
                "submitted, reviewed or approved applications is oldest submission first. There " +
                "is no name filter; see `POST /members/search`. A branch-scoped holder sees its " +
                "branches' members. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Member page"),
        ApiResponse(
            responseCode = "403",
            description = "`branch_id` is not a branch the caller may view",
        ),
        ApiResponse(
            responseCode = "400",
            description =
                "The branch id is not a UUID, or the status or member type is unknown",
        ),
    )
    @Suppress("LongParameterList") // One query parameter each.
    fun list(
        @RequestParam(required = false, name = "branch_id") branchId: UUID?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false, name = "member_type") memberType: MemberType?,
        @RequestParam(defaultValue = "false", name = "captured_by_me") capturedByMe: Boolean,
        @RequestParam(defaultValue = "false", name = "include_erased") includeErased: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<MemberSummaryResponse> {
        val result =
            members.list(
                MemberCaller.tenant(),
                MemberListFilter(
                    branchId,
                    parseStatus(status),
                    page,
                    size,
                    memberType,
                    capturedByMe,
                    includeErased,
                ),
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Searches the members the caller may see; the criterion travels in the body only. */
    @PostMapping("/search")
    @BodyCarriedRead
    @Operation(
        summary = "Search members",
        description =
            "Finds members by exactly one of `member_number` (whole), `name` (any part, at " +
                "least 3 characters, case ignored) or `identifier` (whole, normalised as a " +
                "stored one is). A read sent as a `POST` so that no criterion is in a URL. " +
                "Results are by name then id, without identifiers or dates of birth. A " +
                "search by identifier is audited: its type and hit count, never the value. A " +
                "branch-scoped holder finds its branches' members. Requires `member.view`, " +
                "target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Member page"),
        ApiResponse(
            responseCode = "400",
            description =
                "Not exactly one criterion, a name under 3 characters, or an invalid page",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The identifier value is not valid for its type",
        ),
    )
    fun search(
        @RequestBody @Valid request: SearchMembersRequest,
    ): ApiPage<MemberSummaryResponse> {
        val page = request.page ?: 0
        val size = request.size ?: DEFAULT_SEARCH_SIZE
        val result = members.search(MemberCaller.tenant(), request.toCriteria(), page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one member with their personal details. */
    @GetMapping("/{member_id}")
    @Operation(
        summary = "Read a member",
        description = "Returns one member in full. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The member"),
        ApiResponse(
            responseCode = "409",
            description = "The date of birth cannot be opened (`data_keys.unavailable`)",
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No member has this id; answered only to a holder of the view tenant-wide. Any " +
                    "other caller gets the 403 for an unknown or invisible member.",
        ),
    )
    fun get(
        @PathVariable("member_id") memberId: UUID,
    ): MemberResponse = people.name(members.get(MemberCaller.tenant(), memberId).toResponse())

    private fun parseStatus(raw: String?): MemberStatus? {
        if (raw.isNullOrEmpty()) return null
        return MemberStatus.entries.firstOrNull { it.name == raw }
            ?: throw InvalidRequestException(
                "invalid_parameter",
                "The status parameter is not a member status.",
            )
    }

    private companion object {
        const val DEFAULT_SEARCH_SIZE = 25
    }
}
