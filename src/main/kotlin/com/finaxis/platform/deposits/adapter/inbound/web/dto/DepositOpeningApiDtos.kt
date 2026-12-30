package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.opening.AccountOpeningBalance
import com.finaxis.platform.deposits.application.opening.DepositOpeningTotal
import com.finaxis.platform.deposits.application.opening.OpeningTerm
import com.finaxis.platform.deposits.application.opening.StatedDepositOpening
import com.finaxis.platform.deposits.domain.TermInstruction
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What some of the members' non-withdrawable deposits held. */
data class StateBosaOpeningLinesRequest(
    @field:NotNull
    @field:Size(min = 1, max = 500)
    val lines: List<@Valid BosaOpeningLineRequest>?,
) {
    override fun toString(): String = "StateBosaOpeningLinesRequest"
}

/** What one member held in one product. */
data class BosaOpeningLineRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val bosaProductId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "48000.00",
        description = "In the product's currency. Zero takes the member out of the detail.",
    )
    val amount: String?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "2000.00",
        description =
            "What the member agreed to pay each month, if anything. It applies from the month of " +
                "the day after the opening date.",
    )
    val monthlyAmount: String? = null,
) {
    override fun toString(): String = "BosaOpeningLineRequest"
}

/** The line as the service takes it. */
internal fun BosaOpeningLineRequest.toOpening() =
    AccountOpeningBalance(
        memberId = checkNotNull(memberId),
        depositProductId = checkNotNull(bosaProductId),
        amount = BigDecimal(checkNotNull(amount)),
        monthlyAmount = monthlyAmount?.let(::BigDecimal),
    )

/** What some of the members' savings accounts held. */
data class StateSavingsOpeningLinesRequest(
    @field:NotNull
    @field:Size(min = 1, max = 500)
    val lines: List<@Valid SavingsOpeningLineRequest>?,
) {
    override fun toString(): String = "StateSavingsOpeningLinesRequest"
}

/** What one savings account held. */
data class SavingsOpeningLineRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val savingsProductId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = OLD_NUMBER_PATTERN)
    @field:Schema(
        example = "SAV-000417",
        description =
            "The account's number in the old books. With the product it names the line; stating " +
                "it again replaces the line.",
    )
    val oldAccountNumber: String?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "1500.00",
        description = "In the product's currency. Zero takes the account out of the detail.",
    )
    val amount: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "14-02-2026",
        description =
            "When the member last used the account, if known; not after the opening date, which " +
                "counts without it. Dormancy counts from it.",
    )
    val lastActivityOn: LocalDate? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "12.40",
        description =
            "The interest the old books owed the account, up to and with the opening date, and " +
                "had not added to it. Left out when there is none.",
    )
    val accruedInterest: String? = null,
    @field:Valid
    @field:Schema(description = "The term a fixed or call deposit is in; exactly for those.")
    val term: OpeningTermRequest? = null,
) {
    override fun toString(): String = "SavingsOpeningLineRequest"

    private companion object {
        const val OLD_NUMBER_PATTERN = "^[A-Za-z0-9][A-Za-z0-9 ./_-]{0,59}$"
    }
}

/** The line as the service takes it. */
internal fun SavingsOpeningLineRequest.toOpening() =
    AccountOpeningBalance(
        memberId = checkNotNull(memberId),
        depositProductId = checkNotNull(savingsProductId),
        amount = BigDecimal(checkNotNull(amount)),
        lineReference = checkNotNull(oldAccountNumber),
        lastActivityOn = lastActivityOn,
        accruedInterest = accruedInterest?.let(::BigDecimal),
        term = term?.toTerm(),
    )

/** What the family's whole detail of a batch totals. */
data class DepositOpeningTotalsResponse(
    val openingBalanceBatchId: UUID,
    @field:Schema(
        description =
            "One for each branch. The batch's line on the family's control account must credit " +
                "the same amount in the branch before the batch is submitted.",
    )
    val totals: List<DepositOpeningTotalResponse>,
)

/** What a batch opens for one family in one branch. */
data class DepositOpeningTotalResponse(
    val branchId: UUID,
    val currencyCode: String,
    @field:Schema(example = "250000.00")
    val amount: String,
    @field:Schema(description = "How many accounts the amount is spread over.")
    val accounts: Long,
    @field:Schema(
        example = "310.25",
        description =
            "The interest savings accounts are owed, which the batch's line on the " +
                "`ACCRUED_INTEREST_PAYABLE` account must credit. Zero for member deposits.",
    )
    val accruedInterest: String,
)

/** The totals of the batch [batchId]. */
internal fun List<DepositOpeningTotal>.toResponse(batchId: UUID) =
    DepositOpeningTotalsResponse(
        batchId,
        map { it.toResponse() },
    )

/** The response of one total. */
internal fun DepositOpeningTotal.toResponse() =
    DepositOpeningTotalResponse(
        branchId = branchId,
        currencyCode = currencyCode,
        amount = amount.inCurrency(currencyCode),
        accounts = accounts,
        accruedInterest = accruedInterest.inCurrency(currencyCode),
    )

/** What one member's non-withdrawable deposit opens with. */
data class BosaOpeningLineResponse(
    val memberId: UUID,
    val bosaProductId: UUID,
    val productCode: String,
    val branchId: UUID,
    @field:Schema(example = "48000.00")
    val amount: String,
    val currencyCode: String,
    @field:Schema(example = "2000.00")
    val monthlyAmount: String?,
    @field:Schema(description = "The account, once there is one.")
    val bosaAccountId: UUID?,
    val accountNumber: String?,
) {
    override fun toString(): String = "BosaOpeningLineResponse(bosaAccountId=$bosaAccountId)"
}

/** The response of one line of the non-withdrawable deposits. */
internal fun StatedDepositOpening.toBosaResponse() =
    BosaOpeningLineResponse(
        memberId = memberId,
        bosaProductId = depositProductId,
        productCode = productCode,
        branchId = branchId,
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        monthlyAmount = monthlyAmount?.inCurrency(currencyCode),
        bosaAccountId = depositAccountId,
        accountNumber = accountNumber,
    )

/** What one savings account opens with. */
data class SavingsOpeningLineResponse(
    val memberId: UUID,
    val savingsProductId: UUID,
    val productCode: String,
    val branchId: UUID,
    val oldAccountNumber: String,
    @field:Schema(example = "1500.00")
    val amount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val lastActivityOn: LocalDate?,
    @field:Schema(example = "12.40")
    val accruedInterest: String?,
    val term: OpeningTermResponse?,
    @field:Schema(description = "The account, once the batch was approved.")
    val savingsAccountId: UUID?,
    val accountNumber: String?,
) {
    override fun toString(): String =
        "SavingsOpeningLineResponse(savingsAccountId=$savingsAccountId)"
}

/** The response of one line of the savings. */
internal fun StatedDepositOpening.toSavingsResponse() =
    SavingsOpeningLineResponse(
        memberId = memberId,
        savingsProductId = depositProductId,
        productCode = productCode,
        branchId = branchId,
        oldAccountNumber = checkNotNull(lineReference),
        amount = amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        lastActivityOn = lastActivityOn,
        accruedInterest = accruedInterest?.inCurrency(currencyCode),
        term =
            term?.let {
                OpeningTermResponse(
                    it.ratePercent.asPercent(),
                    it.placedOn,
                    it.maturesOn,
                    it.instruction,
                )
            },
        savingsAccountId = depositAccountId,
        accountNumber = accountNumber,
    )

/** The term an account is in when it is brought in. */
data class OpeningTermRequest(
    @field:NotNull
    @field:Pattern(regexp = PERCENT_PATTERN)
    @field:Schema(example = "10.5", description = "What it earns a year, to its end.")
    val ratePercent: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "14-02-2026")
    val placedOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "14-08-2026",
        description = "The first day a fixed deposit no longer earns, after the opening date.",
    )
    val maturesOn: LocalDate? = null,
    @field:Schema(
        description =
            "For a fixed deposit, `ROLL_PRINCIPAL` or `ROLL_ALL`; staff may change it once the " +
                "account is open.",
    )
    val instruction: TermInstruction? = null,
) {
    override fun toString(): String = "OpeningTermRequest"

    internal fun toTerm() =
        OpeningTerm(
            BigDecimal(checkNotNull(ratePercent)),
            checkNotNull(placedOn),
            maturesOn,
            instruction,
        )
}

/** The term an account is brought in with. */
data class OpeningTermResponse(
    @field:Schema(example = "10.5")
    val ratePercent: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val placedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val maturesOn: LocalDate?,
    val instruction: TermInstruction?,
)
