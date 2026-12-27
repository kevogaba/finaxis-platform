package com.finaxis.platform.payments.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** How the numbers of cheques are kept and compared (#580). */
class ChequeNumbersTests {
    @Test
    fun `a number is kept in capitals and without spaces`() {
        assertEquals("000AB12", ChequeNumbers.normalised(" 000 ab 12 "))
        listOf("", " ", "12-3", "1".repeat(21), "é1").forEach {
            assertNull(ChequeNumbers.normalised(it), it)
        }
    }

    @Test
    fun `leading zeros do not tell two numbers apart`() {
        assertEquals("120", ChequeNumbers.significant("000120"))
        assertEquals("120", ChequeNumbers.significant("120"))
        assertNull(ChequeNumbers.significant("000"))
        assertNull(ChequeNumbers.significant("FT/1"))
    }
}
