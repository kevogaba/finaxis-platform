package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.FinancialFactRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleLegRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.PostingRuleSelectorRequest
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toFacts
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toLegs
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toSelector
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.id.uuidV7
import jakarta.validation.Validation
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PostingRuleRequestMappingTests {
    @Test
    fun `legs are numbered from one by position and default to the whole fact`() {
        val account = uuidV7()
        val legs =
            listOf(
                PostingRuleLegRequest(PostingSide.DEBIT, account, "PRINCIPAL"),
                PostingRuleLegRequest(
                    PostingSide.CREDIT,
                    account,
                    "PRINCIPAL",
                    "0.000001",
                    isResidual = true,
                    narrative = "n",
                ),
            ).toLegs()

        assertEquals(listOf(1, 2), legs.map { it.legNumber })
        assertEquals(BigDecimal(100), legs[0].amountPercentage)
        assertEquals(BigDecimal("0.000001"), legs[1].amountPercentage)
        assertEquals(AccountResolution.FIXED_ACCOUNT, legs[0].accountResolution)
        assertEquals(true, legs[1].isResidual)
        assertEquals("n", legs[1].narrative)
    }

    @Test
    fun `the percentage bounds are zero exclusive and one hundred inclusive`() {
        fun leg(percentage: String) =
            listOf(PostingRuleLegRequest(PostingSide.DEBIT, uuidV7(), "P", percentage))

        assertEquals(BigDecimal("100.000000"), leg("100.000000").toLegs().single().amountPercentage)
        listOf("0", "0.000000", "100.000001", "999").forEach {
            val failure = assertFailsWith<InvalidRequestException> { leg(it).toLegs() }
            assertEquals("validation_failed", failure.code)
        }
    }

    @Test
    fun `a fact keeps its amount exactly and absent facts are none`() {
        val facts =
            listOf(FinancialFactRequest("PRINCIPAL", "1000.10", "KES", "ACC-1")).toFacts()

        assertEquals(1, facts.size)
        assertEquals(MonetaryAmount(BigDecimal("1000.10"), "KES"), facts.single().amount)
        assertEquals("ACC-1", facts.single().positionReference)
        assertEquals(emptyList(), null.toFacts())
    }

    @Test
    fun `a declared rate is carried unrescaled and a leg prints its conversion plainly`() {
        val fact =
            listOf(
                FinancialFactRequest("P", "100.00", "USD", functionalPerUnitRate = "129.50"),
            ).toFacts().single()
        assertEquals(0, BigDecimal("129.5").compareTo(fact.functionalPerUnitRate))
        assertEquals("129.50", fact.functionalPerUnitRate?.toPlainString())
        assertEquals(
            null,
            listOf(FinancialFactRequest("P", "1", "KES")).toFacts().single().functionalPerUnitRate,
        )

        val response =
            PostingLeg(
                uuidV7(),
                PostingSide.DEBIT,
                MonetaryAmount(BigDecimal("100.00"), "USD"),
                functionalPerUnitRate = BigDecimal("1.2E+2"),
                functionalAmount = BigDecimal("1.2E+4"),
            ).toResponse()
        assertEquals("120", response.functionalPerUnitRate)
        assertEquals("12000", response.functionalAmount)
        val par = PostingLeg(uuidV7(), PostingSide.DEBIT, MonetaryAmount(BigDecimal.ONE, "KES"))
        assertEquals(null, par.toResponse().functionalAmount)
    }

    @Test
    fun `a selector keeps its optional dimensions and a leg amount prints as a plain string`() {
        assertEquals(
            PostingRuleSelector("E", "A:B", "KES"),
            PostingRuleSelectorRequest("E", "A:B", "KES").toSelector(),
        )
        val response =
            PostingLeg(uuidV7(), PostingSide.DEBIT, MonetaryAmount(BigDecimal("1E+3"), "KES"))
                .toResponse()

        assertEquals("1000", response.amount)
        assertEquals("KES", response.currencyCode)
    }

    @Test
    fun `a declared rate is read as the domain reads it, leading and trailing zeros aside`() {
        val validator = Validation.buildDefaultValidatorFactory().validator

        fun violations(rate: String) =
            validator.validate(FinancialFactRequest("P", "1", "USD", null, rate)).size
        val accepted = listOf("129.5", "129.500000000000", "0001.5", "1.50000000000", "1")
        accepted.forEach { assertEquals(0, violations(it), "$it is a rate the domain accepts") }
        listOf("0", "0.000", "1.12345678901", "12345678901", "1e3", "-1").forEach {
            assertEquals(1, violations(it), "$it is refused")
        }
        assertEquals(
            0,
            BigDecimal("129.5").compareTo(
                listOf(FinancialFactRequest("P", "1", "USD", null, "129.500000000000"))
                    .toFacts()
                    .single()
                    .functionalPerUnitRate,
            ),
        )
    }
}
