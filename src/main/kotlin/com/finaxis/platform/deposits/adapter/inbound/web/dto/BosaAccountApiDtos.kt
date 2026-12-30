package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.account.AccountOpening
import com.finaxis.platform.deposits.application.account.ContributionPlan
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.OpenDepositAccountCommand
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.InterestRoute
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** An account of member deposits to open in the member's home branch. */
data class OpenBosaAccountRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val bosaProductId: UUID?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "1000.00",
        description = "What the member agreed to pay each month, from this month on, if stated.",
    )
    val monthlyAmount: String?,
    @field:Schema(description = "Where the yearly interest goes; the by-laws' default if null.")
    val interestRoute: InterestRoute?,
) {
    internal fun toCommand() =
        OpenDepositAccountCommand(
            memberId = checkNotNull(memberId),
            productId = checkNotNull(bosaProductId),
            opening = AccountOpening(interestRoute = interestRoute),
            monthlyAmount = monthlyAmount?.toBigDecimal(),
        )
}

/** A member's account of non-withdrawable deposits; amounts are strings of [currencyCode]. */
data class BosaAccountResponse(
    val id: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val bosaProductId: UUID,
    val productCode: String,
    val productName: String,
    val branchId: UUID,
    val status: DepositAccountStatus,
    val currencyCode: String,
    @field:Schema(example = "25000.00")
    val balance: String,
    @field:Schema(
        example = "20000.00",
        description = "The balance less what is held; zero when a legal order names more.",
    )
    val availableBalance: String,
    @field:Schema(description = "Null while the by-laws' default applies.")
    val interestRoute: InterestRoute?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val openedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val closedOn: LocalDate?,
    val rowVersion: Long,
)

/** The response of one account of member deposits. */
internal fun DepositAccount.toBosaResponse() =
    BosaAccountResponse(
        id = id,
        accountNumber = accountNumber,
        memberId = memberId,
        bosaProductId = depositProductId,
        productCode = productCode,
        productName = productName,
        branchId = branchId,
        status = status,
        currencyCode = currencyCode,
        balance = ledgerBalance.inCurrency(currencyCode),
        availableBalance = available.max(BigDecimal.ZERO).inCurrency(currencyCode),
        interestRoute = interestRoute,
        openedOn = openedOn,
        closedOn = closedOn,
        rowVersion = rowVersion,
    )

/** Where the yearly interest goes. */
data class BosaInterestRouteRequest(
    @field:Schema(description = "Null goes back to the by-laws' default.")
    val interestRoute: InterestRoute?,
)

/** What a member agreed to pay each month from a month on. */
data class AgreeContributionRequest(
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1000.00")
    val monthlyAmount: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The first day of this month or of one within a year.",
    )
    val effectiveFrom: LocalDate?,
)

/** What a member agreed to pay each month; the last one stated for a month counts. */
data class ContributionPlanResponse(
    val id: UUID,
    val bosaAccountId: UUID,
    @field:Schema(example = "1000.00")
    val monthlyAmount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
    val createdAt: OffsetDateTime,
    val createdBy: UUID?,
)

/** The response of one plan of an account in [currencyCode]. */
internal fun ContributionPlan.toResponse(currencyCode: String) =
    ContributionPlanResponse(
        id = id,
        bosaAccountId = depositAccountId,
        monthlyAmount = monthlyAmount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        effectiveFrom = effectiveFrom,
        createdAt = createdAt.atUtc(),
        createdBy = createdBy,
    )

/** What stating a plan answers. */
data class ContributionPlanMutationResponse(
    val id: UUID,
    val bosaAccountId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
)
