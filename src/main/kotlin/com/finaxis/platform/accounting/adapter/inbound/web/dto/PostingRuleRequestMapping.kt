package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import java.math.BigDecimal

private const val ONE_HUNDRED = 100

/** The selector the request names, its annotations having already run. */
fun PostingRuleSelectorRequest.toSelector(): PostingRuleSelector =
    PostingRuleSelector(
        eventCode = requireNotNull(eventCode),
        productClass = productClass,
        currencyCode = currencyCode,
    )

/**
 * The legs of a request, numbered from 1 by position. A percentage outside (0, 100] is a 400
 * `validation_failed`, so no leg reaches the service that `V8` would refuse. An ordinary leg
 * without a side or a fact is the same 400. A rounding leg (ADR 0057 decision 9) that also names
 * a side, a fact, a percentage or a residual flag is a 422 `accounting.posting_rule_legs_invalid`;
 * it maps to the rounding shape, whose account the service checks at submission and approval.
 * A leg names exactly one account, a fixed one or a role; neither or both is a 400
 * `validation_failed`, and a rounding leg names a fixed account only (422).
 */
fun List<PostingRuleLegRequest>.toLegs(): List<PostingRuleLeg> =
    mapIndexed { index, leg ->
        if (leg.rounding) {
            leg.toRoundingLeg(index + 1)
        } else {
            leg.toFactLeg(index + 1)
        }
    }

/**
 * The account a leg names: exactly one of `account_id` (fixed) and `account_role`. A rounding leg
 * is the tenant's `FX_ROUNDING` account, so a role on it is a 422 (ADR 0057 decision 9).
 */
private fun PostingRuleLegRequest.toAccount(rounding: Boolean): LegAccount {
    if ((accountId == null) == (accountRole == null)) {
        throw InvalidRequestException(
            "validation_failed",
            "account_id or account_role is required, not both.",
        )
    }
    if (rounding && accountRole != null) {
        throw InvalidOperationException(
            code = PostingErrorCodes.POSTING_RULE_LEGS_INVALID,
            safeDetail = "A rounding leg names an account_id, not an account_role.",
        )
    }
    return accountId?.let { LegAccount.Fixed(it) }
        ?: LegAccount.Role(requireNotNull(accountRole))
}

private fun PostingRuleLegRequest.toRoundingLeg(legNumber: Int): PostingRuleLeg {
    if (listOf(side, amountSource, amountPercentage).any { it != null } ||
        isResidual ||
        settlesAtCarrying
    ) {
        throw InvalidOperationException(
            code = PostingErrorCodes.POSTING_RULE_LEGS_INVALID,
            safeDetail =
                "A rounding leg carries no side, amount_source, amount_percentage, is_residual " +
                    "or settles_at_carrying.",
        )
    }
    return PostingRuleLeg(
        legNumber = legNumber,
        side = null,
        account = toAccount(rounding = true),
        amountSource = null,
        amountPercentage = BigDecimal(ONE_HUNDRED),
        isResidual = false,
        narrative = narrative,
        isRounding = true,
    )
}

private fun PostingRuleLegRequest.toFactLeg(legNumber: Int): PostingRuleLeg {
    val percentage = amountPercentage?.let(::BigDecimal) ?: BigDecimal(ONE_HUNDRED)
    if (side == null || amountSource == null) {
        throw InvalidRequestException(
            "validation_failed",
            "side and amount_source are required unless the leg is a rounding leg.",
        )
    }
    if (percentage.signum() <= 0 || percentage > BigDecimal(ONE_HUNDRED)) {
        throw InvalidRequestException(
            "validation_failed",
            "amount_percentage must be greater than 0 and at most 100.",
        )
    }
    return PostingRuleLeg(
        legNumber = legNumber,
        side = side,
        account = toAccount(rounding = false),
        amountSource = amountSource,
        amountPercentage = percentage,
        isResidual = isResidual,
        narrative = narrative,
        settlesAtCarrying = settlesAtCarrying,
    )
}

/** The facts of a request. Amount, currency and code shapes are the annotations'. */
fun List<FinancialFactRequest>?.toFacts(): List<FinancialFact> =
    orEmpty().map { fact ->
        FinancialFact(
            code = requireNotNull(fact.code),
            amount =
                MonetaryAmount(
                    BigDecimal(requireNotNull(fact.amount)),
                    requireNotNull(fact.currencyCode),
                ),
            positionReference = fact.positionReference,
            functionalPerUnitRate = fact.functionalPerUnitRate?.let(::BigDecimal),
            branchId = fact.branchId,
        )
    }
