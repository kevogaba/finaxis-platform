package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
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
 * `validation_failed`, so no leg reaches the service that `V8` would refuse.
 */
fun List<PostingRuleLegRequest>.toLegs(): List<PostingRuleLeg> =
    mapIndexed { index, leg ->
        val percentage = leg.amountPercentage?.let(::BigDecimal) ?: BigDecimal(ONE_HUNDRED)
        if (percentage.signum() <= 0 || percentage > BigDecimal(ONE_HUNDRED)) {
            throw InvalidRequestException(
                "validation_failed",
                "amount_percentage must be greater than 0 and at most 100.",
            )
        }
        PostingRuleLeg(
            legNumber = index + 1,
            side = requireNotNull(leg.side),
            accountResolution = AccountResolution.FIXED_ACCOUNT,
            accountId = requireNotNull(leg.accountId),
            amountSource = requireNotNull(leg.amountSource),
            amountPercentage = percentage,
            isResidual = leg.isResidual,
            narrative = leg.narrative,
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
        )
    }
