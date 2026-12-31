package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.finaxis.platform.lending.domain.AcceptanceMethod
import com.finaxis.platform.lending.domain.AppraisalRule
import com.finaxis.platform.lending.domain.AppraisalRuleType
import com.finaxis.platform.lending.domain.AppraisalTerms
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.DayCount
import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.InterestTerms
import com.finaxis.platform.lending.domain.LateInterest
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanComponent
import com.finaxis.platform.lending.domain.OfferTerms
import com.finaxis.platform.lending.domain.PenaltyBase
import com.finaxis.platform.lending.domain.PenaltyRule
import com.finaxis.platform.lending.domain.PrepaymentMode
import com.finaxis.platform.lending.domain.ProductStage
import com.finaxis.platform.lending.domain.RepaymentFrequency
import com.finaxis.platform.lending.domain.RepaymentTerms
import com.finaxis.platform.lending.domain.SecurityKind
import com.finaxis.platform.lending.domain.SecurityRequirement
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

private const val MAX_PARTS = 10

/** The interest of a product. */
data class LoanInterestDto(
    @field:NotNull
    val method: InterestMethod?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "12", description = "Percent a year, 0 to 200.")
    val annualRate: String?,
    @field:NotNull
    @field:Schema(
        description =
            "What a member who pays late owes: interest on the real balance, or the " +
                "schedule's. Flat interest is always AS_SCHEDULED.",
    )
    val lateInterest: LateInterest?,
    @field:NotNull
    val dayCount: DayCount?,
) {
    internal fun toTerms() =
        InterestTerms(
            method = checkNotNull(method),
            annualRate = checkNotNull(annualRate).toBigDecimal(),
            late = checkNotNull(lateInterest),
            dayCount = checkNotNull(dayCount),
        )
}

/** When and how a loan is paid back. */
data class LoanRepaymentDto(
    @field:NotNull
    val frequency: RepaymentFrequency?,
    @field:NotNull
    val instalmentsMin: Int?,
    @field:NotNull
    @field:Schema(description = "At most 520, and no longer than the law lets a loan run.")
    val instalmentsMax: Int?,
    @field:Schema(description = "The first instalments without principal; 0 if left out.")
    val principalGrace: Int?,
    @field:Schema(description = "The first instalments that pay nothing; 0 if left out.")
    val interestGrace: Int?,
    @field:Schema(description = "The day of the month; the day of the payout if left out.")
    val dueDay: Int?,
    @field:Schema(description = "The least days from payout to first instalment; 0 if left out.")
    val firstInstalmentDays: Int?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "10", description = "Every instalment but the last is a multiple.")
    val roundingStep: String?,
    @field:NotEmpty
    @field:Size(max = MAX_PARTS)
    @field:Schema(description = "What a repayment pays first, second, third and last.")
    val allocationOrder: List<LoanComponent>?,
    @field:NotNull
    val prepaymentMode: PrepaymentMode?,
) {
    internal fun toTerms() =
        RepaymentTerms(
            frequency = checkNotNull(frequency),
            instalmentsMin = checkNotNull(instalmentsMin),
            instalmentsMax = checkNotNull(instalmentsMax),
            principalGrace = principalGrace ?: 0,
            interestGrace = interestGrace ?: 0,
            dueDay = dueDay,
            firstInstalmentDays = firstInstalmentDays ?: 0,
            roundingStep = checkNotNull(roundingStep).toBigDecimal(),
            allocationOrder = checkNotNull(allocationOrder),
            prepaymentMode = checkNotNull(prepaymentMode),
        )
}

/** One rule an applicant has to satisfy. */
data class LoanAppraisalRuleDto(
    @field:NotNull
    val type: AppraisalRuleType?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "3", description = "A multiple, a percent, months, an amount, loans.")
    val limit: String?,
) {
    internal fun toRule() = AppraisalRule(checkNotNull(type), checkNotNull(limit).toBigDecimal())
}

/** What an application goes through before the approval policy's stages. */
data class LoanAppraisalDto(
    @field:Size(max = MAX_PARTS)
    @field:Schema(description = "At least as strict as the by-laws; what they ask always applies.")
    val rules: List<@Valid LoanAppraisalRuleDto>?,
    @field:NotEmpty
    @field:Size(max = MAX_PARTS)
    @field:Schema(description = "In order; APPRAISAL is always one of them.")
    val route: List<ProductStage>?,
    @field:Schema(description = "Months for which a member counts as new; never if left out.")
    val newMemberMonths: Int?,
) {
    internal fun toTerms() =
        AppraisalTerms(
            rules = rules.orEmpty().map { it.toRule() },
            route = checkNotNull(route),
            newMemberMonths = newMemberMonths,
        )
}

/** How much of the principal one kind of security covers. */
data class LoanSecurityDto(
    @field:NotNull
    val kind: SecurityKind?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "100", description = "Percent of the principal, above 0 to 100.")
    val coverPercent: String?,
) {
    internal fun toRequirement() =
        SecurityRequirement(checkNotNull(kind), checkNotNull(coverPercent).toBigDecimal())
}

/** One charge. */
data class LoanChargeDto(
    @field:NotNull
    @field:Schema(example = "PROCESSING")
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Processing fee")
    val name: String?,
    @field:NotNull
    val basis: ChargeBasis?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "1.5", description = "An amount, or a percent of the principal.")
    val value: String?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(description = "The least a percent comes to.")
    val minimum: String?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(description = "The most a percent comes to.")
    val maximum: String?,
    @field:NotNull
    val timing: ChargeTiming?,
    @field:Schema(description = "Whose money it is; FEES if left out.")
    val role: ChargeRole?,
) {
    internal fun toCharge() =
        LoanCharge(
            code = checkNotNull(code),
            name = checkNotNull(name),
            basis = checkNotNull(basis),
            value = checkNotNull(value).toBigDecimal(),
            minimum = minimum?.toBigDecimal(),
            maximum = maximum?.toBigDecimal(),
            timing = checkNotNull(timing),
            role = role ?: ChargeRole.FEES,
        )
}

/** What an instalment that is late costs. */
data class LoanPenaltyDto(
    @field:NotNull
    val basis: ChargeBasis?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    val value: String?,
    @field:Schema(description = "What a percent is of; stated for a percent only.")
    val base: PenaltyBase?,
    @field:Schema(description = "Days an instalment may be late for nothing; 0 if left out.")
    val graceDays: Int?,
    @field:Schema(description = "Charged again each month it stays late; once if left out.")
    val monthly: Boolean?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(description = "The most one instalment ever costs.")
    val maximum: String?,
) {
    internal fun toRule() =
        PenaltyRule(
            basis = checkNotNull(basis),
            value = checkNotNull(value).toBigDecimal(),
            base = base,
            graceDays = graceDays ?: 0,
            monthly = monthly ?: false,
            maximum = maximum?.toBigDecimal(),
        )
}

/** How an offer is accepted, and for how long it stands. */
data class LoanOfferDto(
    @field:NotEmpty
    @field:Size(max = MAX_PARTS)
    val acceptanceMethods: List<AcceptanceMethod>?,
    @field:NotNull
    @field:Schema(example = "30", description = "1 to 365.")
    val days: Int?,
) {
    internal fun toTerms() = OfferTerms(checkNotNull(acceptanceMethods), checkNotNull(days))
}
