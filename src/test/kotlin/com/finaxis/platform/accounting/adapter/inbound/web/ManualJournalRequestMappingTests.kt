package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.ManualJournalLineRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toLines
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.id.uuidV7
import jakarta.validation.Validation
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

class ManualJournalRequestMappingTests {
    @Test
    fun `lines are numbered from one by position and keep their amount exactly`() {
        val account = uuidV7()
        val lines =
            listOf(
                ManualJournalLineRequest(PostingSide.DEBIT, account, "1000.10", "KES", "n"),
                ManualJournalLineRequest(PostingSide.CREDIT, account, "1000.100000", "KES"),
            ).toLines()

        assertEquals(listOf(1, 2), lines.map { it.lineNumber })
        assertEquals(BigDecimal("1000.10"), lines[0].amount)
        assertEquals(BigDecimal("1000.100000"), lines[1].amount, "the scale is the caller's")
        assertEquals(PostingSide.CREDIT, lines[1].side)
        assertEquals("n", lines[0].narrative)
    }

    @Test
    fun `an amount prints as the plain decimal, never in exponent form or rounded`() {
        fun printed(amount: String) =
            ManualJournalLine(1, uuidV7(), PostingSide.DEBIT, BigDecimal(amount), "KES", null)
                .shown()
                .amount

        assertEquals("1000", printed("1E+3"))
        assertEquals("0.000001", printed("1E-6"))
        assertEquals("1000.100000", printed("1000.100000"))
    }

    @Test
    fun `a declared conversion is carried unrescaled and prints plain, or is absent`() {
        val account = uuidV7()
        val lines =
            listOf(
                ManualJournalLineRequest(
                    PostingSide.DEBIT,
                    account,
                    "100.00",
                    "USD",
                    functionalPerUnitRate = "129.50",
                    functionalAmount = "12950.00",
                ),
                ManualJournalLineRequest(PostingSide.CREDIT, account, "100.00", "USD"),
            ).toLines()

        assertEquals("129.50", lines[0].functionalPerUnitRate?.toPlainString())
        assertEquals("12950.00", lines[0].functionalAmount?.toPlainString())
        assertEquals(null, lines[1].functionalPerUnitRate)
        assertEquals(null, lines[1].functionalAmount)

        val response =
            lines[0]
                .copy(
                    functionalPerUnitRate = BigDecimal("1.295E+2"),
                    functionalAmount = BigDecimal("1.295E+4"),
                ).shown()
        assertEquals("129.5", response.functionalPerUnitRate)
        assertEquals("12950", response.functionalAmount)
        assertEquals(null, lines[1].shown().functionalPerUnitRate)
    }

    @Test
    fun `a line's rate is read as the domain reads it, leading and trailing zeros aside`() {
        val validator = Validation.buildDefaultValidatorFactory().validator

        fun violations(rate: String) =
            validator
                .validate(
                    ManualJournalLineRequest(
                        PostingSide.DEBIT,
                        uuidV7(),
                        "1.00",
                        "USD",
                        functionalPerUnitRate = rate,
                        functionalAmount = "129.50",
                    ),
                ).size
        listOf("129.5", "129.500000000000", "0001.5", "1.50000000000").forEach {
            assertEquals(0, violations(it), "$it is a rate the domain accepts")
        }
        listOf("0", "1.12345678901", "12345678901", "1e3").forEach {
            assertEquals(1, violations(it), "$it is refused")
        }
    }

    /** The line as the API shows it, with a name for its account. */
    private fun ManualJournalLine.shown() =
        toResponse(mapOf(accountId to GlAccountName("1000", "Cash")))
}
