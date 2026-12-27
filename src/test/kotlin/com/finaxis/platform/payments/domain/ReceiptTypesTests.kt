package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.ObligationType
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** How receipts are numbered, how two references are compared, and what a part paid (#573). */
class ReceiptTypesTests {
    @Test
    fun `a number has at least eight digits and grows past them`() {
        assertEquals("R00000001", ReceiptNumbers.of(1))
        assertEquals("R123456789", ReceiptNumbers.of(123_456_789))
    }

    @Test
    fun `two spellings of a reference are one`() {
        assertEquals("RKT6 XPL2", PaymentReferences.normalised(" rkt6\u00A0 xpl2\t"))
        assertNull(PaymentReferences.normalised(" \u00A0 "))
        assertEquals(100, PaymentReferences.normalised("9".repeat(100))?.length)
        assertNull(PaymentReferences.normalised("9".repeat(101)))
    }

    @Test
    fun `every obligation has its part, and held money has no obligation`() {
        ObligationType.entries.forEach {
            assertEquals(it, ReceiptPartType.of(it).obligation())
        }
        assertNull(ReceiptPartType.HELD.obligation())
        assertEquals(ObligationType.entries.size + 1, ReceiptPartType.entries.size)
    }

    @Test
    fun `an account that clears cheques receives nothing by itself`() {
        assertEquals(ReceiptChannel.BANK, SettlementAccountKind.BANK.receiptChannel())
        assertEquals(
            ReceiptChannel.MOBILE_MONEY,
            SettlementAccountKind.MOBILE_MONEY_FLOAT.receiptChannel(),
        )
        assertNull(SettlementAccountKind.CHEQUE_CLEARING.receiptChannel())
    }
}
