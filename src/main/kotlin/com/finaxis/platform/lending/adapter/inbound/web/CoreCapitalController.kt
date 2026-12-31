package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.CoreCapitalFigureResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LendingReasonRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.ProposeCoreCapitalRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.toChange
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.capital.CoreCapitalService
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LendingPermissions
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
 * The core capital of the society (#606, ADR 0069 N5). The reads carry no `@PreAuthorize`: the
 * `@GatedRead` service method is their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.CORE_CAPITAL_FIGURES, version = ApiPaths.VERSION)
@Tag(
    name = "Core capital",
    description = "The capital that limits what one member may borrow (#606)",
)
@SecurityRequirement(name = "bearer-key")
@Validated
class CoreCapitalController(
    private val figures: CoreCapitalService,
) {
    /** Lists them. */
    @GetMapping
    @Operation(
        summary = "List core capital figures",
        description =
            "Lists the figures, the latest date first. The one in force is the APPROVED " +
                "figure of the latest date. Requires `core_capital.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "A page",
        ),
        ApiResponse(
            responseCode = "400",
            description = "A filter, the page or the size is not admissible",
        ),
    )
    fun list(
        @RequestParam(required = false) status: DecisionStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<CoreCapitalFigureResponse> {
        val result = figures.list(LendingCaller.tenant(), status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one. */
    @GetMapping("/{core_capital_figure_id}")
    @Operation(
        summary = "Read a core capital figure",
        description =
            "Returns one core capital figure of any status. Requires `core_capital.view`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The core capital figure",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such core capital figure in the tenant",
        ),
    )
    fun get(
        @PathVariable("core_capital_figure_id") id: UUID,
    ): CoreCapitalFigureResponse = figures.get(LendingCaller.tenant(), id).toResponse()

    /** States a figure, which waits for a second person. */
    @PostMapping
    @PreAuthorize("hasAuthority('${LendingPermissions.CORE_CAPITAL_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "State the core capital",
        description =
            "States the core capital on a day, in the functional currency, and where the " +
                "figure comes from. One may be pending. Requires `core_capital.propose`.",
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
            description = "Stated (PENDING)",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "A figure is already pending, or the tenant has no business date",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The day, the amount or the note is not admissible",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeCoreCapitalRequest,
    ): ResponseEntity<LendingChangeResponse> {
        val proposed = figures.propose(LendingCaller.tenant(), request.toTerms())
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(proposed.toChange())
    }

    /** Approves what another person proposed. */
    @PostMapping("/{core_capital_figure_id}/approve")
    @PreAuthorize("hasAuthority('${LendingPermissions.CORE_CAPITAL_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a core capital figure",
        description =
            "Approves a PENDING figure, in the place of the approved one of the same day. " +
                "Whoever proposed it may not approve it, unless the tenant switched the second " +
                "person off. Requires `core_capital.approve`.",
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
            description = "Approved",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such core capital figure in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The core capital figure is not PENDING",
        ),
    )
    fun approve(
        @PathVariable("core_capital_figure_id") id: UUID,
    ): LendingChangeResponse =
        figures
            .approve(LendingCaller.tenant(), id)
            .toChange()

    /** Rejects what another person proposed. */
    @PostMapping("/{core_capital_figure_id}/reject")
    @PreAuthorize("hasAuthority('${LendingPermissions.CORE_CAPITAL_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a core capital figure",
        description =
            "Rejects a PENDING core capital figure with a reason. Whoever proposed it " +
                "withdraws it instead. Requires `core_capital.approve`.",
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
            description = "Rejected",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such core capital figure in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The core capital figure is not PENDING",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or too long",
        ),
    )
    fun reject(
        @PathVariable("core_capital_figure_id") id: UUID,
        @RequestBody @Valid request: LendingReasonRequest,
    ): LendingChangeResponse =
        figures
            .reject(LendingCaller.tenant(), id, request.reason)
            .toChange()

    /** Withdraws one's own proposal. */
    @PostMapping("/{core_capital_figure_id}/withdraw")
    @PreAuthorize("hasAuthority('${LendingPermissions.CORE_CAPITAL_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a core capital figure",
        description =
            "Withdraws a PENDING core capital figure. Only whoever proposed it may. " +
                "Requires `core_capital.propose`.",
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
            description = "Withdrawn",
            content = [Content(schema = Schema(implementation = LendingChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such core capital figure in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The core capital figure is not PENDING",
        ),
    )
    fun withdraw(
        @PathVariable("core_capital_figure_id") id: UUID,
    ): LendingChangeResponse =
        figures
            .withdraw(LendingCaller.tenant(), id)
            .toChange()
}
