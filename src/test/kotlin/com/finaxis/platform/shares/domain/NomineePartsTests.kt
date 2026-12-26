package com.finaxis.platform.shares.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/** How a dead member's shares divide among their nominees (#561). */
class NomineePartsTests {
    @Test
    fun `parts are rounded down and the largest takes what is left`() {
        assertEquals(listOf("333.33", "333.33", "333.44"), divide("1000.10", "33.33 33.33 33.34"))
        assertEquals(listOf("0.01", "0.00"), divide("0.01", "50 50"))
        assertEquals(listOf("1500.00"), divide("1500", "100"))
        assertEquals(listOf("501", "500"), divide("1001", "50.00 50.00", "UGX"))
    }

    @Test
    fun `what nobody is named for stays undivided`() {
        assertEquals(listOf("600.00", "300.00"), divide("1000", "60 30"))
        assertEquals(emptyList(), divide("1000", ""))
    }

    private fun divide(
        total: String,
        percents: String,
        currency: String = "KES",
    ): List<String> =
        NomineeParts
            .of(
                BigDecimal(total),
                percents.split(" ").filter { it.isNotEmpty() }.map(::BigDecimal),
                currency,
            ).map { it.toPlainString() }
}
