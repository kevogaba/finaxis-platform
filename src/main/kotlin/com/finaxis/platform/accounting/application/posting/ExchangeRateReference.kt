package com.finaxis.platform.accounting.application.posting

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The approved reference exchange rate a product should declare from (ADR 0054 decision 5): what
 * one unit of [currencyCode] was worth in the tenant's functional currency on [rateDate], in the
 * direction of a declared rate (functional units per one unit, ADR 0050 decision 3).
 */
data class ReferenceExchangeRate(
    val currencyCode: String,
    val rateDate: LocalDate,
    val functionalPerUnitRate: BigDecimal,
)

/**
 * The read port a product module declares its foreign-currency rates from (ADR 0054 decision 5), so
 * that the common case never trips the engine's check. It answers the engine's own lookup, through
 * the same function, so a rate it returns is the one the engine compares a declaration with.
 *
 * It needs no permission of its own: like [PostingService] it is called by a module acting inside
 * its own business transaction, with the tenant it is posting for. It writes nothing and may be
 * called inside a posting transaction, where it joins it.
 */
interface ExchangeRateReference {
    /**
     * The approved `DAILY` reference for [currencyCode] on [date] in [organisationId]: the approved
     * row with the greatest rate date on or before [date], no older than the tenant's maximum rate
     * age for that currency (the widest bound, 31 days, when the tenant enforces no tolerance).
     * Null when there is none, which is what an enforcing tenant's posting would be refused for
     * (`accounting.exchange_rate_reference_missing`).
     */
    fun rateFor(
        organisationId: UUID,
        currencyCode: String,
        date: LocalDate,
    ): ReferenceExchangeRate?
}
