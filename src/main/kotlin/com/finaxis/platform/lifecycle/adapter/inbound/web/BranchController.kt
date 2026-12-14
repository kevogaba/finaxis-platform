package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.ApiProblem
import com.finaxis.platform.common.web.api.toResponse
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ActivateBranchRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.BranchDetailResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.BranchDraftResultResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.BranchSummaryResponse
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.CloseBranchRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.CreateBranchRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.DiscardBranchRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ReactivateBranchRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ReturnBranchRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.SubmitBranchRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.SuspendBranchRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.UpdateBranchRequest
import com.finaxis.platform.lifecycle.application.ActivateBranchCommand
import com.finaxis.platform.lifecycle.application.BranchProvisioningService
import com.finaxis.platform.lifecycle.application.CloseBranchCommand
import com.finaxis.platform.lifecycle.application.CreateBranchCommand
import com.finaxis.platform.lifecycle.application.DecisionRemark
import com.finaxis.platform.lifecycle.application.DiscardBranchCommand
import com.finaxis.platform.lifecycle.application.ReactivateBranchCommand
import com.finaxis.platform.lifecycle.application.Reason
import com.finaxis.platform.lifecycle.application.ReturnBranchCommand
import com.finaxis.platform.lifecycle.application.SubmitBranchForApprovalCommand
import com.finaxis.platform.lifecycle.application.SuspendBranchCommand
import com.finaxis.platform.lifecycle.application.UpdateBranchCommand
import com.finaxis.platform.lifecycle.application.query.BranchDetail
import com.finaxis.platform.lifecycle.application.query.BranchFilter
import com.finaxis.platform.lifecycle.application.query.BranchSummary
import com.finaxis.platform.lifecycle.application.query.FoundationQueryService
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
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * REST controller for tenant-facing branch management operations.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BRANCHES, version = ApiPaths.VERSION)
@Tag(name = "Branches", description = "Tenant branch management APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass")
class BranchController(
    private val branchProvisioningService: BranchProvisioningService,
    private val foundationQueryService: FoundationQueryService,
    private val apiJsonCodec: ApiJsonCodec,
) {
    /**
     * Searches branches in the active tenant organisation.
     */
    @GetMapping
    @Operation(
        summary = "Search branches",
        description =
            "Searches the branches in the active tenant organisation that the caller holds " +
                "branch.view on: every branch for a tenant-wide grant, otherwise the branches " +
                "carrying a branch-scope grant while they are ACTIVE. The selected branch does " +
                "not narrow the list. 403 when the caller holds branch.view nowhere.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Branch page",
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid page, sort or filter",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    // One @RequestParam per query-string filter; a parameter object would change the API.
    @Suppress("LongParameterList")
    fun searchBranches(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) type: String?,
        @RequestParam(defaultValue = "0") @Min(0) page: Int,
        @RequestParam(defaultValue = "25") @Min(1) @Max(MAXIMUM_PAGE_SIZE) size: Int,
        @Parameter(
            description = "Field to sort by. Values are camelCase, unlike other wire names.",
            schema =
                Schema(
                    allowableValues =
                        ["branchCode", "branchName", "branchType", "status", "createdAt"],
                ),
        )
        @RequestParam(required = false, name = "sort_by") sortBy: String?,
        @RequestParam(required = false, name = "sort_dir") sortDir: String?,
    ): ApiPage<BranchSummaryResponse> {
        val caller = CallerContextResolver.getTenantCaller()
        val filter =
            BranchFilter(
                q = q,
                status = status,
                type = type,
                page = page,
                size = size,
                sortBy = sortBy,
                sortDir = sortDir,
            )
        val pageResult =
            foundationQueryService.searchBranches(
                caller.activeOrganisationId,
                filter,
                caller,
            )
        return ApiPage(
            items = pageResult.items.map { it.toResponse() },
            page = pageResult.page,
        )
    }

    /**
     * Drafts a new operating branch under the active tenant.
     */
    @PostMapping
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAuthority('branch.create')")
    @Operation(
        summary = "Create branch draft",
        description =
            "Drafts a new operating branch under the active tenant. Without a timezone the " +
                "branch takes the tenant's default_timezone setting, or else the organisation's " +
                "own time zone.",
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
            description = "Branch draft created",
            content = [Content(schema = Schema(implementation = BranchDraftResultResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Branch code already exists",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Invalid time zone",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun createDraft(
        @RequestBody @Valid request: CreateBranchRequest,
    ): ResponseEntity<BranchDraftResultResponse> {
        val caller = CallerContextResolver.getTenantCaller()
        val command =
            CreateBranchCommand(
                organisationId = caller.activeOrganisationId,
                branchCode = request.branchCode,
                branchName = request.branchName,
                branchType = request.branchType,
                parentBranchId = request.parentBranchId,
                timezone = request.timezone,
                address = request.address,
                requestedBy = caller.actorId,
            )
        val result = branchProvisioningService.createDraft(command)
        val location = URI.create("${ApiPaths.BRANCHES}/${result.branchId}")
        return ResponseEntity
            .created(location)
            .body(BranchDraftResultResponse(result.branchId, result.status.name))
    }

    /**
     * Retrieves detailed metadata for a specific branch under the active tenant.
     */
    @GetMapping("/{branch_id}")
    @Operation(
        summary = "Get branch details",
        description =
            "Retrieves detailed metadata for a specific branch under the active tenant. " +
                "Requires branch.view tenant-wide or on this branch while it is ACTIVE (a " +
                "branch-scoped holder cannot view a suspended or closed branch). An unknown " +
                "id is 404 to a tenant-wide holder and 403 to a branch-scoped holder, like any " +
                "other branch the caller cannot view.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Branch details",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch not found (a branch-scoped holder gets 403 instead)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun getBranch(
        @PathVariable("branch_id") branchId: UUID,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        val detail =
            foundationQueryService.getBranch(
                caller.activeOrganisationId,
                branchId,
                caller,
            )
        return detail.toResponse()
    }

    /**
     * Updates a draft or active branch's name, parent, timezone or address.
     */
    @PatchMapping("/{branch_id}")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAuthority('branch.update')")
    @Operation(
        summary = "Update branch",
        description =
            "Updates the name, parent, timezone or address of a draft or active branch. " +
                "Absent fields are unchanged; an explicit null parent_branch_id detaches the " +
                "branch. The code and type cannot be changed. Requires `branch.update`; " +
                "`branch.create` alone is not enough.",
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
            description = "Branch updated",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch or parent not found",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Branch is not a draft or active branch",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "Invalid timezone or parent, or a parent cycle",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun update(
        @PathVariable("branch_id") branchId: UUID,
        @RequestBody @Valid request: UpdateBranchRequest,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        if (listOf(
                request.branchName,
                request.parentBranchId,
                request.timezone,
                request.address,
            ).all { it == null }
        ) {
            throw InvalidRequestException("validation_failed", "At least one field is required.")
        }
        branchProvisioningService.update(
            UpdateBranchCommand(
                organisationId = caller.activeOrganisationId,
                branchId = branchId,
                actorId = caller.actorId,
                branchName = request.branchName,
                changesParent = request.parentBranchId != null,
                parentBranchId = request.parentBranchId?.orElse(null),
                timezone = request.timezone,
                address = request.address,
            ),
        )
        // The service has checked branch.update and its branch.view on this very branch, so the
        // gated read at that scope cannot fail on grants (ADR 0030).
        return foundationQueryService
            .getBranch(caller.activeOrganisationId, branchId, caller)
            .toResponse()
    }

    /**
     * Submits a branch draft for operational approval.
     */
    @PostMapping("/{branch_id}/submit")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAuthority('branch.create')")
    @Operation(
        summary = "Submit branch draft",
        description = "Submits a branch draft for operational approval.",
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
            description = "Branch submitted",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch not found",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Branch state conflicts with submission",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun submit(
        @PathVariable("branch_id") branchId: UUID,
        @RequestBody(required = false) @Valid request: SubmitBranchRequest?,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        val command =
            SubmitBranchForApprovalCommand(
                organisationId = caller.activeOrganisationId,
                branchId = branchId,
                reason = DecisionRemark.optional(request?.reason),
                actorId = caller.actorId,
                requestId = uuidV7(),
            )
        branchProvisioningService.submitForApproval(command)
        val updated =
            foundationQueryService.getBranch(
                caller.activeOrganisationId,
                branchId,
                caller,
            )
        return updated.toResponse()
    }

    /**
     * Activates an approved branch.
     */
    @PostMapping("/{branch_id}/activate")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAuthority('branch.approve')")
    @Operation(
        summary = "Activate branch",
        description = "Approves a pending branch and activates it. Requires `branch.approve`.",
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
            description = "Branch activated",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden or maker-checker violation",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch not found",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Branch state conflicts with activation",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun activate(
        @PathVariable("branch_id") branchId: UUID,
        @RequestBody(required = false) @Valid request: ActivateBranchRequest?,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        val command =
            ActivateBranchCommand(
                organisationId = caller.activeOrganisationId,
                branchId = branchId,
                reason = DecisionRemark.optional(request?.reason),
                actorId = caller.actorId,
                requestId = uuidV7(),
            )
        branchProvisioningService.activate(command)
        val updated =
            foundationQueryService.getBranch(
                caller.activeOrganisationId,
                branchId,
                caller,
            )
        return updated.toResponse()
    }

    /**
     * Returns a pending branch to draft, or withdraws it.
     */
    @PostMapping("/{branch_id}/return")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAnyAuthority('branch.create', 'branch.approve')")
    @Operation(
        summary = "Return or withdraw branch",
        description =
            "Returns a branch that is pending approval to draft with a required reason, so its " +
                "maker can amend and resubmit it. The same call serves two intents, told apart " +
                "by the caller: the branch's creator or latest submitter withdraws their own " +
                "request and needs `branch.create`; anyone else returns it as a checker and " +
                "needs `branch.approve`. The branch keeps its code and its creator.",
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
            description = "Branch returned to draft",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description =
                "Missing body or reason (`invalid_json`), or a reason that is blank or not " +
                    "3 to 500 characters (`validation_failed`)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Caller lacks the permission its intent needs",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch not found",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "Branch is not pending approval, or the tenant is not active or provisioning",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun returnForChanges(
        @PathVariable("branch_id") branchId: UUID,
        @RequestBody @Valid request: ReturnBranchRequest,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        branchProvisioningService.returnForChanges(
            ReturnBranchCommand(
                organisationId = caller.activeOrganisationId,
                branchId = branchId,
                reason = Reason.required(request.reason),
                actorId = caller.actorId,
            ),
        )
        // The service has checked the permission its intent needs and its branch.view on this very
        // branch, so the gated read at that scope cannot fail on grants (ADR 0030).
        return foundationQueryService
            .getBranch(caller.activeOrganisationId, branchId, caller)
            .toResponse()
    }

    /**
     * Suspends an active branch.
     */
    @PostMapping("/{branch_id}/suspend")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAuthority('branch.suspend')")
    @Operation(
        summary = "Suspend branch",
        description = "Suspends an active branch.",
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
            description = "Branch suspended",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch not found",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Branch state conflicts with suspension",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun suspend(
        @PathVariable("branch_id") branchId: UUID,
        @RequestBody @Valid request: SuspendBranchRequest,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        val command =
            SuspendBranchCommand(
                organisationId = caller.activeOrganisationId,
                branchId = branchId,
                reason = Reason.required(request.reason),
                actorId = caller.actorId,
            )
        branchProvisioningService.suspend(command)
        val updated =
            foundationQueryService.getBranch(
                caller.activeOrganisationId,
                branchId,
                caller,
            )
        return updated.toResponse()
    }

    /**
     * Reactivates a suspended branch.
     */
    @PostMapping("/{branch_id}/reactivate")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAuthority('branch.reactivate')")
    @Operation(
        summary = "Reactivate branch",
        description = "Reactivates a suspended branch.",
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
            description = "Branch reactivated",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch not found",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Branch state conflicts with reactivation",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun reactivate(
        @PathVariable("branch_id") branchId: UUID,
        @RequestBody(required = false) @Valid request: ReactivateBranchRequest?,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        val command =
            ReactivateBranchCommand(
                organisationId = caller.activeOrganisationId,
                branchId = branchId,
                reason = DecisionRemark.optional(request?.reason),
                actorId = caller.actorId,
            )
        branchProvisioningService.reactivate(command)
        val updated =
            foundationQueryService.getBranch(
                caller.activeOrganisationId,
                branchId,
                caller,
            )
        return updated.toResponse()
    }

    /**
     * Closes a branch without deleting data.
     */
    @PostMapping("/{branch_id}/close")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAuthority('branch.close')")
    @Operation(
        summary = "Close branch",
        description = "Closes a branch without deleting data.",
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
            description = "Branch closed",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Invalid request",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Forbidden",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch not found",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Branch state conflicts with closing",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun close(
        @PathVariable("branch_id") branchId: UUID,
        @RequestBody @Valid request: CloseBranchRequest,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        val command =
            CloseBranchCommand(
                organisationId = caller.activeOrganisationId,
                branchId = branchId,
                reason = Reason.required(request.reason),
                actorId = caller.actorId,
            )
        branchProvisioningService.close(command)
        val updated =
            foundationQueryService.getBranch(
                caller.activeOrganisationId,
                branchId,
                caller,
            )
        return updated.toResponse()
    }

    /**
     * Discards a draft branch.
     */
    @PostMapping("/{branch_id}/discard")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @PreAuthorize("hasAuthority('branch.create')")
    @Operation(
        summary = "Discard branch draft",
        description =
            "Abandons a branch that is still a draft, with a required reason: it moves to " +
                "CLOSED through its own DISCARD transition, never having opened. It needs " +
                "`branch.create`, held tenant-wide (a grant scoped to a branch counts only " +
                "while that branch is ACTIVE). The head office, a draft with an active child " +
                "branch, and a branch of a tenant that is not active or provisioning are " +
                "refused. The branch keeps its code, which stays taken, and nothing is " +
                "published to the integration broker.",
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
            description = "Branch discarded",
            content = [Content(schema = Schema(implementation = BranchDetailResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description =
                "Missing body or reason (`invalid_json`), or a reason that is blank or not " +
                    "3 to 500 characters (`validation_failed`)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "401",
            description = "Unauthenticated",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Caller lacks `branch.create` (or its view) for the branch",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "Branch not found",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "Branch is not a draft, is the head office (`lifecycle.head_office_branch_" +
                    "protected`), has an active child branch, or the tenant is not active or " +
                    "provisioning",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun discard(
        @PathVariable("branch_id") branchId: UUID,
        @RequestBody @Valid request: DiscardBranchRequest,
    ): BranchDetailResponse {
        val caller = CallerContextResolver.getTenantCaller()
        branchProvisioningService.discard(
            DiscardBranchCommand(
                organisationId = caller.activeOrganisationId,
                branchId = branchId,
                reason = Reason.required(request.reason),
                actorId = caller.actorId,
            ),
        )
        // The service has checked branch.create and its views on this very branch, so the gated
        // read at that scope cannot fail on grants (ADR 0030).
        return foundationQueryService
            .getBranch(caller.activeOrganisationId, branchId, caller)
            .toResponse()
    }

    private fun BranchSummary.toResponse() =
        BranchSummaryResponse(
            id = id,
            organisationId = organisationId,
            branchCode = branchCode,
            branchName = branchName,
            branchType = branchType,
            status = status,
            createdAt = createdAt,
            parentBranchId = parentBranchId,
            timezone = timezone,
            openedOn = openedOn,
            closedOn = closedOn,
            activeUserCount = activeUserCount,
            createdBy = createdBy.toResponse(),
            submittedBy = submittedBy.toResponse(),
        )

    private fun BranchDetail.toResponse() =
        BranchDetailResponse(
            id = id,
            organisationId = organisationId,
            branchCode = branchCode,
            branchName = branchName,
            branchType = branchType,
            parentBranchId = parentBranchId,
            status = status,
            timezone = timezone,
            address = apiJsonCodec.branchAddress(addressJson),
            openedOn = openedOn,
            closedOn = closedOn,
            statusReason = statusReason,
            createdAt = createdAt,
            updatedAt = updatedAt,
            createdBy = createdBy.toResponse(),
            submittedBy = submittedBy.toResponse(),
        )

    private companion object {
        const val MAXIMUM_PAGE_SIZE = 100L
    }
}
