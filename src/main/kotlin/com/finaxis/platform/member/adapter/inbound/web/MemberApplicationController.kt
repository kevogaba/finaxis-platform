package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberActRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberCaptureOptionsResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberReadinessResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberReasonRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.MemberTransitionResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.MemberAdmissionService
import com.finaxis.platform.member.application.MemberReviewService
import com.finaxis.platform.member.application.MemberSubmissionService
import com.finaxis.platform.member.application.MemberWithdrawalService
import com.finaxis.platform.member.application.query.MemberApplicationQueryService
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

/**
 * The application of a member (ADR 0062 W2): what it needs, its submission, the second person's
 * acts, its admission and its withdrawal. The reads carry no `@PreAuthorize`: the target-aware
 * [MemberApplicationQueryService] is their only gate. A mutation answers with id, status and
 * `row_version` only (ADR 0062 P11).
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Member applications", description = "Submit, review, admit and withdraw (#543)")
@SecurityRequirement(name = "bearer-key")
@Validated
class MemberApplicationController(
    private val submissions: MemberSubmissionService,
    private val reviews: MemberReviewService,
    private val withdrawals: MemberWithdrawalService,
    private val applications: MemberApplicationQueryService,
    private val admissions: MemberAdmissionService,
    private val people: MemberPeopleQueryService,
) {
    /** What may be captured now. */
    @GetMapping("/capture-options")
    @Operation(
        summary = "What may be captured",
        description =
            "The member types the by-laws admit, the supported languages and the default " +
                "language. `blocked_by` lists what could not be read. Requires " +
                "`member.capture`, tenant-wide or at a branch.",
    )
    @ApiResponses(ApiResponse(responseCode = "200", description = "The options"))
    fun captureOptions(): MemberCaptureOptionsResponse =
        applications.captureOptions(MemberCaller.tenant()).toResponse()

    /** What a draft still needs to be submitted. */
    @GetMapping("/{member_id}/readiness")
    @Operation(
        summary = "What a draft lacks",
        description =
            "Every requirement a DRAFT application does not meet, as a code with its section, by " +
                "the checks submission runs; names only, never a value. `blocked_by` lists " +
                "sources with no value, so an empty list with any of them does not mean ready. " +
                "An identity number another member holds is found only at submission. Requires " +
                "`member.capture`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The requirements"),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The member is not a draft, or has been erased",
        ),
    )
    fun readiness(
        @PathVariable("member_id") memberId: UUID,
    ): MemberReadinessResponse =
        applications.readiness(MemberCaller.tenant(), memberId).toResponse()

    /** The member's history, newest first. */
    @GetMapping("/{member_id}/transitions")
    @Operation(
        summary = "Read a member's history",
        description =
            "Transitions newest first: from and to status, time and actor. Each return, " +
                "rejection and withdrawal carries its own reason; for acts recorded before " +
                "`V90` only the latest one survived. Requires `member.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Transition page"),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id; answered only to a tenant-wide holder",
        ),
    )
    fun transitions(
        @PathVariable("member_id") memberId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<MemberTransitionResponse> {
        val result = applications.transitions(MemberCaller.tenant(), memberId, page, size)
        return apiPageOf(
            items = people.name(result.items.map { it.toResponse() }),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Submits a draft for checking, by its author. */
    @PostMapping("/{member_id}/submit")
    @PreAuthorize("hasAuthority('${MemberPermissions.CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Submit an application",
        description =
            "Moves a DRAFT to SUBMITTED, by the person who captured it, when everything " +
                "`GET /members/{member_id}/readiness` lists is met. Its identity numbers then " +
                "become unique. Requires `member.capture` at the home branch.",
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
        ApiResponse(responseCode = "200", description = "Submitted"),
        ApiResponse(
            responseCode = "409",
            description =
                "Not a draft, `row_version` stale, no business date, regulatory binding, pack " +
                    "value or by-laws (`regulatory.*`, `member.bylaw_*`), or another member " +
                    "holds an identity number (`member.identifier_duplicate`, whose violation " +
                    "`field` is the identifier type)",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A requirement is not met; the code names it, and the violation `field` the " +
                    "document or identifier type where it is about one",
        ),
    )
    fun submit(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: MemberActRequest,
    ): MemberMutationResponse =
        submissions
            .submit(request.toCommand(MemberCaller.tenant(), memberId))
            .toMutationResponse()

    /** Completes the identity checks of a submitted application. */
    @PostMapping("/{member_id}/complete-verification")
    @PreAuthorize("hasAuthority('${MemberPermissions.IDENTITY_VERIFY}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Complete the identity checks",
        description =
            "Moves SUBMITTED to UNDER_REVIEW once every national ID, passport, tax and " +
                "registration number is verified. Neither the captor nor a submitter may unless " +
                "the tenant's switch `require_maker_checker_for_identity_verification` is " +
                "off. Requires `member_identity.verify` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Under review"),
        ApiResponse(
            responseCode = "403",
            description = "The caller captured or submitted it (`member.verifier_is_maker`)",
        ),
        ApiResponse(responseCode = "409", description = "Not submitted, or `row_version` stale"),
        ApiResponse(
            responseCode = "422",
            description = "A number is not verified (`member.identifier_not_verified`)",
        ),
    )
    fun completeVerification(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: MemberActRequest,
    ): MemberMutationResponse =
        reviews
            .completeVerification(request.toCommand(MemberCaller.tenant(), memberId))
            .toMutationResponse()

    /** Sends an application back to its author. */
    @PostMapping("/{member_id}/return")
    @PreAuthorize("hasAuthority('${MemberPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Return an application",
        description =
            "Moves SUBMITTED or UNDER_REVIEW back to DRAFT with a reason; identity numbers are " +
                "released and checked again. Neither the captor nor a submitter may unless the " +
                "tenant's switch `require_maker_checker_for_member_applications` is off. " +
                "Requires `member.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Returned"),
        ApiResponse(
            responseCode = "403",
            description = "The caller captured or submitted it (`member.checker_is_maker`)",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not submitted or under review, or `row_version` stale",
        ),
    )
    fun returnApplication(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: MemberReasonRequest,
    ): MemberMutationResponse =
        reviews
            .returnToDraft(request.toCommand(MemberCaller.tenant(), memberId))
            .toMutationResponse()

    /** Refuses an application under review. */
    @PostMapping("/{member_id}/reject")
    @PreAuthorize("hasAuthority('${MemberPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject an application",
        description =
            "Moves UNDER_REVIEW to REJECTED with a reason; identity and payroll numbers are " +
                "released. Neither the captor nor a submitter may unless the tenant's switch " +
                "`require_maker_checker_for_member_applications` is off. Requires " +
                "`member.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Rejected"),
        ApiResponse(
            responseCode = "403",
            description = "The caller captured or submitted it (`member.checker_is_maker`)",
        ),
        ApiResponse(responseCode = "409", description = "Not under review, or stale"),
    )
    fun reject(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: MemberReasonRequest,
    ): MemberMutationResponse =
        reviews.reject(request.toCommand(MemberCaller.tenant(), memberId)).toMutationResponse()

    /** Accepts an application under review. */
    @PostMapping("/{member_id}/approve")
    @PreAuthorize("hasAuthority('${MemberPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve an application",
        description =
            "Moves UNDER_REVIEW to APPROVED; admission is a later act. Neither the captor nor " +
                "a submitter may unless the tenant's switch " +
                "`require_maker_checker_for_member_applications` is off; whoever verified " +
                "may. Requires `member.approve` at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Approved"),
        ApiResponse(
            responseCode = "403",
            description = "The caller captured or submitted it (`member.checker_is_maker`)",
        ),
        ApiResponse(responseCode = "409", description = "Not under review, or stale"),
        ApiResponse(
            responseCode = "422",
            description =
                "A number is unverified or expired, a document has expired, or the home " +
                    "branch is not active",
        ),
    )
    fun approve(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: MemberActRequest,
    ): MemberMutationResponse =
        reviews.approve(request.toCommand(MemberCaller.tenant(), memberId)).toMutationResponse()

    /** Admits an approved applicant. */
    @PostMapping("/{member_id}/admit")
    @PreAuthorize("hasAuthority('${MemberPermissions.APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Admit an approved applicant",
        description =
            "Moves APPROVED to ACTIVE, gives the member their number and sets `admitted_on` to " +
                "the business date; read the member for both. Neither the captor nor a " +
                "submitter may unless the tenant's switch " +
                "`require_maker_checker_for_member_applications` is off; whoever approved " +
                "may. Consent, the home branch, the by-laws and " +
                "the signatories are checked again. The entrance fee is the one of the by-laws " +
                "the application was submitted under; above zero it is posted with the " +
                "admission by the tenant's MEMBER_ENTRANCE_FEE posting rule, needs a payment " +
                "reference on the proof of payment, and the caller must be working in the home " +
                "branch. Requires `member.approve` at the home branch.",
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
        ApiResponse(responseCode = "200", description = "Admitted"),
        ApiResponse(
            responseCode = "403",
            description = "The caller captured or submitted it (`member.checker_is_maker`)",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "Not approved (`member.not_approved`), `row_version` stale, no business date or " +
                    "by-laws (`member.bylaw_*`), or the fee cannot be posted " +
                    "(`member.admission_branch_not_selected`, `member.admission_fee_currency`, " +
                    "`member.payment_reference_missing`, or an `accounting.*` code)",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The home branch is not active, consent was withdrawn, the by-laws no longer " +
                    "admit the member type or too few signatories can still sign",
        ),
    )
    fun admit(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: MemberActRequest,
    ): MemberMutationResponse =
        admissions
            .admit(request.toCommand(MemberCaller.tenant(), memberId))
            .member
            .toMutationResponse()

    /** Gives up a draft or approved application. */
    @PostMapping("/{member_id}/withdraw")
    @PreAuthorize(
        "hasAnyAuthority('${MemberPermissions.CAPTURE}', '${MemberPermissions.APPROVE}')",
    )
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw an application",
        description =
            "Moves DRAFT or APPROVED to WITHDRAWN with a reason; identity and payroll numbers " +
                "are released. Its author needs `member.capture`, anyone else " +
                "`member.approve`, at the home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Withdrawn"),
        ApiResponse(
            responseCode = "404",
            description = "No member has this id; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description = "Not a draft or approved application, or `row_version` stale",
        ),
    )
    fun withdraw(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: MemberReasonRequest,
    ): MemberMutationResponse =
        withdrawals
            .withdraw(request.toCommand(MemberCaller.tenant(), memberId))
            .toMutationResponse()
}
