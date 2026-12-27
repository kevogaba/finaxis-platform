package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.PayoutChannel
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What may be kept as the account a member is paid on (#572). */
class PayoutBeneficiaryRulesTests {
    private val bank = PayoutBeneficiary("Asha Wanjiru", "0011 2233-44", "01", "002")
    private val phone = PayoutBeneficiary("Asha Wanjiru", "+254712345678")

    @Test
    fun `a bank account needs its bank and a phone number has none`() {
        assertNull(problem(PayoutChannel.BANK, bank))
        assertNull(problem(PayoutChannel.BANK, bank.copy(branchCode = null)))
        assertNotNull(problem(PayoutChannel.BANK, bank.copy(bankCode = null)))
        assertNotNull(problem(PayoutChannel.BANK, bank.copy(branchCode = "=1")))
        assertNotNull(problem(PayoutChannel.BANK, bank.copy(account = "123")))

        assertNull(problem(PayoutChannel.MOBILE_MONEY, phone))
        assertNotNull(problem(PayoutChannel.MOBILE_MONEY, phone.copy(bankCode = "01")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["0712345678", "254712345678", "+2547", "+254 712 345 678", "+0712345"])
    fun `a phone number is a whole number as E 164`(number: String) {
        assertNotNull(problem(PayoutChannel.MOBILE_MONEY, phone.copy(account = number)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " Asha", "=HYPERLINK", "+Asha", "-Asha", "@Asha", "Asha\nNjeri"])
    fun `a name starts with a letter and has no line break`(name: String) {
        assertNotNull(problem(PayoutChannel.BANK, bank.copy(holderName = name)))
    }

    @Test
    fun `nothing is kept for cash or a cheque`() {
        assertNotNull(problem(PayoutChannel.CASH, bank))
        assertNotNull(problem(PayoutChannel.CHEQUE, bank))
    }

    @Test
    fun `its text form and its mask give nobody away`() {
        assertFalse("Asha" in bank.toString() || "0011" in bank.toString())
        assertEquals("*********5678", phone.masked())
    }

    @Test
    fun `a payout number has at least eight digits`() {
        assertEquals("P00000042", PayoutNumbers.of(42))
        assertEquals("P123456789", PayoutNumbers.of(123_456_789))
    }

    private fun problem(
        channel: PayoutChannel,
        beneficiary: PayoutBeneficiary,
    ) = PayoutBeneficiaryRules.problem(channel, beneficiary)
}
