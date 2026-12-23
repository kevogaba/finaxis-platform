package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR 0054 decisions 3, 4 and 6 in [DeclaredRatePolicy]: the band (edges inclusive, both
 * directions, exact in `BigDecimal`), an inverted rate, the missing and stale reference, the
 * override's precedence, the exemption by entry type and the refusals' wording. A KES tenant, with
 * `1 USD = 129.5 KES`.
 */
class DeclaredRatePolicyTests {
    private val day = LocalDate.of(2026, 12, 15)

    @Test
    fun `a tenant with no default tolerance is not enforcing, whatever it declares`() {
        val snapshot = ExchangeRateCheckSnapshot.NOT_ENFORCING

        assertEquals(RateCheckOutcome.NOT_ENFORCED, check("USD", "9999", snapshot))
        assertEquals(RateCheckOutcome.NOT_ENFORCED, check("USD", "0.0001", snapshot))
    }

    @Test
    fun `a rate equal to the reference is within`() {
        assertEquals(RateCheckOutcome.WITHIN, check("USD", "129.5", enforcing(bps = 100)))
    }

    @Test
    fun `the band edge is within in both directions and one step past it is outside`() {
        // 1% of 129.5 is 1.295: the band is [128.205, 130.795].
        val snapshot = enforcing(bps = 100)

        assertEquals(RateCheckOutcome.WITHIN, check("USD", "130.795", snapshot))
        assertEquals(RateCheckOutcome.WITHIN, check("USD", "128.205", snapshot))
        assertEquals(RateCheckOutcome.OUTSIDE, check("USD", "130.7950000001", snapshot))
        assertEquals(RateCheckOutcome.OUTSIDE, check("USD", "128.2049999999", snapshot))
    }

    @Test
    fun `a rate above and a rate below the band are outside`() {
        val snapshot = enforcing(bps = 50)

        assertEquals(RateCheckOutcome.OUTSIDE, check("USD", "140", snapshot))
        assertEquals(RateCheckOutcome.OUTSIDE, check("USD", "120", snapshot))
    }

    @Test
    fun `a zero band admits only the reference itself`() {
        val snapshot = enforcing(bps = 0)

        assertEquals(RateCheckOutcome.WITHIN, check("USD", "129.5000000000", snapshot))
        assertEquals(RateCheckOutcome.OUTSIDE, check("USD", "129.5000000001", snapshot))
    }

    @Test
    fun `an inverted rate is caught`() {
        // 1 / 129.5 is what a caller who swapped the currencies would declare.
        val inverted = BigDecimal.ONE.divide(BigDecimal("129.5"), 10, RoundingMode.HALF_EVEN)

        assertEquals(
            RateCheckOutcome.OUTSIDE,
            DeclaredRatePolicy.checkDeclaredRate("USD", inverted, day, enforcing(bps = 5000)),
        )
    }

    @Test
    fun `a typo of a factor of ten is caught`() {
        assertEquals(RateCheckOutcome.OUTSIDE, check("USD", "1295", enforcing(bps = 1000)))
        assertEquals(RateCheckOutcome.OUTSIDE, check("USD", "12.95", enforcing(bps = 1000)))
    }

    @Test
    fun `a currency with no reference is missing`() {
        assertEquals(RateCheckOutcome.MISSING, check("EUR", "140", enforcing(bps = 100)))
    }

    @Test
    fun `a reference on the posting date and one at the age bound are usable, older is missing`() {
        val snapshot = enforcing(bps = 100, maxAge = 3, referenceDate = day.minusDays(3))

        assertEquals(RateCheckOutcome.WITHIN, check("USD", "129.5", snapshot))
        assertEquals(
            RateCheckOutcome.MISSING,
            check("USD", "129.5", enforcing(100, maxAge = 3, referenceDate = day.minusDays(4))),
        )
    }

    @Test
    fun `with a zero age bound only a reference dated the posting date counts`() {
        assertEquals(
            RateCheckOutcome.WITHIN,
            check("USD", "129.5", enforcing(bps = 100, maxAge = 0, referenceDate = day)),
        )
        assertEquals(
            RateCheckOutcome.MISSING,
            check("USD", "129.5", enforcing(100, maxAge = 0, referenceDate = day.minusDays(1))),
        )
    }

    @Test
    fun `a reference dated after the posting date is never used`() {
        val snapshot = enforcing(bps = 100, maxAge = 31, referenceDate = day.plusDays(1))

        assertEquals(RateCheckOutcome.MISSING, check("USD", "129.5", snapshot))
    }

    @Test
    fun `a currency's override replaces the default band and the default age bound`() {
        val snapshot =
            ExchangeRateCheckSnapshot(
                defaultTolerance = RateTolerance(toleranceBps = 100, maxRateAgeDays = 0),
                currencyTolerances =
                    mapOf("USD" to RateTolerance(toleranceBps = 1000, maxRateAgeDays = 5)),
                references =
                    mapOf(
                        "USD" to ReferenceRate(day.minusDays(2), BigDecimal("129.5")),
                        "EUR" to ReferenceRate(day.minusDays(2), BigDecimal("140")),
                    ),
            )

        // USD: 5% off is outside the default 1% band but inside its own 10% one, and a reference
        // two days old is inside its own five-day bound.
        assertEquals(RateCheckOutcome.WITHIN, check("USD", "136", snapshot))
        // EUR has no override: the default's zero-day bound makes a two-day-old reference missing.
        assertEquals(RateCheckOutcome.MISSING, check("EUR", "140", snapshot))
    }

    @Test
    fun `a narrower override is stricter than the default`() {
        val snapshot =
            ExchangeRateCheckSnapshot(
                defaultTolerance = RateTolerance(toleranceBps = 1000, maxRateAgeDays = 0),
                currencyTolerances =
                    mapOf("USD" to RateTolerance(toleranceBps = 10, maxRateAgeDays = 0)),
                references = mapOf("USD" to ReferenceRate(day, BigDecimal("129.5"))),
            )

        assertEquals(RateCheckOutcome.OUTSIDE, check("USD", "130", snapshot))
    }

    @Test
    fun `the product read shares the lookup, with the widest bound when unenforced`() {
        val unenforced =
            ExchangeRateCheckSnapshot(
                defaultTolerance = null,
                references =
                    mapOf("USD" to ReferenceRate(day.minusDays(31), BigDecimal("129.5"))),
            )

        assertEquals(
            BigDecimal("129.5"),
            DeclaredRatePolicy.referenceFor("USD", day, unenforced)?.functionalPerUnitRate,
        )
        assertNull(DeclaredRatePolicy.referenceFor("USD", day.plusDays(1), unenforced))
        assertNull(DeclaredRatePolicy.referenceFor("EUR", day, unenforced))
    }

    @Test
    fun `an override's age bound does not narrow the product read when unenforced`() {
        val unenforced =
            ExchangeRateCheckSnapshot(
                defaultTolerance = null,
                currencyTolerances =
                    mapOf("USD" to RateTolerance(toleranceBps = 10, maxRateAgeDays = 0)),
                references = mapOf("USD" to ReferenceRate(day.minusDays(1), BigDecimal("129.5"))),
            )

        assertEquals(
            BigDecimal("129.5"),
            DeclaredRatePolicy.referenceFor("USD", day, unenforced)?.functionalPerUnitRate,
        )
    }

    @Test
    fun `a reversal is exempt and a standard or manual journal is checked`() {
        assertTrue(DeclaredRatePolicy.checksDeclaredRates(JournalEntryType.STANDARD))
        assertTrue(DeclaredRatePolicy.checksDeclaredRates(JournalEntryType.MANUAL))
        assertFalse(DeclaredRatePolicy.checksDeclaredRates(JournalEntryType.REVERSAL))
    }

    @Test
    fun `an opening journal is exempt from the declared-rate check, as a close is (ADR 0061 D5)`() {
        assertFalse(DeclaredRatePolicy.checksDeclaredRates(JournalEntryType.OPENING))
        assertFalse(DeclaredRatePolicy.checksDeclaredRates(JournalEntryType.APPROPRIATION))
    }

    @Test
    fun `an outside rate is refused with its code and a detail that names no rate`() {
        val observed = mutableListOf<RateCheckOutcome>()
        val check = DeclaredRateCheck(enforcing(bps = 100), day, observed::add)

        val failure =
            assertFailsWith<InvalidOperationException> {
                DeclaredRatePolicy.requireWithinReference(check, "USD", BigDecimal("1295"))
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, failure.code)
        assertTrue("USD" in failure.safeDetail && "15-12-2026" in failure.safeDetail)
        assertFalse("1295" in failure.safeDetail || "129.5" in failure.safeDetail)
        assertEquals(listOf(RateCheckOutcome.OUTSIDE), observed)
    }

    @Test
    fun `a missing reference is refused with its code and a detail that names no rate`() {
        val observed = mutableListOf<RateCheckOutcome>()
        val check = DeclaredRateCheck(enforcing(bps = 100), day, observed::add)

        val failure =
            assertFailsWith<InvalidOperationException> {
                DeclaredRatePolicy.requireWithinReference(check, "EUR", BigDecimal("140"))
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_REFERENCE_MISSING, failure.code)
        assertTrue("EUR" in failure.safeDetail && "15-12-2026" in failure.safeDetail)
        assertFalse("140" in failure.safeDetail)
        assertEquals(listOf(RateCheckOutcome.MISSING), observed)
    }

    @Test
    fun `a within or unenforced rate is admitted and observed`() {
        val observed = mutableListOf<RateCheckOutcome>()

        DeclaredRatePolicy.requireWithinReference(
            DeclaredRateCheck(enforcing(bps = 100), day, observed::add),
            "USD",
            BigDecimal("129.5"),
        )
        DeclaredRatePolicy.requireWithinReference(
            DeclaredRateCheck(ExchangeRateCheckSnapshot.NOT_ENFORCING, day, observed::add),
            "USD",
            BigDecimal("9999"),
        )

        assertEquals(listOf(RateCheckOutcome.WITHIN, RateCheckOutcome.NOT_ENFORCED), observed)
    }

    private fun check(
        currency: String,
        declared: String,
        snapshot: ExchangeRateCheckSnapshot,
    ) = DeclaredRatePolicy.checkDeclaredRate(currency, BigDecimal(declared), day, snapshot)

    /** A tenant enforcing [bps] with an approved USD reference of 129.5 dated [referenceDate]. */
    private fun enforcing(
        bps: Int,
        maxAge: Int = 0,
        referenceDate: LocalDate = day,
    ) = ExchangeRateCheckSnapshot(
        defaultTolerance = RateTolerance(toleranceBps = bps, maxRateAgeDays = maxAge),
        references = mapOf("USD" to ReferenceRate(referenceDate, BigDecimal("129.5"))),
    )
}
