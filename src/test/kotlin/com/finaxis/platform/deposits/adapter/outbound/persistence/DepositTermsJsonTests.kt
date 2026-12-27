package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.domain.DepositCharges
import com.finaxis.platform.deposits.domain.RateTier
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The rate table and the charges as they are stored: amounts as text, what is free left out. */
class DepositTermsJsonTests {
    @Test
    fun `a rate table is read back exactly`() {
        val tiers =
            listOf(
                RateTier(BigDecimal.ZERO, BigDecimal("3")),
                RateTier(BigDecimal("12345678901234567.89"), BigDecimal("4.123456")),
            )
        val stored = DepositTermsJson.encodeTiers(tiers)

        assertEquals(
            """[{"from":"0","rate":"3"},{"from":"12345678901234567.89","rate":"4.123456"}]""",
            stored?.data(),
        )
        assertEquals(tiers, DepositTermsJson.decodeTiers(stored))
        assertNull(DepositTermsJson.encodeTiers(emptyList()))
        assertEquals(emptyList(), DepositTermsJson.decodeTiers(null))
    }

    @Test
    fun `charges hold only what is charged`() {
        val charges = DepositCharges(monthly = BigDecimal("20"), belowMinimum = BigDecimal("1.5"))
        val stored = DepositTermsJson.encodeCharges(charges)

        assertEquals("""{"monthly":"20","below_minimum":"1.5"}""", stored?.data())
        assertEquals(charges, DepositTermsJson.decodeCharges(stored))
        assertNull(DepositTermsJson.encodeCharges(null))
        assertNull(DepositTermsJson.decodeCharges(null))
    }
}
