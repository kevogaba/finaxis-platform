package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.DayCount
import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.InterestTerms
import com.finaxis.platform.lending.domain.LateInterest
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanComponent
import com.finaxis.platform.lending.domain.LoanOffer
import com.finaxis.platform.lending.domain.OfferedAmounts
import com.finaxis.platform.lending.domain.OfferedCharge
import com.finaxis.platform.lending.domain.OfferedInstalment
import com.finaxis.platform.lending.domain.OfferedTerms
import com.finaxis.platform.lending.domain.PenaltyBase
import com.finaxis.platform.lending.domain.PenaltyRule
import com.finaxis.platform.lending.domain.PrepaymentMode
import com.finaxis.platform.lending.domain.RepaymentFrequency
import com.finaxis.platform.lending.domain.SecurityKind
import com.finaxis.platform.lending.domain.SecurityRequirement
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** An offer as it is stored (#608, ADR 0069 N4): the same offer, the same digest, for good. */
class LoanOfferJsonTests {
    @Test
    fun `an offer comes back as it was made, however the database writes it`() {
        val made = JsonLoanOfferCodec().seal(OFFER, DAY)
        val content = checkNotNull(made.content)
        assertEquals(LoanOfferJson.digestOf(content), made.digest)
        assertEquals(OFFER, LoanOfferJson.open(content, made.digest))
        // A database that keeps the tree changes the blanks and the order of the names.
        val tree = lendingJson.readTree(content)
        val turned = lendingJson.createObjectNode()
        tree.properties().reversed().forEach { (name, value) -> turned.set(name, value) }
        val text = lendingJson.writerWithDefaultPrettyPrinter().writeValueAsString(turned)
        assertEquals(OFFER, LoanOfferJson.open(text, made.digest))
    }

    @Test
    fun `an offer that somebody changed is not read`() {
        val made = JsonLoanOfferCodec().seal(OFFER, DAY)
        val changed = checkNotNull(made.content).replace("90000.00", "90000.01")
        assertFailsWith<IllegalStateException> { LoanOfferJson.open(changed, made.digest) }
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2027, 1, 15)
        val CHARGE =
            LoanCharge(
                code = "EARLY",
                name = "Early clearance",
                basis = ChargeBasis.PERCENT,
                value = BigDecimal("5"),
                minimum = BigDecimal("100.00"),
                maximum = null,
                timing = ChargeTiming.AT_PAYOFF,
                role = ChargeRole.FEES,
            )
        val OFFER =
            LoanOffer(
                offeredOn = DAY,
                currencyCode = "KES",
                amounts =
                    OfferedAmounts(
                        approved = BigDecimal("90000.00"),
                        deducted = BigDecimal("900.00"),
                        capitalised = BigDecimal("0.00"),
                        netPayout = BigDecimal("89100.00"),
                        principal = BigDecimal("90000.00"),
                        totalInterest = BigDecimal("900.00"),
                        totalPayable = BigDecimal("90900.00"),
                        effectiveRatePercent = BigDecimal("26.83"),
                    ),
                terms =
                    OfferedTerms(
                        interest =
                            InterestTerms(
                                InterestMethod.FLAT,
                                BigDecimal("12"),
                                LateInterest.AS_SCHEDULED,
                                DayCount.THIRTY_360,
                            ),
                        frequency = RepaymentFrequency.MONTHLY,
                        allocationOrder = LoanComponent.entries,
                        prepaymentMode = PrepaymentMode.REDUCE_TERM,
                        security =
                            listOf(SecurityRequirement(SecurityKind.DEPOSITS, BigDecimal("50"))),
                        penalty =
                            PenaltyRule(
                                basis = ChargeBasis.PERCENT,
                                value = BigDecimal("2"),
                                base = PenaltyBase.entries.first(),
                                graceDays = 3,
                                monthly = true,
                                maximum = null,
                            ),
                        payoffCharges = listOf(CHARGE),
                    ),
                charges =
                    listOf(
                        OfferedCharge(
                            "FEE",
                            "Processing fee",
                            ChargeTiming.DEDUCTED,
                            ChargeRole.FEES,
                            BigDecimal("900.00"),
                        ),
                    ),
                schedule =
                    listOf(
                        OfferedInstalment(
                            number = 1,
                            dueOn = DAY.plusMonths(1),
                            principal = BigDecimal("90000.00"),
                            interest = BigDecimal("900.00"),
                            charges = BigDecimal("0.00"),
                            principalAfter = BigDecimal("0.00"),
                        ),
                    ),
            )
    }
}
