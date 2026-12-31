package com.finaxis.platform.deposits.domain

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.domain.AccountRole
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/** What each family allows its products (ADR 0068 D3, N1, N2, N7). */
class FamilyPolicyTests {
    @Test
    fun `each family has its own types, control account and permissions`() {
        DepositFamily.entries.forEach { assertEquals(it, FamilyPolicy.of(it).family) }
        assertSame(BosaPolicy, FamilyPolicy.of(DepositFamily.BOSA))
        assertEquals(
            DepositProductType.entries.toSet(),
            BosaPolicy.productTypes + SavingsPolicy.productTypes,
        )
        assertEquals(emptySet(), BosaPolicy.productTypes intersect SavingsPolicy.productTypes)
        assertEquals(AccountRole.MEMBER_DEPOSITS, BosaPolicy.controlRole)
        assertEquals(ControlSubledgerKind.MEMBER_DEPOSITS, BosaPolicy.controlKind)
        assertEquals(AccountRole.SAVINGS_DEPOSITS, SavingsPolicy.controlRole)
        assertEquals(ControlSubledgerKind.SAVINGS_DEPOSITS, SavingsPolicy.controlKind)
    }

    @Test
    fun `a family's events move its own control account and never only the other's`() {
        val bosa = BosaPolicy.events(DepositProductType.MEMBER_DEPOSIT, bosa())
        val savings =
            SavingsPolicy.events(
                DepositProductType.ORDINARY,
                ordinary().copy(charges = DepositCharges(monthly = BigDecimal.ONE)),
            ) + SavingsPolicy.events(DepositProductType.FIXED, fixed())

        assertEquals(DepositPostingEvent.entries - DECIDED_LATER, (bosa + savings).sorted())
        assertEquals(
            setOf(DepositPostingEvent.REFUND_RETURNED, DepositPostingEvent.REFUND_PAYOUT),
            bosa intersect savings,
        )
        bosa.forEach { assertEquals(false, AccountRole.SAVINGS_DEPOSITS in it.roles(), it.name) }
        savings.filter { AccountRole.MEMBER_DEPOSITS in it.roles() }.forEach {
            assertContains(it.debits, AccountRole.SAVINGS_DEPOSITS, it.name)
        }
    }

    @Test
    fun `a refund and an offset take the money from the family's own control account`() {
        FamilyPolicy.all.forEach { policy ->
            val taking = policy.offsetEvents.values + policy.refundEvent

            assertEquals(OffsetPart.entries.toSet(), policy.offsetEvents.keys)
            taking.forEach { assertEquals(setOf(policy.controlRole), it.debits, it.name) }
        }
    }

    @Test
    fun `a product needs only the events its terms can post`() {
        val plain = ordinary().copy(interestPayment = InterestPayment.NONE)
        val events = SavingsPolicy.events(DepositProductType.ORDINARY, plain)
        listOf(
            DepositPostingEvent.SAVINGS_INTEREST_FORFEITED,
            DepositPostingEvent.SAVINGS_CHARGE,
        ).forEach { assertEquals(false, it in events, it.name) }
        // Interest earned before the terms stopped paying any is still to be paid.
        listOf(
            DepositPostingEvent.SAVINGS_INTEREST_ACCRUED,
            DepositPostingEvent.SAVINGS_INTEREST_PAID,
            DepositPostingEvent.SAVINGS_INTEREST_TAX,
        ).forEach { assertContains(events, it) }
        val term = SavingsPolicy.events(DepositProductType.FIXED, fixed())
        assertEquals(false, DepositPostingEvent.SAVINGS_TO_BOSA in term)
    }

    @Test
    fun `member deposits state no rate, withdrawal, charge, dormancy or term`() {
        assertNull(problem(DepositProductType.MEMBER_DEPOSIT, bosa()))
        listOf(
            bosa().copy(interestPayment = InterestPayment.MONTHLY),
            bosa().copy(rateTiers = TIERS, tierMethod = TierMethod.WHOLE),
            bosa().copy(tierMethod = TierMethod.WHOLE),
            bosa().copy(minimumBalance = BigDecimal.ONE),
            bosa().copy(withdrawalLimitCount = 1),
            bosa().copy(withdrawalsFrom = 1),
            bosa().copy(withdrawalsTo = 1),
            bosa().copy(charges = DepositCharges(monthly = BigDecimal.ONE)),
            bosa().copy(dormancyMonths = 12),
            bosa().copy(termMonthsMin = 1, termMonthsMax = 2),
            bosa().copy(callNoticeDays = 7),
            bosa().copy(earlyInterestPercent = BigDecimal.TEN),
            bosa().copy(minimumInterestBalance = BigDecimal("0.001")),
        ).forEach { assertNotNull(problem(DepositProductType.MEMBER_DEPOSIT, it), "$it") }
    }

    @Test
    fun `savings state a rate table that starts at zero and rises`() {
        val type = DepositProductType.ORDINARY
        assertNull(problem(type, ordinary()))
        assertNull(problem(type, withTiers(tier("0", "0"), tier("1000.50", "100"))))
        assertNull(
            problem(
                type,
                ordinary().copy(
                    interestPayment = InterestPayment.NONE,
                    rateTiers = emptyList(),
                    tierMethod = null,
                ),
            ),
        )
        listOf(
            withTiers(),
            withTiers(tier("1", "2")),
            withTiers(tier("0", "2"), tier("0", "3")),
            withTiers(tier("0", "2"), tier("20", "3"), tier("10", "4")),
            withTiers(tier("0", "100.01")),
            withTiers(tier("0", "-1")),
            withTiers(tier("0", "1.0000001")),
            withTiers(tier("0", "1"), tier("0.001", "2")),
            withTiers(*(0..20).map { tier("$it", "1") }.toTypedArray()),
            ordinary().copy(tierMethod = null),
            ordinary().copy(interestPayment = InterestPayment.NONE),
        ).forEach { assertNotNull(problem(type, it), "$it") }
    }

    @Test
    fun `savings state dormancy, and only a holiday product states its months`() {
        val type = DepositProductType.ORDINARY
        listOf(
            ordinary().copy(dormancyMonths = null),
            ordinary().copy(dormancyMonths = 0),
            ordinary().copy(dormancyMonths = 121),
            ordinary().copy(withdrawalLimitCount = 0),
            ordinary().copy(withdrawalsFrom = 11, withdrawalsTo = 12),
            ordinary().copy(interestPayment = InterestPayment.AT_MATURITY),
            ordinary().copy(earlyInterestPercent = BigDecimal.TEN),
            ordinary().copy(charges = DepositCharges()),
            ordinary().copy(charges = DepositCharges(monthly = BigDecimal.ZERO)),
            ordinary().copy(charges = DepositCharges(monthly = BigDecimal("-1"))),
        ).forEach { assertNotNull(problem(type, it), "$it") }

        val holiday = DepositProductType.HOLIDAY
        assertNull(problem(holiday, ordinary()))
        assertNull(problem(holiday, ordinary().copy(withdrawalsFrom = 11, withdrawalsTo = 1)))
        listOf(
            ordinary().copy(withdrawalsFrom = 11),
            ordinary().copy(withdrawalsFrom = 0, withdrawalsTo = 1),
            ordinary().copy(withdrawalsFrom = 1, withdrawalsTo = 13),
        ).forEach { assertNotNull(problem(holiday, it), "$it") }
    }

    @Test
    fun `a fixed deposit states its lengths and a call deposit its notice`() {
        val call = fixed().copy(termMonthsMin = null, termMonthsMax = null, callNoticeDays = 7)
        assertNull(problem(DepositProductType.FIXED, fixed()))
        assertNull(problem(DepositProductType.CALL, call))
        listOf(
            call,
            fixed().copy(callNoticeDays = 7),
            fixed().copy(termMonthsMin = null),
            fixed().copy(termMonthsMax = null),
            fixed().copy(termMonthsMin = 0),
            fixed().copy(termMonthsMin = 13),
            fixed().copy(termMonthsMax = 121),
            fixed().copy(interestPayment = InterestPayment.MONTHLY),
            fixed().copy(minimumBalance = BigDecimal.ONE),
            fixed().copy(dormancyMonths = 12),
            fixed().copy(earlyInterestPercent = null),
            fixed().copy(earlyInterestPercent = BigDecimal("100.01")),
            fixed().copy(earlyInterestPercent = BigDecimal("1.001")),
        ).forEach { assertNotNull(problem(DepositProductType.FIXED, it), "$it") }
        listOf(
            fixed(),
            call.copy(callNoticeDays = 0),
            call.copy(callNoticeDays = 366),
            call.copy(callNoticeDays = null),
        ).forEach { assertNotNull(problem(DepositProductType.CALL, it), "$it") }
    }

    private fun problem(
        type: DepositProductType,
        terms: DepositTerms,
    ): String? =
        listOf(BosaPolicy, SavingsPolicy)
            .single { type in it.productTypes }
            .problemWith(type, terms, "KES")

    private fun DepositPostingEvent.roles() = debits + credits

    private fun withTiers(vararg tiers: RateTier) = ordinary().copy(rateTiers = tiers.toList())

    private fun bosa() =
        DepositTerms(
            effectiveFrom = LocalDate.of(2027, 1, 1),
            dayCount = DayCount.ACTUAL_365,
            interestPayment = InterestPayment.YEARLY,
            mappingSetId = UUID(0, 1),
        )

    private fun ordinary() =
        bosa().copy(
            interestPayment = InterestPayment.MONTHLY,
            rateTiers = TIERS,
            tierMethod = TierMethod.SLICE,
            dormancyMonths = 12,
        )

    private fun fixed() =
        bosa().copy(
            interestPayment = InterestPayment.AT_MATURITY,
            rateTiers = TIERS,
            tierMethod = TierMethod.WHOLE,
            termMonthsMin = 3,
            termMonthsMax = 12,
            earlyInterestPercent = BigDecimal("50"),
        )

    private companion object {
        /** What is posted by a decision of its own, which checks these when it is made. */
        val DECIDED_LATER =
            setOf(
                DepositPostingEvent.BOSA_INTEREST_ACCRUED,
                DepositPostingEvent.BOSA_INTEREST_APPROPRIATED,
                DepositPostingEvent.BOSA_INTEREST_PAID,
                DepositPostingEvent.BOSA_INTEREST_TO_SAVINGS,
                DepositPostingEvent.BOSA_INTEREST_PAYOUT,
                DepositPostingEvent.BOSA_INTEREST_TAX,
                DepositPostingEvent.DIVIDEND_TO_SAVINGS,
                DepositPostingEvent.LOAN_TO_SAVINGS,
                DepositPostingEvent.UNCLAIMED_REMITTED,
                DepositPostingEvent.UNCLAIMED_TO_RESERVE,
                DepositPostingEvent.UNCLAIMED_RESTORED,
            )

        fun tier(
            from: String,
            rate: String,
        ) = RateTier(BigDecimal(from), BigDecimal(rate))

        val TIERS = listOf(tier("0", "2.5"), tier("10000", "4"))
    }
}
