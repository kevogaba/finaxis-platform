package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.account.AccountOpening
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.OpenDepositAccountCommand
import com.finaxis.platform.deposits.application.query.DepositAccountView
import com.finaxis.platform.deposits.domain.DepositAccountDetails
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositBeneficiary
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTarget
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The child a children's account is for. The string form holds nothing of theirs. */
data class SavingsChild(
    @field:NotNull
    @field:Schema(description = "1 to 100 characters.")
    val name: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "01-01-2020", type = "string")
    val bornOn: LocalDate?,
) {
    override fun toString(): String = "SavingsChild(redacted)"
}

/** What a target account saves towards; the amount is a string of the account's currency. */
data class SavingsTarget(
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "50000.00")
    val amount: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val targetOn: LocalDate?,
)

/** What is stated about a savings account beyond its product; it replaces what was. */
data class SavingsAccountDetailsRequest(
    @field:Schema(example = "School fees", description = "1 to 100 characters, if any.")
    val name: String?,
    @field:Valid
    @field:Schema(description = "Exactly for a CHILDREN product.")
    val child: SavingsChild?,
    @field:Valid
    @field:Schema(description = "Only for a TARGET product.")
    val target: SavingsTarget?,
) {
    internal fun toDetails() =
        DepositAccountDetails(
            name = name,
            beneficiary =
                child?.let {
                    DepositBeneficiary(checkNotNull(it.name), checkNotNull(it.bornOn))
                },
            target =
                target?.let {
                    DepositTarget(
                        checkNotNull(it.amount).toBigDecimal(),
                        checkNotNull(it.targetOn),
                    )
                },
        )

    override fun toString(): String = "SavingsAccountDetailsRequest(redacted)"
}

/** A savings account to open in the member's home branch. */
data class OpenSavingsAccountRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val savingsProductId: UUID?,
    @field:Valid
    val details: SavingsAccountDetailsRequest?,
) {
    internal fun toCommand() =
        OpenDepositAccountCommand(
            memberId = checkNotNull(memberId),
            productId = checkNotNull(savingsProductId),
            opening = AccountOpening(details?.toDetails() ?: DepositAccountDetails()),
        )
}

/** A member's savings account; amounts are strings of [currencyCode]. */
data class SavingsAccountResponse(
    val id: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val savingsProductId: UUID,
    val productCode: String,
    val productName: String,
    val productType: DepositProductType,
    val branchId: UUID,
    val name: String?,
    val target: SavingsTarget?,
    val status: DepositAccountStatus,
    val currencyCode: String,
    @field:Schema(example = "25000.00")
    val balance: String,
    @field:Schema(
        example = "20000.00",
        description = "The balance less what is held; zero when a legal order names more.",
    )
    val availableBalance: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val openedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val lastMemberActivityOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val dormantSince: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val closedOn: LocalDate?,
    @field:Schema(description = "Whether a term runs: nothing enters or leaves until it ends.")
    val termRunning: Boolean,
    val rowVersion: Long,
)

/** One savings account with the child it is for, whom only this read names. */
data class SavingsAccountDetailResponse(
    val account: SavingsAccountResponse,
    val child: SavingsChild?,
)

/** The response of one savings account. */
internal fun DepositAccount.toSavingsResponse() =
    SavingsAccountResponse(
        id = id,
        accountNumber = accountNumber,
        memberId = memberId,
        savingsProductId = depositProductId,
        productCode = productCode,
        productName = productName,
        productType = productType,
        branchId = branchId,
        name = name,
        target = target?.let { SavingsTarget(it.amount.inCurrency(currencyCode), it.on) },
        status = status,
        currencyCode = currencyCode,
        balance = ledgerBalance.inCurrency(currencyCode),
        availableBalance = available.max(BigDecimal.ZERO).inCurrency(currencyCode),
        openedOn = openedOn,
        lastMemberActivityOn = lastMemberActivityOn,
        dormantSince = dormantSince,
        closedOn = closedOn,
        termRunning = termRunning,
        rowVersion = rowVersion,
    )

/** The response of one savings account read by itself. */
internal fun DepositAccountView.toSavingsResponse() =
    SavingsAccountDetailResponse(
        account = account.toSavingsResponse(),
        child = beneficiary?.let { SavingsChild(it.name, it.bornOn) },
    )
