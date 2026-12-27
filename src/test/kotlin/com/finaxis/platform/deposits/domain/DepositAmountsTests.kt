package com.finaxis.platform.deposits.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/** What an amount of deposits may be: not negative, and exact in the currency and the column. */
class DepositAmountsTests {
    @Test
    fun `an amount fits its currency's minor unit and the column`() {
        mapOf(
            "0" to true,
            "0.01" to true,
            "1.500" to true,
            "99999999999999999.99" to true,
            "-0.01" to false,
            "1.001" to false,
            "100000000000000000" to false,
        ).forEach { (amount, fits) ->
            assertEquals(fits, DepositAmounts.fits(BigDecimal(amount), "KES"), amount)
        }
        assertEquals(false, DepositAmounts.fits(BigDecimal("0.5"), "JPY"))
    }

    @Test
    fun `an amount is shown at the minor unit`() {
        assertEquals(BigDecimal("500.00"), DepositAmounts.atMinorUnit(BigDecimal("500"), "KES"))
    }
}
