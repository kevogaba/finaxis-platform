package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.KycReviewMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.KycReviewResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.KycReviewVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.ReturnKycReviewRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.UpkeepReadinessResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.kyc.KycReviewActCommand
import com.finaxis.platform.member.application.kyc.KycReviewService
import com.finaxis.platform.member.application.kyc.ReturnKycReviewCommand
import com.finaxis.platform.member.application.query.KycReviewQueryService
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

private const val NOT_FOUND = "The member has no review of this id"

/**
 * A member's periodic KYC reviews (ADR 0062 W4). The read carries no `@PreAuthorize`: the
 * target-aware [KycReviewQueryService] is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Members", description = "The SACCO member register (#532)")
@SecurityRequirement(name = "bearer-key")
@Validated
class KycReviewController(
    private val reviews: KycReviewService,
    private val reads: KycReviewQueryService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists a member's KYC reviews. */
    @GetMapping("/{member_id}/kyc-reviews")
    @Operation(
        summary = "List a member's KYC reviews",
        description = "Newest first. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Review page"),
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
    ): ApiPage<KycReviewResponse> {
        val result = reads.list(MemberCaller.tenant(), memberId, page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Says what a member's open review still needs. */
    @GetMapping("/{member_id}/kyc-reviews/readiness")
    @Operation(
        summary = "Read what a member's open KYC review still needs",
        description =
            "The unmet requirements, by the checks a submission and an approval run, and the " +
                "codes of what else stops them. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What is missing"),
        ApiResponse(
            responseCode = "404",
            description =
                "The member has no open review, or no member has this id; for an unknown or " +
                    "invisible member only a holder of the view tenant-wide gets it, any other " +
                    "caller the 403.",
        ),
    )
    fun readiness(
        @PathVariable("member_id") memberId: UUID,
    ): UpkeepReadinessResponse = reads.readiness(MemberCaller.tenant(), memberId).toResponse()

    /** Submits a review. */
    @PostMapping("/{member_id}/kyc-reviews/{review_id}/submit")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Submit a KYC review",
        description =
            "States that the member's details are still right, for a second person to approve. " +
                "The member is ACTIVE, DORMANT or SUSPENDED, no change is pending, nothing " +
                "recorded has expired and the identifiers and documents the pack requires are " +
                "held. A review may be done early. `row_version` is the review's. Requires " +
                "`member.capture` at the home branch.",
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
        ApiResponse(responseCode = "200", description = "Review submitted"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "The review is not due, `row_version` is stale, the member is not reviewed in " +
                    "its state or has a pending change",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A required identifier or document is missing or expired",
        ),
    )
    fun submit(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("review_id") reviewId: UUID,
        @RequestBody @Valid request: KycReviewVersionRequest,
    ): KycReviewMutationResponse =
        reviews
            .submit(act(memberId, reviewId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Takes back a submission. */
    @PostMapping("/{member_id}/kyc-reviews/{review_id}/withdraw")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a KYC review",
        description =
            "Only the submitter; the review is due again. `row_version` is the review's. " +
                "Requires `member.capture` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Review due again"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description = "The review is not submitted, or `row_version` is stale",
        ),
    )
    fun withdraw(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("review_id") reviewId: UUID,
        @RequestBody @Valid request: KycReviewVersionRequest,
    ): KycReviewMutationResponse =
        reviews
            .withdraw(act(memberId, reviewId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Approves a submitted review. */
    @PostMapping("/{member_id}/kyc-reviews/{review_id}/approve")
    @PreAuthorize("hasAuthority('${MemberPermissions.CHANGE_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a KYC review",
        description =
            "A second person (or the submitter while the tenant's switch " +
                "`require_maker_checker_for_kyc_reviews` is off), on the same conditions as " +
                "submission. Completes the review and, " +
                "where the pack states an interval, opens the next one. An imported member is " +
                "approved only once every identity number a document proves is verified. " +
                "`row_version` is the review's. Requires `member_change.approve` at the home " +
                "branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Review completed"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description =
                "The review is not submitted, `row_version` is stale, the member is not " +
                    "reviewed in its state or has a pending change",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A required identifier or document is missing or expired, or an imported " +
                    "member's number is not verified (`member.identifier_not_verified`)",
        ),
    )
    fun approve(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("review_id") reviewId: UUID,
        @RequestBody @Valid request: KycReviewVersionRequest,
    ): KycReviewMutationResponse =
        reviews
            .approve(act(memberId, reviewId, checkNotNull(request.rowVersion)))
            .toMutationResponse()

    /** Sends a submitted review back. */
    @PostMapping("/{member_id}/kyc-reviews/{review_id}/return")
    @PreAuthorize("hasAuthority('${MemberPermissions.CHANGE_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Return a KYC review",
        description =
            "A second person (or the submitter while the tenant's switch " +
                "`require_maker_checker_for_kyc_reviews` is off), with a reason; the review " +
                "is due again. `row_version` is the " +
                "review's. Requires `member_change.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Review due again"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(
            responseCode = "409",
            description = "The review is not submitted, or `row_version` is stale",
        ),
        ApiResponse(responseCode = "422", description = "The reason shows nothing"),
    )
    fun sendBack(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("review_id") reviewId: UUID,
        @RequestBody @Valid request: ReturnKycReviewRequest,
    ): KycReviewMutationResponse =
        reviews
            .sendBack(
                ReturnKycReviewCommand(
                    act(memberId, reviewId, checkNotNull(request.rowVersion)),
                    checkNotNull(request.reason),
                ),
            ).toMutationResponse()

    private fun act(
        memberId: UUID,
        reviewId: UUID,
        rowVersion: Long,
    ) = KycReviewActCommand(MemberCaller.tenant(), memberId, reviewId, rowVersion)
}
