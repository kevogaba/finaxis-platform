package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.application.ledger.ExchangeRateCheckSnapshot
import com.finaxis.platform.accounting.application.ledger.FakeExchangeRateCheckReader
import com.finaxis.platform.accounting.application.ledger.RateTolerance
import com.finaxis.platform.accounting.application.ledger.ReferenceRate
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The product read port answers the engine's own lookup (ADR 0054 decision 5). */
class ExchangeRateReferenceServiceTests {
    private val day = LocalDate.of(2026, 12, 15)
    private val organisation = uuidV7()
    private val reader = FakeExchangeRateCheckReader()
    private val service = ExchangeRateReferenceService(reader)

    @Test
    fun `it returns the approved reference the engine would compare with`() {
        reader.snapshot =
            ExchangeRateCheckSnapshot(
                defaultTolerance = RateTolerance(100, maxRateAgeDays = 2),
                references = mapOf("USD" to ReferenceRate(day.minusDays(2), BigDecimal("129.5"))),
            )

        val reference = service.rateFor(organisation, "USD", day)

        assertEquals(day.minusDays(2), reference?.rateDate)
        assertEquals(BigDecimal("129.5"), reference?.functionalPerUnitRate)
        assertEquals("USD", reference?.currencyCode)
    }

    @Test
    fun `a reference older than the currency's age bound is not offered`() {
        reader.snapshot =
            ExchangeRateCheckSnapshot(
                defaultTolerance = RateTolerance(100, maxRateAgeDays = 1),
                references = mapOf("USD" to ReferenceRate(day.minusDays(2), BigDecimal("129.5"))),
            )

        assertNull(service.rateFor(organisation, "USD", day))
    }

    @Test
    fun `a tenant that enforces nothing is still given its latest approved rate`() {
        reader.snapshot =
            ExchangeRateCheckSnapshot(
                defaultTolerance = null,
                references = mapOf("USD" to ReferenceRate(day.minusDays(9), BigDecimal("129.5"))),
            )

        assertEquals(day.minusDays(9), service.rateFor(organisation, "USD", day)?.rateDate)
        assertNull(service.rateFor(organisation, "EUR", day))
    }
}
