package com.finaxis.platform.payments.domain

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a society's own account number may be, and how much of it a mask shows (#568). */
class SettlementAccountNumbersTests {
    @Test
    fun `a number is 4 to 34 letters and digits with separators only between them`() {
        listOf("0110", "0110 9988 4821", "AB12/34-56", "9".repeat(34)).forEach {
            assertTrue(SettlementAccountNumbers.isValid(it), it)
        }
        listOf("", "011", "9".repeat(35), " 0110", "0110 ", "-0110", "01_10", "01\n10").forEach {
            assertFalse(SettlementAccountNumbers.isValid(it), it)
        }
    }

    @Test
    fun `a mask shows the last four characters, and never more than half`() {
        assertEquals("******4821", SettlementAccountNumbers.mask("0110994821"))
        assertEquals("****4821", SettlementAccountNumbers.mask("01104821"))
        assertEquals("***10", SettlementAccountNumbers.mask("01110"))
        assertEquals("**10", SettlementAccountNumbers.mask("0110"))
    }
}
