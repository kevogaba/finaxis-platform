package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.CreateStandingInstructionRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.InstructionRunResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.StandingInstructionResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.instruction.StandingInstructionService
import com.finaxis.platform.deposits.application.query.InstructionOfAccount
import com.finaxis.platform.deposits.application.query.StandingInstructionQueryService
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** What members want done with their savings again and again (#597, ADR 0068 N8). */
@RestController
@RequestMapping(
    "${ApiPaths.Routes.SAVINGS_ACCOUNTS}/{savings_account_id}/standing-instructions",
    version = ApiPaths.VERSION,
)
@Tag(name = "Standing instructions", description = "Savings moved on set dates (#597)")
@SecurityRequirement(name = "bearer-key")
@Validated
class StandingInstructionController(
    private val instructions: StandingInstructionService,
    private val reads: StandingInstructionQueryService,
) {
    /** Records an instruction. */
    @PostMapping
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Record a standing instruction",
        description =
            "Carried out as each due date begins, in the system's " +
                "name. Requires `savings.maintain`, and `savings.transfer` or, for `PAYOUT`, " +
                "`savings.withdraw`, at the account's branch.",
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
            description = "The instruction is recorded",
            content = [
                Content(schema = Schema(implementation = StandingInstructionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The account is closed, or is a fixed or call deposit",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The amount, the target or the dates are not admissible, or too few " +
                    "signatories signed",
        ),
    )
    fun create(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: CreateStandingInstructionRequest,
    ): ResponseEntity<StandingInstructionResponse> =
        instructions
            .create(DepositCaller.tenant(), SavingsPolicy, accountId, request.toTerms())
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toResponse()) }

    /** Lists the instructions of an account. */
    @GetMapping
    @Operation(
        summary = "List the standing instructions of an account",
        description =
            "A page of the account's instructions, newest first. Requires `savings.view` at " +
                "the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Instruction page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun list(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<StandingInstructionResponse> {
        val result = reads.list(DepositCaller.tenant(), SavingsPolicy, accountId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Lists what became of the due dates of an instruction. */
    @GetMapping("/{standing_instruction_id}/runs")
    @Operation(
        summary = "List what became of an instruction's due dates",
        description =
            "A page of the due dates that were tried, newest first. Requires `savings.view` at " +
                "the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Due date page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No instruction has this id; only a tenant-wide caller is told so",
        ),
    )
    fun runs(
        @PathVariable("savings_account_id") accountId: UUID,
        @PathVariable("standing_instruction_id") instructionId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<InstructionRunResponse> {
        val of = InstructionOfAccount(accountId, instructionId)
        val result = reads.runs(DepositCaller.tenant(), SavingsPolicy, of, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Pause a standing instruction. */
    @PostMapping("/{standing_instruction_id}/pause")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Pause a standing instruction",
        description =
            "Stops it until it is resumed; a due date that waits to be tried again is given up. " +
                "Requires `savings.maintain` at the account's branch.",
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
            description = "The instruction is paused",
            content = [
                Content(schema = Schema(implementation = StandingInstructionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No instruction has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "It is not active"),
    )
    fun pause(
        @PathVariable("savings_account_id") accountId: UUID,
        @PathVariable("standing_instruction_id") instructionId: UUID,
    ): StandingInstructionResponse =
        instructions
            .pause(DepositCaller.tenant(), SavingsPolicy, accountId, instructionId)
            .toResponse()

    /** Resume a standing instruction. */
    @PostMapping("/{standing_instruction_id}/resume")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Resume a standing instruction",
        description =
            "Goes on from the next due date after today; the dates it missed stay missed. " +
                "Requires `savings.maintain` at the account's branch.",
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
            description = "The instruction is active again",
            content = [
                Content(schema = Schema(implementation = StandingInstructionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No instruction has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "It is not paused, or has no due date left",
        ),
    )
    fun resume(
        @PathVariable("savings_account_id") accountId: UUID,
        @PathVariable("standing_instruction_id") instructionId: UUID,
    ): StandingInstructionResponse =
        instructions
            .resume(DepositCaller.tenant(), SavingsPolicy, accountId, instructionId)
            .toResponse()

    /** End a standing instruction. */
    @PostMapping("/{standing_instruction_id}/end")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_MAINTAIN}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "End a standing instruction",
        description =
            "Ends it for good; another one may be recorded. Requires `savings.maintain` at the " +
                "account's branch.",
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
            description = "The instruction is over",
            content = [
                Content(schema = Schema(implementation = StandingInstructionResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No instruction has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "It is over already"),
    )
    fun end(
        @PathVariable("savings_account_id") accountId: UUID,
        @PathVariable("standing_instruction_id") instructionId: UUID,
    ): StandingInstructionResponse =
        instructions
            .end(DepositCaller.tenant(), SavingsPolicy, accountId, instructionId)
            .toResponse()
}
