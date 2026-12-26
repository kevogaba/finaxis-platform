package com.finaxis.platform.shares.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Currency

/** Divides a dead member's shares among their nominees (ADR 0064 S1). */
object NomineeParts {
    private val WHOLE = BigDecimal(100)

    /**
     * The part of [total] for each of [percents], in their order, at [currencyCode]'s minor unit.
     * Each is rounded down. When the percentages make up the whole, what the rounding left goes to
     * the largest part, the first of equals, so that the parts make up [total]; otherwise it stays
     * undivided with the percentage nobody was named for.
     */
    fun of(
        total: BigDecimal,
        percents: List<BigDecimal>,
        currencyCode: String,
    ): List<BigDecimal> {
        val digits = Currency.getInstance(currencyCode).defaultFractionDigits
        val parts = percents.map { (total * it).divide(WHOLE, digits, RoundingMode.DOWN) }
        if (percents.sumOf { it }.compareTo(WHOLE) != 0) return parts
        val largest = percents.indexOf(percents.max())
        val left = total - parts.sumOf { it }
        return parts.mapIndexed { index, part -> if (index == largest) part + left else part }
    }
}
