package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.account.DepositTransfer
import com.finaxis.platform.deposits.application.account.RequestTransferCommand
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.util.UUID

private const val MAX_SIGNATORIES = 50

/** Money to move to another savings account; the amount is a string of the account's currency. */
data class TransferSavingsRequest(
    @field:NotNull
    val toSavingsAccountId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1500.00")
    val amount: String?,
    @field:Size(max = MAX_SIGNATORIES)
    @field:Schema(
        description =
            "The signatories who signed, by member id: for a joint, group or company member who " +
                "gives money to another member.",
    )
    val signedBy: Set<UUID>? = null,
) {
    internal fun toCommand() =
        RequestTransferCommand(
            to = SavingsPolicy,
            toAccountId = checkNotNull(toSavingsAccountId),
            amount = checkNotNull(amount).toBigDecimal(),
            signedBy = signedBy.orEmpty(),
        )
}

/** Money to move into the same member's non-withdrawable deposits. */
data class ContributeFromSavingsRequest(
    @field:NotNull
    val toBosaAccountId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1500.00")
    val amount: String?,
) {
    internal fun toCommand() =
        RequestTransferCommand(
            to = BosaPolicy,
            toAccountId = checkNotNull(toBosaAccountId),
            amount = checkNotNull(amount).toBigDecimal(),
        )
}

/** A transfer that was posted, and the movement it made of each account. */
data class DepositTransferResponse(
    val id: UUID,
    val fromMovementId: UUID,
    val toMovementId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val valueDate: LocalDate,
)

/** The response of one transfer. */
internal fun DepositTransfer.toResponse() =
    DepositTransferResponse(transferId, out.id, into.id, out.valueDate)
