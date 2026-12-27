package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReconciliationExceptionDetailsResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReconciliationExceptionResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ResolveExceptionRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.reconciliation.ReconciliationFilter
import com.finaxis.platform.payments.application.reconciliation.ReconciliationQueryService
import com.finaxis.platform.payments.application.reconciliation.ReconciliationService
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.ReconciliationReason
import com.finaxis.platform.payments.domain.ReconciliationStatus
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * What the statements and the books do not agree on (#579, ADR 0067 M13). The reads carry no
 * `@PreAuthorize`: the `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.RECONCILIATION_EXCEPTIONS, version = ApiPaths.VERSION)
@Tag(name = "Statements", description = "Bank and mobile-money statements (#571)")
@SecurityRequirement(name = "bearer-key")
class ReconciliationController(
    private val reads: ReconciliationQueryService,
    private val exceptions: ReconciliationService,
) {
    /** Lists exceptions, the oldest first. */
    @GetMapping
    @Operation(
        summary = "List reconciliation exceptions",
        description =
            "Lists what the statements and the books do not agree on, the oldest first, by " +
                "status, reason, settlement account and whether it was escalated when given. " +
                "`overdue_on` keeps the open ones whose last day to be settled is before that " +
                "date. Requires `statement.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Exception page"),
        ApiResponse(
            responseCode = "400",
            description = "A page, size, date or filter is not valid",
        ),
    )
    @Suppress("LongParameterList") // Spring binds each query parameter to an argument.
    fun list(
        @RequestParam(required = false) status: ReconciliationStatus?,
        @RequestParam(required = false) reason: ReconciliationReason?,
        @RequestParam("settlement_account_id", required = false) accountId: UUID?,
        @RequestParam(required = false) escalated: Boolean?,
        @Parameter(description = "A business date, `dd-MM-yyyy`.")
        @RequestParam("overdue_on", required = false)
        overdueOn: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ReconciliationExceptionResponse> {
        val filter =
            ReconciliationFilter(
                status = status,
                reason = reason,
                settlementAccountId = accountId,
                escalated = escalated,
                overdueOn = overdueOn?.let { paymentQueryDate("overdue_on", it) },
            )
        val result = reads.list(PaymentCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one exception. */
    @GetMapping("/{exception_id}")
    @Operation(
        summary = "Read a reconciliation exception",
        description =
            "Returns one exception with the statement line it is about, if it is about one. " +
                "Requires `statement.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The exception"),
        ApiResponse(
            responseCode = "404",
            description = "No exception has this id in the tenant",
        ),
    )
    fun get(
        @PathVariable("exception_id") exceptionId: UUID,
    ): ReconciliationExceptionDetailsResponse =
        reads.get(PaymentCaller.tenant(), exceptionId).toResponse()

    /** Settles one exception. */
    @PostMapping("/{exception_id}/resolve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECONCILIATION_RESOLVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Resolve a reconciliation exception",
        description =
            "Settles an open exception. `MATCHED` names the receipt, payout, transfer or " +
                "payment file a line is; `JOURNAL_POSTED` names the ordinary journal that " +
                "records exactly what the books missed; `REVERSED` says that what it is about " +
                "was undone; `PROVIDER_CORRECTED` and `ACCEPTED` leave the books as they are. " +
                "It moves no money. Nobody who posted to the account, or had a part in what " +
                "the exception is about, may settle it, unless the tenant switched " +
                "`require_maker_checker_for_payment_exceptions` off. Requires " +
                "`reconciliation_exception.resolve` tenant-wide.",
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
            description = "The settled exception, without its note",
            content = [
                Content(schema = Schema(implementation = ReconciliationExceptionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No exception has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "It is settled, or the record or journal does not fit what it is about",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The resolution does not settle such an exception, the record or journal is " +
                    "unknown, or the note is missing or longer than 500 characters",
        ),
    )
    fun resolve(
        @PathVariable("exception_id") exceptionId: UUID,
        @RequestBody @Valid request: ResolveExceptionRequest,
    ): ReconciliationExceptionResponse =
        exceptions
            .resolve(PaymentCaller.tenant(), exceptionId, request.toCommand())
            .toResponse()
            .copy(resolutionNote = null)
}
