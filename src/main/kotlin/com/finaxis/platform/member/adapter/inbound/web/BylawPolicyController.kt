package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.BylawPolicyResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.BylawReasonRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.ProposeBylawRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.bylaw.BylawParameterInput
import com.finaxis.platform.member.application.bylaw.BylawPolicyFilter
import com.finaxis.platform.member.application.bylaw.BylawPolicyService
import com.finaxis.platform.member.application.bylaw.ProposeBylawCommand
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.BylawStatus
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
 * The tenant's versioned by-laws (ADR 0062 D6, P13; #534): proposed by one person and decided by a
 * second. The reads carry no `@PreAuthorize`: the `@GatedRead` service methods are their only
 * gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BYLAWS, version = ApiPaths.VERSION)
@Tag(name = "By-laws", description = "Versioned society by-laws (#534)")
@SecurityRequirement(name = "bearer-key")
@Validated
class BylawPolicyController(
    private val bylaws: BylawPolicyService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists the tenant's by-law versions, highest number first. */
    @GetMapping
    @Operation(
        summary = "List by-law versions",
        description =
            "Lists the versions by number, newest first, each with the values that are looser " +
                "than the law. Requires `bylaw.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "By-law version page"),
        ApiResponse(
            responseCode = "400",
            description = "The page or size is out of range, or the status is unknown",
        ),
    )
    fun list(
        @RequestParam(required = false) status: BylawStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<BylawPolicyResponse> {
        val result = bylaws.search(MemberCaller.tenant(), BylawPolicyFilter(status, page, size))
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }, MemberPermissions.BYLAW_VIEW),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one version of any status. */
    @GetMapping("/{bylaw_version_id}")
    @Operation(
        summary = "Read a by-law version",
        description =
            "Returns one version with its values and those looser than the law. Requires " +
                "`bylaw.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The by-law version"),
        ApiResponse(responseCode = "404", description = "No version has this id in the tenant"),
    )
    fun get(
        @PathVariable("bylaw_version_id") versionId: UUID,
    ): BylawPolicyResponse =
        people.name(
            bylaws.get(MemberCaller.tenant(), versionId).toResponse(),
            MemberPermissions.BYLAW_VIEW,
        )

    /** Proposes a whole version, which waits as PENDING for a second person. */
    @PostMapping
    @PreAuthorize("hasAuthority('${MemberPermissions.BYLAW_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose a by-law version",
        description =
            "Proposes every by-law value, starting from the business date to one year after it " +
                "and after the approved version. One may be pending. Requires `bylaw.propose`.",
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
            description = "By-law version proposed (PENDING)",
            content = [Content(schema = Schema(implementation = BylawPolicyResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "A version is already pending, or the tenant has no business date",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A key is unknown, repeated or missing, a value is not admissible or is looser " +
                    "than the law allows, the currency is not the functional one, or the start " +
                    "is before the business date or not after the approved version",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeBylawRequest,
    ): ResponseEntity<BylawPolicyResponse> {
        val version =
            bylaws.propose(
                ProposeBylawCommand(
                    actor = MemberCaller.tenant(),
                    effectiveFrom = checkNotNull(request.effectiveFrom),
                    parameters =
                        checkNotNull(request.parameters).map {
                            BylawParameterInput(checkNotNull(it.parameterKey), it.value)
                        },
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(version.toResponse())
    }

    /** Approve a by-law version. */
    @PostMapping("/{bylaw_version_id}/approve")
    @PreAuthorize("hasAuthority('${MemberPermissions.BYLAW_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a by-law version",
        description =
            "Approves a PENDING version, closing the approved one the day before it starts. The " +
                "proposer may not approve it unless the tenant's switch " +
                "`require_maker_checker_for_bylaws` is off. Requires `bylaw.approve`.",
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
            description = "By-law version approved",
            content = [Content(schema = Schema(implementation = BylawPolicyResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "No version has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description =
                "The start is now before the business date or not after the approved version, or " +
                    "a value is no longer admissible or is now looser than the law allows",
        ),
    )
    fun approve(
        @PathVariable("bylaw_version_id") versionId: UUID,
    ): BylawPolicyResponse = bylaws.approve(MemberCaller.tenant(), versionId).toResponse()

    /** Reject a by-law version. */
    @PostMapping("/{bylaw_version_id}/reject")
    @PreAuthorize("hasAuthority('${MemberPermissions.BYLAW_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a by-law version",
        description =
            "Rejects a PENDING version with a reason of 1 to 500 characters. The proposer may " +
                "not reject it unless the tenant's switch `require_maker_checker_for_bylaws` " +
                "is off. Requires `bylaw.approve`.",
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
            description = "By-law version rejected",
            content = [Content(schema = Schema(implementation = BylawPolicyResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "No version has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("bylaw_version_id") versionId: UUID,
        @RequestBody @Valid request: BylawReasonRequest,
    ): BylawPolicyResponse =
        bylaws.reject(MemberCaller.tenant(), versionId, request.reason).toResponse()

    /** Withdraw a by-law version. */
    @PostMapping("/{bylaw_version_id}/withdraw")
    @PreAuthorize("hasAuthority('${MemberPermissions.BYLAW_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a by-law version",
        description =
            "Withdraws a PENDING version. Only the proposer may. Requires `bylaw.propose`.",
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
            description = "By-law version withdrawn",
            content = [Content(schema = Schema(implementation = BylawPolicyResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "No version has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The version is not PENDING"),
    )
    fun withdraw(
        @PathVariable("bylaw_version_id") versionId: UUID,
    ): BylawPolicyResponse = bylaws.withdraw(MemberCaller.tenant(), versionId).toResponse()
}
