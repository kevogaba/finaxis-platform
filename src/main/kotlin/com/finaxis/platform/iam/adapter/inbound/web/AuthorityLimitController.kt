package com.finaxis.platform.iam.adapter.inbound.web

import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.adapter.inbound.web.dto.AuthorityLimitReasonRequest
import com.finaxis.platform.iam.adapter.inbound.web.dto.AuthorityLimitResponse
import com.finaxis.platform.iam.adapter.inbound.web.dto.ProposeAuthorityLimitRequest
import com.finaxis.platform.iam.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.iam.application.authority.AuthorityLimitDecisionCommand
import com.finaxis.platform.iam.application.authority.AuthorityLimitFilter
import com.finaxis.platform.iam.application.authority.AuthorityLimitService
import com.finaxis.platform.iam.application.authority.ProposeAuthorityLimitCommand
import com.finaxis.platform.iam.domain.AuthorityLimitPermissions
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.lifecycle.adapter.inbound.web.CallerContextResolver
import io.swagger.v3.oas.annotations.Operation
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
import java.math.BigDecimal
import java.util.UUID

/**
 * The tenant's authority limits (#508, ADR 0060 D10, K, L, M and P): a limit caps the amount a role
 * or a user may approve or reverse, proposed by one person and decided by a second.
 *
 * The reads carry no `@PreAuthorize`: they call only the `@GatedRead` methods of
 * [AuthorityLimitService], which check `authority_limit.view` (decision P). A mutation carries the
 * one code its act needs, and the service checks it again, with the self rule and the second
 * person's rule. Every mutation is `@IdempotentMutation`: a refused act commits no idempotency
 * record, so the same key succeeds once the cause is removed.
 *
 * Dates are `dd-MM-yyyy`; an instant is ISO-8601 with its offset; the amount is a decimal string.
 * A date outside years 1 to 9999 in a body is a 422, as the business calendar answers it (#507).
 */
@RestController
@RequestMapping(ApiPaths.Routes.AUTHORITY_LIMITS, version = ApiPaths.VERSION)
@Tag(name = "Authority limits", description = "Tenant approval and reversal limits (#508)")
@SecurityRequirement(name = "bearer-key")
@Validated
class AuthorityLimitController(
    private val limits: AuthorityLimitService,
) {
    /** Lists the tenant's limits, newest first, under `authority_limit.view`. */
    @GetMapping
    @Operation(
        summary = "List authority limits",
        description =
            "Lists the tenant's authority limits by proposal time, newest first, filtered by " +
                "subject type, role, user, operation class and status. Requires " +
                "`authority_limit.view`, tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Authority limit page, newest first"),
        ApiResponse(
            responseCode = "400",
            description =
                "The page is negative, the size is outside 1 to 100, or a filter is unknown",
        ),
    )
    // One @RequestParam per query-string filter; a parameter object would change the API.
    @Suppress("LongParameterList")
    fun list(
        @RequestParam(required = false, name = "subject_type") subjectType: AuthoritySubjectType?,
        @RequestParam(required = false, name = "role_id") roleId: UUID?,
        @RequestParam(required = false, name = "user_id") userId: UUID?,
        @RequestParam(required = false, name = "operation_class")
        operationClass: AuthorityOperationClass?,
        @RequestParam(required = false) status: AuthorityLimitStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<AuthorityLimitResponse> {
        val caller = CallerContextResolver.getTenantCaller()
        val result =
            limits.search(
                caller,
                AuthorityLimitFilter(
                    organisationId = caller.activeOrganisationId,
                    subjectType = subjectType,
                    roleId = roleId,
                    userId = userId,
                    operationClass = operationClass,
                    status = status,
                    page = page,
                    size = size,
                ),
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one limit of any status; another tenant's limit is a 404 like an unknown one. */
    @GetMapping("/{limit_id}")
    @Operation(
        summary = "Read an authority limit",
        description = "Returns one authority limit of any status. Requires `authority_limit.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The authority limit"),
        ApiResponse(responseCode = "404", description = "No limit has this id in the tenant"),
    )
    fun get(
        @PathVariable("limit_id") limitId: UUID,
    ): AuthorityLimitResponse =
        limits.get(CallerContextResolver.getTenantCaller(), limitId).toResponse()

    /** Proposes a limit, which waits as PENDING for a second person to decide it. */
    @PostMapping
    @PreAuthorize("hasAuthority('${AuthorityLimitPermissions.PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose an authority limit",
        description =
            "Proposes a limit on the functional currency that a second person must approve. " +
                "A ROLE limit names a role and a USER limit a user (who replaces the roles). The " +
                "window starts on or after the business date. Requires " +
                "`authority_limit.propose`, tenant-wide, and `user.assign_self` when the limit " +
                "is the caller's own.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "201",
            description = "Authority limit proposed (PENDING)",
            content = [Content(schema = Schema(implementation = AuthorityLimitResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "The role is not a role of the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A PENDING limit exists for the subject, class and currency, the role is " +
                    "archived, or the tenant has no business date",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The subject is invalid or not a member, the currency is not the functional one, " +
                    "the amount is outside the stored range or scale, the window is reversed, " +
                    "the start is before the business date or before the limit it follows, or a " +
                    "date is outside years 1 to 9999. A malformed or negative amount is a 400 " +
                    "`validation_failed`, from the request's pattern",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeAuthorityLimitRequest,
    ): ResponseEntity<AuthorityLimitResponse> {
        val limit =
            limits.propose(
                ProposeAuthorityLimitCommand(
                    caller = CallerContextResolver.getTenantCaller(),
                    subjectType = checkNotNull(request.subjectType),
                    roleId = request.roleId,
                    userId = request.userId,
                    operationClass = checkNotNull(request.operationClass),
                    currencyCode = checkNotNull(request.currencyCode),
                    maxAmount = BigDecimal(checkNotNull(request.maxAmount)),
                    effectiveFrom = checkNotNull(request.effectiveFrom),
                    effectiveTo = request.effectiveTo,
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(limit.toResponse())
    }

    /** Approves a PENDING limit another person proposed, superseding the one it follows. */
    @PostMapping("/{limit_id}/approve")
    @PreAuthorize("hasAuthority('${AuthorityLimitPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve an authority limit",
        description =
            "Approves a PENDING limit, superseding the approved limit of the same subject, class " +
                "and currency that its window reaches. The proposer may not approve it, and a " +
                "limit on the caller or on a role the caller holds needs `user.assign_self`. " +
                "Requires `authority_limit.approve`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Authority limit approved",
            content = [Content(schema = Schema(implementation = AuthorityLimitResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "No limit has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The limit is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description =
                "The start is before the business date or does not follow the limit it " +
                    "supersedes",
        ),
    )
    fun approve(
        @PathVariable("limit_id") limitId: UUID,
    ): AuthorityLimitResponse =
        limits
            .approve(
                AuthorityLimitDecisionCommand(CallerContextResolver.getTenantCaller(), limitId),
            ).toResponse()

    /** Rejects a PENDING limit another person proposed, with a reason. */
    @PostMapping("/{limit_id}/reject")
    @PreAuthorize("hasAuthority('${AuthorityLimitPermissions.APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject an authority limit",
        description =
            "Rejects a PENDING limit with a reason of 1 to 500 characters that is not only " +
                "whitespace. The proposer may not reject it. Requires `authority_limit.approve`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Authority limit rejected",
            content = [Content(schema = Schema(implementation = AuthorityLimitResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "No limit has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The limit is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("limit_id") limitId: UUID,
        @RequestBody @Valid request: AuthorityLimitReasonRequest,
    ): AuthorityLimitResponse =
        limits
            .reject(
                AuthorityLimitDecisionCommand(
                    caller = CallerContextResolver.getTenantCaller(),
                    limitId = limitId,
                    reason = request.reason,
                ),
            ).toResponse()

    /** Withdraws a PENDING limit; only its proposer may, under `authority_limit.propose`. */
    @PostMapping("/{limit_id}/withdraw")
    @PreAuthorize("hasAuthority('${AuthorityLimitPermissions.PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw an authority limit",
        description =
            "Withdraws a PENDING limit. Only the proposer may withdraw it. Requires " +
                "`authority_limit.propose`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Authority limit withdrawn",
            content = [Content(schema = Schema(implementation = AuthorityLimitResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = "No limit has this id in the tenant"),
        ApiResponse(responseCode = "409", description = "The limit is not PENDING"),
    )
    fun withdraw(
        @PathVariable("limit_id") limitId: UUID,
    ): AuthorityLimitResponse =
        limits
            .withdraw(
                AuthorityLimitDecisionCommand(CallerContextResolver.getTenantCaller(), limitId),
            ).toResponse()
}
