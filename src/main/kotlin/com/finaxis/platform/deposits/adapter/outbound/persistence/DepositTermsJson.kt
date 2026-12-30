package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.domain.DepositCharges
import com.finaxis.platform.deposits.domain.RateTier
import org.jooq.JSONB
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

/**
 * The two terms a version keeps as `JSONB`: its rate table and its charges. Every amount is text,
 * so none passes through a floating-point number. It writes and reads the tree itself, with its
 * own mapper, so neither the API's JSON settings nor reflection decide what a stored row means.
 */
internal object DepositTermsJson {
    private const val FROM = "from"
    private const val RATE = "rate"
    private const val WITHDRAWAL = "withdrawal"
    private const val MONTHLY = "monthly"
    private const val BELOW_MINIMUM = "below_minimum"
    private val mapper: JsonMapper = JsonMapper.builder().build()

    /** The rate table, or null when there is none. */
    fun encodeTiers(tiers: List<RateTier>): JSONB? {
        if (tiers.isEmpty()) return null
        val array = mapper.createArrayNode()
        tiers.forEach { tier ->
            array
                .addObject()
                .put(FROM, tier.from.toPlainString())
                .put(RATE, tier.rate.toPlainString())
        }
        return JSONB.valueOf(mapper.writeValueAsString(array))
    }

    /** The stored rate table, empty when there is none. */
    fun decodeTiers(stored: JSONB?): List<RateTier> =
        stored
            ?.let { mapper.readTree(it.data()) }
            ?.values()
            ?.map { RateTier(from = it.amount(FROM), rate = it.amount(RATE)) }
            .orEmpty()

    /** The charges, or null when there is none; one that is free is left out. */
    fun encodeCharges(charges: DepositCharges?): JSONB? {
        if (charges == null) return null
        val node = mapper.createObjectNode()
        charges.withdrawal?.let { node.put(WITHDRAWAL, it.toPlainString()) }
        charges.monthly?.let { node.put(MONTHLY, it.toPlainString()) }
        charges.belowMinimum?.let { node.put(BELOW_MINIMUM, it.toPlainString()) }
        return JSONB.valueOf(mapper.writeValueAsString(node))
    }

    /** The stored charges, or null. */
    fun decodeCharges(stored: JSONB?): DepositCharges? =
        stored?.let { mapper.readTree(it.data()) }?.let {
            DepositCharges(
                withdrawal = it.amountOrNull(WITHDRAWAL),
                monthly = it.amountOrNull(MONTHLY),
                belowMinimum = it.amountOrNull(BELOW_MINIMUM),
            )
        }

    private fun JsonNode.amount(name: String): BigDecimal =
        checkNotNull(amountOrNull(name)) { "A stored rate tier has no '$name'." }

    private fun JsonNode.amountOrNull(name: String): BigDecimal? =
        get(name)?.stringValue()?.toBigDecimal()
}
