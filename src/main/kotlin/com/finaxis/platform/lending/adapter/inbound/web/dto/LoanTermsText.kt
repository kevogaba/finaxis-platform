package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.finaxis.platform.lending.domain.AppraisalRuleType
import com.finaxis.platform.lending.domain.AppraisalTerms
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.InterestTerms
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.PenaltyRule
import com.finaxis.platform.lending.domain.RepaymentTerms
import java.math.BigDecimal

/** The terms as a read shows them, in the shape in which they are proposed. */
internal fun LoanTerms.toText(currencyCode: String) =
    LoanTermsDto(
        effectiveFrom = effectiveFrom,
        amountMin = amountMin.inCurrency(currencyCode),
        amountMax = amountMax.inCurrency(currencyCode),
        interest = interest.toText(),
        repayment = repayment.toText(currencyCode),
        appraisal = appraisal.toText(currencyCode),
        security = security.map { LoanSecurityDto(it.kind, it.coverPercent.asNumber()) },
        charges = charges.map { it.toText(currencyCode) },
        penalty = penalty?.toText(currencyCode),
        offer = LoanOfferDto(offer.acceptanceMethods, offer.days),
        topUpAllowed = topUpAllowed,
        tranchesAllowed = tranchesAllowed,
        authorityApprovalReference = authorityApprovalReference,
        mappingSetId = mappingSetId,
        approvalPolicyId = approvalPolicyId,
        guaranteeReleaseRule = guaranteeReleaseRule,
    )

internal fun InterestTerms.toText() =
    LoanInterestDto(
        method = method,
        annualRate = annualRate.asNumber(),
        lateInterest = late,
        dayCount = dayCount,
    )

private fun RepaymentTerms.toText(currencyCode: String) =
    LoanRepaymentDto(
        frequency = frequency,
        instalmentsMin = instalmentsMin,
        instalmentsMax = instalmentsMax,
        principalGrace = principalGrace,
        interestGrace = interestGrace,
        dueDay = dueDay,
        firstInstalmentDays = firstInstalmentDays,
        roundingStep = roundingStep.inCurrency(currencyCode),
        allocationOrder = allocationOrder,
        prepaymentMode = prepaymentMode,
    )

private fun AppraisalTerms.toText(currencyCode: String) =
    LoanAppraisalDto(
        rules =
            rules.map {
                val isAmount = it.type == AppraisalRuleType.SHARES
                LoanAppraisalRuleDto(
                    it.type,
                    if (isAmount) it.limit.inCurrency(currencyCode) else it.limit.asNumber(),
                )
            },
        route = route,
        newMemberMonths = newMemberMonths,
    )

internal fun LoanCharge.toText(currencyCode: String) =
    LoanChargeDto(
        code = code,
        name = name,
        basis = basis,
        value = valueText(basis, value, currencyCode),
        minimum = minimum?.inCurrency(currencyCode),
        maximum = maximum?.inCurrency(currencyCode),
        timing = timing,
        role = role,
    )

internal fun PenaltyRule.toText(currencyCode: String) =
    LoanPenaltyDto(
        basis = basis,
        value = valueText(basis, value, currencyCode),
        base = base,
        graceDays = graceDays,
        monthly = monthly,
        maximum = maximum?.inCurrency(currencyCode),
    )

private fun valueText(
    basis: ChargeBasis,
    value: BigDecimal,
    currencyCode: String,
): String = if (basis == ChargeBasis.PERCENT) value.asNumber() else value.inCurrency(currencyCode)

/** A percent, a multiple or a count, without the zeros its column adds. */
internal fun BigDecimal.asNumber(): String = stripTrailingZeros().toPlainString()
