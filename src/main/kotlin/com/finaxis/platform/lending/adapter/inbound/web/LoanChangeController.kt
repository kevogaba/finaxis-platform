package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.AppliedLoanChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.ApplyLoanChangeRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toTarget
import com.finaxis.platform.lending.application.change.LoanChangeService
import com.finaxis.platform.lending.domain.LendingPermissions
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** New schedules for running loans (#615, ADR 0069 N13). */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_APPLICATIONS, version = ApiPaths.VERSION)
@Tag(name = "Loan changes", description = "New schedules for running loans (#615)")
@SecurityRequirement(name = "bearer-key")
class LoanChangeController(
    private val changes: LoanChangeService,
) {
    /** Applies the decided schedule. */
    @PostMapping("/{loan_application_id}/new-schedule")
    @PreAuthorize("hasAuthority('${LendingPermissions.LOAN_DISBURSE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Give a loan its new schedule",
        description =
            "Carries out an accepted application of the kind RESCHEDULE or RESTRUCTURE. The " +
                "loan keeps its number and its rate, and its earlier schedule stays readable. " +
                "A restructuring first adds the interest that is due and every charge to the " +
                "principal. Nothing is paid out. Whoever approved the application last, and " +
                "anybody with an interest in the loan, may not do it; no setting changes that. " +
                "Requires `loan.disburse` at its branch, with that branch selected.",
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
        ApiResponse(responseCode = "200", description = "The loan runs on its new schedule"),
        ApiResponse(
            responseCode = "404",
            description = "No such application; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "It is not accepted or is for money, `row_version` is stale, the member may " +
                    "take no loan, the loan runs no more, or more is owed on it than was approved",
        ),
    )
    fun apply(
        @PathVariable("loan_application_id") id: UUID,
        @RequestBody @Valid request: ApplyLoanChangeRequest,
    ): AppliedLoanChangeResponse =
        changes.apply(LendingCaller.tenant(), request.toTarget(id)).toResponse()
}
