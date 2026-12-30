package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.deposits.application.account.DepositMovement
import com.finaxis.platform.deposits.application.instruction.InstructionRun
import com.finaxis.platform.deposits.application.instruction.InstructionSchedule
import com.finaxis.platform.deposits.application.instruction.InstructionTarget
import com.finaxis.platform.deposits.application.instruction.InstructionTerms
import com.finaxis.platform.deposits.application.instruction.StandingInstruction
import com.finaxis.platform.deposits.domain.InstructionFrequency
import com.finaxis.platform.deposits.domain.InstructionKind
import com.finaxis.platform.deposits.domain.InstructionRunStatus
import com.finaxis.platform.deposits.domain.InstructionStatus
import com.finaxis.platform.deposits.domain.InstructionTargetType
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.util.UUID

private const val MAX_SIGNATORIES = 50
private const val MAX_RETRIES = 5L

/** Where the money of an instruction goes. */
data class InstructionTargetRequest(
    @field:NotNull
    val type: InstructionTargetType?,
    @field:Schema(description = "Exactly for `DEPOSIT_ACCOUNT`: another account of the member.")
    val accountId: UUID? = null,
    @field:Schema(
        description =
            "For `OBLIGATION`: `FEE`, `LOAN` or `SHARES`; left out for the order of the by-laws.",
    )
    val obligation: ObligationType? = null,
    @field:Size(max = MAX_SIGNATORIES)
    @field:Schema(
        description =
            "For `PAYOUT` to a joint, group or company member: who signed, by member id.",
    )
    val signedBy: Set<UUID>? = null,
) {
    internal fun toTarget() =
        InstructionTarget(checkNotNull(type), accountId, obligation, signedBy.orEmpty())
}

/** What a member wants done with their savings on set dates. */
data class CreateStandingInstructionRequest(
    @field:NotNull
    @field:Schema(
        description =
            "`FIXED_AMOUNT` moves the amount; `SWEEP_ABOVE` moves all that is above it.",
    )
    val kind: InstructionKind?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1500.00")
    val amount: String?,
    @field:NotNull
    @field:Valid
    val target: InstructionTargetRequest?,
    @field:NotNull
    val frequency: InstructionFrequency?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The first due date, after today; the others are counted from it.",
    )
    val startsOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val endsOn: LocalDate? = null,
    @field:Min(0)
    @field:Max(MAX_RETRIES)
    @field:Schema(
        example = "3",
        description = "How many more days a refused due date is tried; none when left out.",
    )
    val retries: Int? = null,
) {
    internal fun toTerms() =
        InstructionTerms(
            kind = checkNotNull(kind),
            amount = checkNotNull(amount).toBigDecimal(),
            target = checkNotNull(target).toTarget(),
            schedule =
                InstructionSchedule(
                    checkNotNull(frequency),
                    checkNotNull(startsOn),
                    endsOn,
                    retries ?: 0,
                ),
        )
}

/** Where the money of a recorded instruction goes. */
data class InstructionTargetResponse(
    val type: InstructionTargetType,
    val accountId: UUID?,
    val obligation: ObligationType?,
    val signedBy: Set<UUID>,
)

/** A standing instruction. */
data class StandingInstructionResponse(
    val id: UUID,
    val savingsAccountId: UUID,
    val kind: InstructionKind,
    @field:Schema(example = "1500.00")
    val amount: String,
    val target: InstructionTargetResponse,
    val frequency: InstructionFrequency,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val givenOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val startsOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val endsOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The due date that is carried out next, while it is `ACTIVE`.",
    )
    val nextRunOn: LocalDate?,
    val retries: Int,
    val status: InstructionStatus,
    val rowVersion: Long,
)

/** What became of one due date. */
data class InstructionRunResponse(
    val id: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val dueOn: LocalDate,
    val status: InstructionRunStatus,
    val attempts: Int,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val attemptedOn: LocalDate,
    @field:Schema(
        example = "deposits.insufficient_balance",
        description = "The code of the last refusal, while it stands.",
    )
    val failureCode: String?,
    val movementId: UUID?,
)

/** What to pay with the savings of an account. */
data class PayObligationRequest(
    @field:Schema(
        description = "`FEE`, `LOAN` or `SHARES`; left out for the order of the by-laws.",
    )
    val obligation: ObligationType? = null,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1500.00")
    val amount: String?,
)

/** The movement that paid what the member owes. */
data class ObligationPaymentResponse(
    val movementId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val valueDate: LocalDate,
)

/** The response of what paid an obligation. */
internal fun DepositMovement.toPaymentResponse() = ObligationPaymentResponse(id, valueDate)

/** The response of one instruction. */
internal fun StandingInstruction.toResponse(): StandingInstructionResponse {
    val (kind, amount, target) = terms
    val schedule = terms.schedule
    return StandingInstructionResponse(
        id = id,
        savingsAccountId = fromAccountId,
        kind = kind,
        amount = amount.inCurrency(currencyCode),
        target =
            InstructionTargetResponse(
                target.type,
                target.accountId,
                target.obligation,
                target.signedBy,
            ),
        frequency = schedule.frequency,
        givenOn = givenOn,
        startsOn = schedule.startsOn,
        endsOn = schedule.endsOn,
        nextRunOn = nextRunOn,
        retries = schedule.retries,
        status = status,
        rowVersion = rowVersion,
    )
}

/** The response of one due date. */
internal fun InstructionRun.toResponse() =
    InstructionRunResponse(
        id = id,
        dueOn = dueOn,
        status = status,
        attempts = attempts,
        attemptedOn = attemptedOn,
        failureCode = failureCode,
        movementId = movementId,
    )
