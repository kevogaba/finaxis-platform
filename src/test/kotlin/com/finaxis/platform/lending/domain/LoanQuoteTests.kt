package com.finaxis.platform.lending.domain

import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The charges of a loan and what it costs a year (#607, ADR 0069 N4, N8). */
class LoanQuoteTests {
    @Test
    fun `charges are held back, added to the principal or paid with each instalment`() {
        val quote =
            quote(
                TERMS.copy(
                    charges =
                        listOf(
                            charge("FEE", ChargeBasis.PERCENT, "2", ChargeTiming.DEDUCTED),
                            charge("COVER", ChargeBasis.PERCENT, "1", ChargeTiming.CAPITALISED),
                            charge("LEDGER", ChargeBasis.FLAT, "50", ChargeTiming.PERIODIC),
                            charge("EARLY", ChargeBasis.PERCENT, "5", ChargeTiming.AT_PAYOFF),
                        ),
                ),
            )
        assertAmounts("2000.00", quote.deducted, "1000.00", quote.capitalised)
        assertAmounts("101000.00", quote.principal, "98000.00", quote.received)
        assertEquals(quote.principal, quote.lines.sumOf { it.principalDue })
        assertAmounts("600.00", quote.totalFees, "50.00", quote.feesOf(quote.lines.first()))
        assertEquals(quote.totalPayable, quote.lines.sumOf(quote::totalOf))
        assertEquals(listOf("FEE", "COVER", "LEDGER"), quote.charges.map { it.charge.code })
    }

    @Test
    fun `a percent has a least and a most`() {
        fun held(
            minimum: String?,
            maximum: String?,
        ) = quote(
            TERMS.copy(
                charges =
                    listOf(
                        charge("FEE", ChargeBasis.PERCENT, "2", ChargeTiming.DEDUCTED).copy(
                            minimum = minimum?.toBigDecimal(),
                            maximum = maximum?.toBigDecimal(),
                        ),
                    ),
            ),
        ).deducted
        assertAmounts("2500.00", held("2500", null), "1500.00", held(null, "1500"))
        assertAmounts("2000.00", held("100", "3000"), "2000.00", held(null, null))
    }

    @Test
    fun `nothing is charged with an instalment that waits`() {
        val quote =
            quote(
                TERMS.copy(
                    repayment = TERMS.repayment.copy(principalGrace = 2, interestGrace = 1),
                    charges =
                        listOf(charge("LEDGER", ChargeBasis.FLAT, "50", ChargeTiming.PERIODIC)),
                ),
            )
        assertEquals(0, quote.totalOf(quote.lines.first()).signum())
        assertAmounts("550.00", quote.totalFees, "50.00", quote.feesOf(quote.lines[1]))
    }

    @Test
    fun `the yearly cost counts the interest, when it is paid and what was held back`() {
        val bullet =
            TERMS.copy(
                interest = TERMS.interest.copy(method = InterestMethod.BULLET),
                repayment =
                    TERMS.repayment.copy(frequency = RepaymentFrequency.QUARTERLY),
            )
        val free = TERMS.interest.copy(annualRate = BigDecimal.ZERO)
        val held = listOf(charge("FEE", ChargeBasis.PERCENT, "2", ChargeTiming.DEDUCTED))
        assertEquals("0.00", "${quote(TERMS.copy(interest = free)).effectiveRatePercent}")
        assertEquals("12.74", "${quote(TERMS).effectiveRatePercent}")
        assertEquals("17.14", "${quote(TERMS.copy(charges = held)).effectiveRatePercent}")
        assertEquals("12.55", "${quote(bullet, instalments = 4).effectiveRatePercent}")
        // 98,000 and 14,000 more after a year.
        val year =
            EffectiveRate.percentOf(
                BigDecimal(98_000),
                START,
                listOf(LoanPayment(START.plusDays(365), BigDecimal(112_000))),
            )
        assertEquals("14.29", "$year")
    }

    @Test
    fun `a loan the product does not have is refused, and so is one its charges eat up`() {
        fun field(
            amount: String,
            instalments: Int,
        ) = LoanQuotes.problemWith(TERMS, request(amount, instalments), KES)?.field
        assertNull(field("100", 12))
        listOf("99.99", "1000001", "100.001").forEach { assertEquals("amount", field(it, 12)) }
        listOf(0, 61).forEach { assertEquals("instalments", field("1000", it)) }
        val dear =
            TERMS.copy(
                charges = listOf(charge("FEE", ChargeBasis.FLAT, "100", ChargeTiming.DEDUCTED)),
            )
        assertNull(LoanQuotes.of(dear, request("100", 12), KES))
        assertNotNull(LoanQuotes.of(dear, request("101", 12), KES))
    }

    private fun quote(
        terms: LoanTerms,
        instalments: Int = 12,
    ): LoanQuote = assertNotNull(LoanQuotes.of(terms, request("100000", instalments), KES))

    private fun request(
        amount: String,
        instalments: Int,
    ) = QuoteRequest(BigDecimal(amount), instalments, START)

    private fun charge(
        code: String,
        basis: ChargeBasis,
        value: String,
        timing: ChargeTiming,
    ) = LoanCharge(
        code = code,
        name = code,
        basis = basis,
        value = BigDecimal(value),
        minimum = null,
        maximum = null,
        timing = timing,
        role = ChargeRole.FEES,
    )

    private fun assertAmounts(
        first: String,
        actualFirst: BigDecimal,
        second: String,
        actualSecond: BigDecimal,
    ) = assertEquals(listOf(first, second), listOf("$actualFirst", "$actualSecond"))

    internal companion object {
        private const val KES = "KES"
        private val START: LocalDate = LocalDate.of(2027, 1, 15)

        /** The terms of a plain loan: 12 % a year on what is left, repaid each month. */
        val TERMS =
            LoanTerms(
                effectiveFrom = START,
                amountMin = BigDecimal(100),
                amountMax = BigDecimal(1_000_000),
                interest =
                    InterestTerms(
                        InterestMethod.REDUCING_ANNUITY,
                        BigDecimal(12),
                        LateInterest.ACTUAL_BALANCE,
                        DayCount.THIRTY_360,
                    ),
                repayment = repayment(RepaymentFrequency.MONTHLY).copy(instalmentsMax = 60),
                appraisal = AppraisalTerms(emptyList(), listOf(ProductStage.APPRAISAL), null),
                security = emptyList(),
                charges = emptyList(),
                penalty = null,
                offer = OfferTerms(listOf(AcceptanceMethod.SIGNED_AGREEMENT), 30),
                topUpAllowed = false,
                tranchesAllowed = false,
                authorityApprovalReference = null,
                mappingSetId = uuidV7(),
                approvalPolicyId = uuidV7(),
            )
    }
}
