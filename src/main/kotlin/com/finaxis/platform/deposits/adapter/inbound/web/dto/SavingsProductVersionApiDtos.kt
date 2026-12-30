package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.domain.DayCount
import com.finaxis.platform.deposits.domain.DepositCharges
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.RateTier
import com.finaxis.platform.deposits.domain.TierMethod
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** One step of a rate table. */
data class RateTierDto(
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "0.00", description = "The balance the rate starts from.")
    val from: String?,
    @field:NotNull
    @field:Pattern(regexp = PERCENT_PATTERN)
    @field:Schema(example = "4.5", description = "Percent a year.")
    val rate: String?,
)

/** What an account is charged; what is left out is free. */
data class DepositChargesDto(
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "50.00", description = "For each withdrawal.")
    val withdrawal: String?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "20.00", description = "Each month.")
    val monthly: String?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "100.00", description = "In a month the minimum balance is not kept.")
    val belowMinimum: String?,
)

/** The whole terms of a new version of a savings or term deposit product. */
data class ProposeSavingsProductVersionRequest(
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate?,
    @field:NotNull
    @field:Schema(description = "How a day's interest is taken from a yearly rate.")
    val dayCount: DayCount?,
    @field:NotNull
    @field:Schema(description = "AT_MATURITY exactly for a FIXED or CALL product.")
    val interestPayment: InterestPayment?,
    @field:Size(max = MAX_TIERS)
    @field:Schema(
        description =
            "The rate table, the first from 0 and each next one from more. Left out only with " +
                "NONE.",
    )
    val rateTiers: List<@Valid RateTierDto>?,
    @field:Schema(
        description = "Whether a rate applies to the whole balance or to each part of it.",
    )
    val tierMethod: TierMethod?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "0.00",
        description = "The least balance that earns interest; zero when left out.",
    )
    val minimumInterestBalance: String?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "500.00",
        description = "What a withdrawal leaves in the account; zero when left out.",
    )
    val minimumBalance: String?,
    @field:Schema(description = "The most withdrawals in a month; no limit when left out.")
    val withdrawalLimitCount: Int?,
    @field:Schema(description = "HOLIDAY only: the first month withdrawals are open, 1 to 12.")
    val withdrawalsFrom: Int?,
    @field:Schema(description = "HOLIDAY only: the last month withdrawals are open, 1 to 12.")
    val withdrawalsTo: Int?,
    @field:Valid
    val charges: DepositChargesDto?,
    @field:Schema(
        description =
            "The months without activity before an account is dormant, 1 to 120. Required but " +
                "for FIXED and CALL.",
    )
    val dormancyMonths: Int?,
    @field:Schema(description = "FIXED only: the shortest term, in months.")
    val termMonthsMin: Int?,
    @field:Schema(description = "FIXED only: the longest term, in months, at most 120.")
    val termMonthsMax: Int?,
    @field:Schema(description = "CALL only: the days of notice, 1 to 365.")
    val callNoticeDays: Int?,
    @field:Pattern(regexp = PERCENT_PATTERN)
    @field:Schema(
        example = "50",
        description = "FIXED and CALL: the percent of the interest kept when ended early.",
    )
    val earlyInterestPercent: String?,
    @field:NotNull
    @field:Schema(
        description =
            "An APPROVED account mapping set that covers the product's events and maps " +
                "SAVINGS_DEPOSITS to the savings control account.",
    )
    val mappingSetId: UUID?,
) {
    internal fun toTerms() =
        DepositTerms(
            effectiveFrom = checkNotNull(effectiveFrom),
            dayCount = checkNotNull(dayCount),
            interestPayment = checkNotNull(interestPayment),
            mappingSetId = checkNotNull(mappingSetId),
            rateTiers =
                rateTiers.orEmpty().map {
                    RateTier(
                        from = checkNotNull(it.from).toBigDecimal(),
                        rate = checkNotNull(it.rate).toBigDecimal(),
                    )
                },
            tierMethod = tierMethod,
            minimumInterestBalance = minimumInterestBalance?.toBigDecimal() ?: BigDecimal.ZERO,
            minimumBalance = minimumBalance?.toBigDecimal() ?: BigDecimal.ZERO,
            withdrawalLimitCount = withdrawalLimitCount,
            withdrawalsFrom = withdrawalsFrom,
            withdrawalsTo = withdrawalsTo,
            charges =
                charges?.let {
                    DepositCharges(
                        withdrawal = it.withdrawal?.toBigDecimal(),
                        monthly = it.monthly?.toBigDecimal(),
                        belowMinimum = it.belowMinimum?.toBigDecimal(),
                    )
                },
            dormancyMonths = dormancyMonths,
            termMonthsMin = termMonthsMin,
            termMonthsMax = termMonthsMax,
            callNoticeDays = callNoticeDays,
            earlyInterestPercent = earlyInterestPercent?.toBigDecimal(),
        )

    private companion object {
        const val MAX_TIERS = 20
    }
}

/** One version of a savings product's terms; amounts are strings of [currencyCode]. */
data class SavingsProductVersionResponse(
    val id: UUID,
    val savingsProductId: UUID,
    val versionNumber: Int,
    val status: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveTo: LocalDate?,
    val currencyCode: String,
    val dayCount: DayCount,
    val interestPayment: InterestPayment,
    val rateTiers: List<RateTierDto>,
    val tierMethod: TierMethod?,
    @field:Schema(example = "0.00")
    val minimumInterestBalance: String,
    @field:Schema(example = "500.00")
    val minimumBalance: String,
    val withdrawalLimitCount: Int?,
    val withdrawalsFrom: Int?,
    val withdrawalsTo: Int?,
    val charges: DepositChargesDto?,
    val dormancyMonths: Int?,
    val termMonthsMin: Int?,
    val termMonthsMax: Int?,
    val callNoticeDays: Int?,
    @field:Schema(example = "50")
    val earlyInterestPercent: String?,
    val mappingSetId: UUID,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** The response of one version. */
internal fun DepositProductVersion.toSavingsResponse() =
    SavingsProductVersionResponse(
        id = id,
        savingsProductId = depositProductId,
        versionNumber = versionNumber,
        status = status.name,
        effectiveFrom = terms.effectiveFrom,
        effectiveTo = effectiveTo,
        currencyCode = currencyCode,
        dayCount = terms.dayCount,
        interestPayment = terms.interestPayment,
        rateTiers =
            terms.rateTiers.map {
                RateTierDto(it.from.inCurrency(currencyCode), it.rate.asPercent())
            },
        tierMethod = terms.tierMethod,
        minimumInterestBalance = terms.minimumInterestBalance.inCurrency(currencyCode),
        minimumBalance = terms.minimumBalance.inCurrency(currencyCode),
        withdrawalLimitCount = terms.withdrawalLimitCount,
        withdrawalsFrom = terms.withdrawalsFrom,
        withdrawalsTo = terms.withdrawalsTo,
        charges =
            terms.charges?.let {
                DepositChargesDto(
                    withdrawal = it.withdrawal?.inCurrency(currencyCode),
                    monthly = it.monthly?.inCurrency(currencyCode),
                    belowMinimum = it.belowMinimum?.inCurrency(currencyCode),
                )
            },
        dormancyMonths = terms.dormancyMonths,
        termMonthsMin = terms.termMonthsMin,
        termMonthsMax = terms.termMonthsMax,
        callNoticeDays = terms.callNoticeDays,
        earlyInterestPercent = terms.earlyInterestPercent?.asPercent(),
        mappingSetId = terms.mappingSetId,
        proposedBy = proposedBy,
        proposedAt = proposedAt.atUtc(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.atUtc(),
        decisionReason = decisionReason,
        rowVersion = rowVersion,
    )
