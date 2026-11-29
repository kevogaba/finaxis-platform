package com.finaxis.platform.accounting.support

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.domain.MonetaryAmount
import java.math.BigDecimal

/**
 * The sample facts a posting-rule version is previewed against when it is submitted (#365).
 *
 * Every rule these suites build consumes one `PRINCIPAL` fact, so a sample is one fact: enough to
 * allocate every leg and balance the fixtures' two- and three-leg rules.
 */
internal object PostingRuleSampleFacts {
    /** One `PRINCIPAL` fact, in the tenant's functional currency unless [currency] says not. */
    fun principal(
        amount: String = "1000.00",
        currency: String = "KES",
        positionReference: String? = null,
    ) = listOf(
        FinancialFact("PRINCIPAL", MonetaryAmount(BigDecimal(amount), currency), positionReference),
    )
}
