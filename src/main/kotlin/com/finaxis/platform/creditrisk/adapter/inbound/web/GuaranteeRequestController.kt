package com.finaxis.platform.creditrisk.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.GuaranteeChangeResponse
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.RequestGuaranteeRequest
import com.finaxis.platform.creditrisk.adapter.inbound.web.dto.toChange
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeService
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** The one act on a guarantee that starts from an application. */
@RestController
@RequestMapping(
    "${ApiPaths.Routes.LOAN_APPLICATIONS}/{loan_application_id}/guarantees",
    version = ApiPaths.VERSION,
)
@Tag(name = "Guarantees", description = "Members who stand for the loans of others")
@SecurityRequirement(name = "bearer-key")
class GuaranteeRequestController(
    private val guarantees: GuaranteeService,
) {
    /** Asks for one. */
    @PostMapping
    @PreAuthorize("hasAuthority('${CreditRiskPermissions.GUARANTEE_CAPTURE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask a member to guarantee a loan",
        description =
            "Asks a member to stand for an application whose offer is not accepted yet. They " +
                "have 30 days to agree, with the code sent to them or a signed form. They need " +
                "that much free in deposits and savings, besides what they agreed to guarantee " +
                "already. Their money is held once the offer is accepted. Requires " +
                "`guarantee.capture` at the application's branch.",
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
            description = "Asked (REQUESTED)",
            content = [Content(schema = Schema(implementation = GuaranteeChangeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such application; answered only to a tenant-wide holder",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The offer is accepted or the application ended, the member stands for it " +
                    "already, or they have not enough free money",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The amount is not valid, or the member is unknown, may not guarantee, or is " +
                    "the borrower or signs for them",
        ),
    )
    fun request(
        @PathVariable("loan_application_id") applicationId: UUID,
        @RequestBody @Valid request: RequestGuaranteeRequest,
    ): ResponseEntity<GuaranteeChangeResponse> =
        guarantees
            .request(CreditRiskCaller.tenant(), applicationId, request.toAsk())
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toChange()) }
}
