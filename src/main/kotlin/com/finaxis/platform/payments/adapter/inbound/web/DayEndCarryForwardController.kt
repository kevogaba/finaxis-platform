package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.CarryForwardRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.CarryForwardResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.subject
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.dayend.DayEndCarryForwardService
import com.finaxis.platform.payments.domain.PaymentPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * Why something of payments stays open when a business day ends (#582, ADR 0067 M14). The list
 * carries no `@PreAuthorize`: the `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.DAY_END_CARRY_FORWARDS, version = ApiPaths.VERSION)
@Tag(name = "End of day", description = "What must be settled before a business day ends (#582)")
@SecurityRequirement(name = "bearer-key")
class DayEndCarryForwardController(
    private val carryForwards: DayEndCarryForwardService,
) {
    /** Lists what was carried forward, the latest first. */
    @GetMapping
    @Operation(
        summary = "List what was carried forward",
        description =
            "Lists why statements, unidentified money and statement differences stayed open " +
                "when a business day ended, the latest first, of one day when `business_date` " +
                "is given. Requires `statement.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Carry-forward page"),
        ApiResponse(responseCode = "400", description = "A page, size or date is not valid"),
    )
    fun list(
        @Parameter(description = "A business date, `dd-MM-yyyy`.")
        @RequestParam("business_date", required = false)
        businessDate: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<CarryForwardResponse> {
        val day = businessDate?.let { paymentQueryDate("business_date", it) }
        val result = carryForwards.list(PaymentCaller.tenant(), day, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Says why one thing stays open today. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${PaymentPermissions.DAY_END_CARRY_FORWARD}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Carry something forward",
        description =
            "Says why one thing stays open when the open business day ends: an account whose " +
                "statement is missing, unidentified money or a statement difference past its " +
                "last day. It counts for that day only. Requires `day_end.carry_forward` " +
                "tenant-wide.",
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
        ApiResponse(responseCode = "201", description = "The carry-forward"),
        ApiResponse(responseCode = "404", description = "The tenant has no such thing"),
        ApiResponse(
            responseCode = "409",
            description = "The day is not open, or the thing does not stop it",
        ),
        ApiResponse(
            responseCode = "422",
            description = "Not exactly one thing is named, or the reason is missing or too long",
        ),
    )
    fun carry(
        @RequestBody @Valid request: CarryForwardRequest,
    ): CarryForwardResponse =
        carryForwards
            .carry(PaymentCaller.tenant(), request.subject(), request.reason)
            .toResponse()
            .withoutTypedText()
}
