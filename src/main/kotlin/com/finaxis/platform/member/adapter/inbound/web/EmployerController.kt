package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.adapter.inbound.web.dto.ChangeEmployerRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.EmployerOptionResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.EmployerResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.EmployerVersionRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.RegisterEmployerRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.RejectEmployerRequest
import com.finaxis.platform.member.adapter.inbound.web.dto.toOptionResponse
import com.finaxis.platform.member.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.member.application.employer.ChangeEmployerCommand
import com.finaxis.platform.member.application.employer.EmployerFilter
import com.finaxis.platform.member.application.employer.EmployerService
import com.finaxis.platform.member.application.employer.EmployerTarget
import com.finaxis.platform.member.application.employer.RegisterEmployerCommand
import com.finaxis.platform.member.application.query.MemberPeopleQueryService
import com.finaxis.platform.member.domain.EmployerStatus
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
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The tenant's employer register (ADR 0062 P15; #540): every registration and change is proposed by
 * one person and decided by another. The reads carry no `@PreAuthorize`: the `@GatedRead` service
 * methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.EMPLOYERS, version = ApiPaths.VERSION)
@Tag(name = "Employers", description = "Employers and check-off codes (#540)")
@SecurityRequirement(name = "bearer-key")
@Validated
class EmployerController(
    private val employers: EmployerService,
    private val people: MemberPeopleQueryService,
) {
    /** Lists the tenant's employers, by code. */
    @GetMapping
    @Operation(
        summary = "List employers",
        description =
            "Lists the employers by code. `q` matches part of a name or code in any case; " +
                "`pending=true` keeps every employer with a proposal waiting, whatever its " +
                "status. Requires `employer.view`, tenant-wide or at any branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Employer page"),
        ApiResponse(
            responseCode = "400",
            description = "The page or size is out of range, or the status is unknown",
        ),
        ApiResponse(
            responseCode = "422",
            description = "`q` is over 200 characters or holds characters that are not allowed",
        ),
    )
    fun list(
        @RequestParam(required = false) status: EmployerStatus?,
        @RequestParam(required = false) pending: Boolean?,
        @RequestParam(required = false) q: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<EmployerResponse> {
        val filter = EmployerFilter(status, pending, q, page, size)
        val result = employers.search(MemberCaller.tenant(), filter)
        return apiPageOf(
            items =
                people.name(
                    result.items.map { it.toResponse() },
                    MemberPermissions.EMPLOYER_VIEW,
                ),
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Lists the employers an application may name. */
    @GetMapping("/capture-options")
    @Operation(
        summary = "List the employers an application may name",
        description =
            "The ACTIVE employers by code, with id, code and name only. `q` matches part of a " +
                "name or code in any case. Requires `member.capture`, tenant-wide or at any " +
                "branch, and no `employer.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Employer page"),
        ApiResponse(
            responseCode = "422",
            description = "`q` is over 200 characters or holds characters that are not allowed",
        ),
    )
    fun captureOptions(
        @RequestParam(required = false) q: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<EmployerOptionResponse> {
        val result = employers.captureOptions(MemberCaller.tenant(), q, page, size)
        return apiPageOf(
            items = result.items.map { it.toOptionResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one employer. */
    @GetMapping("/{employer_id}")
    @Operation(
        summary = "Read an employer",
        description = "Returns the employer and what waits. Requires `employer.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The employer"),
        ApiResponse(responseCode = "404", description = "No employer has this id in the tenant"),
    )
    fun get(
        @PathVariable("employer_id") employerId: UUID,
    ): EmployerResponse =
        people.name(
            employers.get(MemberCaller.tenant(), employerId).toResponse(),
            MemberPermissions.EMPLOYER_VIEW,
        )

    /** Register an employer. */
    @PostMapping
    @PreAuthorize("hasAuthority('${MemberPermissions.EMPLOYER_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Register an employer",
        description =
            "Registers an employer, which waits as PENDING_APPROVAL for a second person. " +
                "Requires `employer.manage`.",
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
            description = "The employer as it now stands",
            content = [Content(schema = Schema(implementation = EmployerResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description = "Another employer holds the code",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A value holds characters that are not allowed",
        ),
    )
    fun register(
        @RequestBody @Valid request: RegisterEmployerRequest,
    ): ResponseEntity<EmployerResponse> =
        ResponseEntity.status(HttpStatus.CREATED).body(
            employers
                .register(
                    RegisterEmployerCommand(
                        actor = MemberCaller.tenant(),
                        code = checkNotNull(request.code),
                        name = checkNotNull(request.name),
                        checkOffCode = request.checkOffCode,
                    ),
                ).toResponse(),
        )

    /** Propose a change to an employer. */
    @PutMapping("/{employer_id}")
    @PreAuthorize("hasAuthority('${MemberPermissions.EMPLOYER_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose a change to an employer",
        description =
            "Proposes a new name and check-off code; they apply when a second person " +
                "approves. Requires `employer.manage`.",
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
            description = "The employer as it now stands",
            content = [Content(schema = Schema(implementation = EmployerResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No employer has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "`row_version` is stale, or the employer's state does not allow this",
        ),
        ApiResponse(
            responseCode = "422",
            description = "A value holds characters that are not allowed, or nothing changes",
        ),
    )
    fun change(
        @PathVariable("employer_id") employerId: UUID,
        @RequestBody @Valid request: ChangeEmployerRequest,
    ): EmployerResponse =
        employers
            .change(
                ChangeEmployerCommand(
                    actor = MemberCaller.tenant(),
                    employerId = employerId,
                    rowVersion = checkNotNull(request.rowVersion),
                    name = checkNotNull(request.name),
                    checkOffCode = request.checkOffCode,
                ),
            ).toResponse()

    /** Propose to deactivate an employer. */
    @PostMapping("/{employer_id}/deactivate")
    @PreAuthorize("hasAuthority('${MemberPermissions.EMPLOYER_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose to deactivate an employer",
        description =
            "An inactive employer takes no new employment and keeps its old ones. Applies " +
                "when a second person approves. Requires `employer.manage`.",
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
            description = "The employer as it now stands",
            content = [Content(schema = Schema(implementation = EmployerResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No employer has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "`row_version` is stale, or the employer's state does not allow this",
        ),
    )
    fun deactivate(
        @PathVariable("employer_id") employerId: UUID,
        @RequestBody @Valid request: EmployerVersionRequest,
    ): EmployerResponse =
        employers
            .deactivate(
                EmployerTarget(MemberCaller.tenant(), employerId, checkNotNull(request.rowVersion)),
            ).toResponse()

    /** Propose to reactivate an employer. */
    @PostMapping("/{employer_id}/reactivate")
    @PreAuthorize("hasAuthority('${MemberPermissions.EMPLOYER_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose to reactivate an employer",
        description =
            "Applies when a second person approves. Requires `employer.manage`.",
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
            description = "The employer as it now stands",
            content = [Content(schema = Schema(implementation = EmployerResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No employer has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "`row_version` is stale, or the employer's state does not allow this",
        ),
    )
    fun reactivate(
        @PathVariable("employer_id") employerId: UUID,
        @RequestBody @Valid request: EmployerVersionRequest,
    ): EmployerResponse =
        employers
            .reactivate(
                EmployerTarget(MemberCaller.tenant(), employerId, checkNotNull(request.rowVersion)),
            ).toResponse()

    /** Approve what was proposed. */
    @PostMapping("/{employer_id}/approve")
    @PreAuthorize("hasAuthority('${MemberPermissions.EMPLOYER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve what was proposed",
        description =
            "Approves the waiting registration or change. The proposer may not unless the " +
                "tenant's switch `require_maker_checker_for_employers` is off. Requires " +
                "`employer.approve`.",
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
            description = "The employer as it now stands",
            content = [Content(schema = Schema(implementation = EmployerResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No employer has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "`row_version` is stale, or the employer's state does not allow this",
        ),
    )
    fun approve(
        @PathVariable("employer_id") employerId: UUID,
        @RequestBody @Valid request: EmployerVersionRequest,
    ): EmployerResponse =
        employers
            .approve(
                EmployerTarget(MemberCaller.tenant(), employerId, checkNotNull(request.rowVersion)),
            ).toResponse()

    /** Reject what was proposed. */
    @PostMapping("/{employer_id}/reject")
    @PreAuthorize("hasAuthority('${MemberPermissions.EMPLOYER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject what was proposed",
        description =
            "Rejects the waiting registration or change with a reason of 1 to 500 " +
                "characters. The proposer may not unless the tenant's switch " +
                "`require_maker_checker_for_employers` is off. Requires `employer.approve`.",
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
            description = "The employer as it now stands",
            content = [Content(schema = Schema(implementation = EmployerResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No employer has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "`row_version` is stale, or the employer's state does not allow this",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("employer_id") employerId: UUID,
        @RequestBody @Valid request: RejectEmployerRequest,
    ): EmployerResponse =
        employers
            .reject(
                EmployerTarget(MemberCaller.tenant(), employerId, checkNotNull(request.rowVersion)),
                request.reason,
            ).toResponse()

    /** Withdraw what the caller proposed. */
    @PostMapping("/{employer_id}/withdraw")
    @PreAuthorize("hasAuthority('${MemberPermissions.EMPLOYER_MANAGE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw what was proposed",
        description =
            "Takes back the waiting registration, change, deactivation or reactivation; only " +
                "its proposer may. A withdrawn change leaves the employer as it was, and a " +
                "withdrawn registration frees its code. Requires `employer.manage`.",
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
            description = "The employer as it now stands",
            content = [Content(schema = Schema(implementation = EmployerResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No employer has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "`row_version` is stale, or nothing awaits a decision",
        ),
    )
    fun withdraw(
        @PathVariable("employer_id") employerId: UUID,
        @RequestBody @Valid request: EmployerVersionRequest,
    ): EmployerResponse =
        employers
            .withdraw(
                EmployerTarget(MemberCaller.tenant(), employerId, checkNotNull(request.rowVersion)),
            ).toResponse()
}
