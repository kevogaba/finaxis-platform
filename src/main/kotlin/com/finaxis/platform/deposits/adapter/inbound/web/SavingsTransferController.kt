package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.ContributeFromSavingsRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.DepositTransferResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.TransferSavingsRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.account.DepositTransferService
import com.finaxis.platform.deposits.application.account.RequestTransferCommand
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.SavingsPolicy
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Moves money out of a savings account inside the society (#589, ADR 0068 N8). Non-withdrawable
 * deposits have no such route.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Savings accounts", description = "Members' withdrawable savings (#588)")
@SecurityRequirement(name = "bearer-key")
@Validated
class SavingsTransferController(
    private val transfers: DepositTransferService,
) {
    /** Moves money to a savings account, of the same member or of another. */
    @PostMapping("/{savings_account_id}/transfers")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_TRANSFER}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Move money to another savings account",
        description =
            "Posts one transfer, which is final. Another member's account is paid only where the " +
                "regulatory pack allows it (`member_to_member_transfer_allowed`), signed by the " +
                "signatories of a joint, group or company member. Requires `savings.transfer` " +
                "at the branch the money leaves, and accounts of two branches also need " +
                "`journal.post_inter_branch`.",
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
            description = "The money moved",
            content = [Content(schema = Schema(implementation = DepositTransferResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The account does not hold the money or pays none out now, a member may not take " +
                    "part, or the pack does not allow it",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The amount or the account to pay into is not admissible",
        ),
    )
    fun transfer(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: TransferSavingsRequest,
    ): ResponseEntity<DepositTransferResponse> = move(accountId, request.toCommand())

    /** Moves money into the same member's non-withdrawable deposits. */
    @PostMapping("/{savings_account_id}/bosa-contributions")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_TRANSFER}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Pay into member deposits from savings",
        description =
            "Posts one contribution into the same member's non-withdrawable deposits, which is " +
                "final: the money does not come back before the member leaves. Requires " +
                "`savings.transfer` at the branch the money leaves, and accounts of two branches " +
                "also need `journal.post_inter_branch`.",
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
            description = "The money moved",
            content = [Content(schema = Schema(implementation = DepositTransferResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The account does not hold the money or pays none out now, or the member may not " +
                    "take it out",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The amount or the account to pay into is not admissible",
        ),
    )
    fun contribute(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: ContributeFromSavingsRequest,
    ): ResponseEntity<DepositTransferResponse> = move(accountId, request.toCommand())

    private fun move(
        accountId: UUID,
        command: RequestTransferCommand,
    ): ResponseEntity<DepositTransferResponse> =
        transfers
            .transfer(DepositCaller.tenant(), SavingsPolicy, accountId, command)
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toResponse()) }
}
