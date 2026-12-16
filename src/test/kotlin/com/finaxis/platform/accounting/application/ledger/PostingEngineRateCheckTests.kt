package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The engine's half of ADR 0054 decisions 4 to 7, over the fakes of [PostingEngineTestFixture]: a
 * foreign leg is checked against the snapshot the engine reads once, a tenant that enforces nothing
 * posts exactly as before, a reversal is exempt, a refusal leaves nothing and each leg is counted.
 * The policy's table is [DeclaredRatePolicyTests]; the database's view is
 * `ExchangeRateCheckIntegrationTests`.
 */
class PostingEngineRateCheckTests : PostingEngineTestFixture() {
    private val usdReference =
        mapOf("USD" to ReferenceRate(TODAY, BigDecimal("129.5")))

    private fun enforcing(bps: Int = 100) =
        ExchangeRateCheckSnapshot(
            defaultTolerance = RateTolerance(bps, maxRateAgeDays = 0),
            references = usdReference,
        )

    @Test
    fun `a rate within the band posts and is counted within`() {
        rateReader.snapshot = enforcing()
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        engine.post(request(), explicit(legsAt("129.5", "12950.00")))

        assertEquals(1, journals.entries.size)
        assertEquals(1.0, count("within"))
        assertEquals(0.0, count("outside"))
    }

    @Test
    fun `a rate outside the band is refused, counted, and leaves nothing written`() {
        rateReader.snapshot = enforcing()
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(request(), explicit(legsAt("1295", "129500.00")))
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, failure.code)
        assertEquals(1.0, count("outside"))
        assertNothingWritten()
    }

    @Test
    fun `an inverted rate is refused`() {
        rateReader.snapshot = enforcing(bps = 5000)
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(request(), explicit(legsAt("0.0077220077", "0.77")))
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `a currency with no reference is refused as missing`() {
        rateReader.snapshot = enforcing().copy(references = emptyMap())
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(request(), explicit(legsAt("129.5", "12950.00")))
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_REFERENCE_MISSING, failure.code)
        assertEquals(1.0, count("missing"))
        assertNothingWritten()
    }

    @Test
    fun `a tenant that enforces nothing posts any declared rate and is counted not enforced`() {
        rateReader.snapshot = ExchangeRateCheckSnapshot.NOT_ENFORCING
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        engine.post(request(), explicit(legsAt("1295", "129500.00")))

        assertEquals(1, journals.entries.size)
        assertEquals(1.0, count("not_enforced"))
    }

    @Test
    fun `the snapshot is read once per posting, for its foreign currencies and its posting date`() {
        rateReader.snapshot = enforcing()
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        engine.post(request(), explicit(legsAt("129.5", "12950.00")))

        assertEquals(listOf(setOf("USD") to TODAY), rateReader.reads)
    }

    @Test
    fun `a journal with no foreign leg reads nothing and counts nothing`() {
        engine.post(request(), explicit(legs()))

        assertTrue(rateReader.reads.isEmpty())
        assertEquals(0.0, count("not_enforced") + count("within"))
    }

    @Test
    fun `a reversal is exempt and reads nothing`() {
        rateReader.snapshot = enforcing()
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        engine.post(
            request().copy(entryType = JournalEntryType.REVERSAL),
            explicit(legsAt("1295", "129500.00")),
        )

        assertEquals(1, journals.entries.size)
        assertTrue(rateReader.reads.isEmpty())
    }

    @Test
    fun `a manual journal is checked as a standard one is`() {
        rateReader.snapshot = enforcing()
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")

        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(
                    request().copy(entryType = JournalEntryType.MANUAL),
                    explicit(legsAt("1295", "129500.00")),
                )
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE, failure.code)
    }

    /**
     * ADR 0057 decision 7: the rounding leg of a rule-driven exchange is in the functional
     * currency, so the declared-rate check judges the two foreign legs and never it. Each foreign
     * leg is counted once, the snapshot is read for their currencies alone, and a posting whose
     * only functional line is the rounding line still posts.
     */
    @Test
    fun `the rounding leg of an exchange is exempt from the reference-rate check`() {
        val rounding = uuidV7()
        rateReader.snapshot =
            ExchangeRateCheckSnapshot(
                defaultTolerance = RateTolerance(100, maxRateAgeDays = 0),
                references =
                    mapOf(
                        "USD" to ReferenceRate(TODAY, BigDecimal("129.5")),
                        "EUR" to ReferenceRate(TODAY, BigDecimal("129.5")),
                    ),
            )
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "USD")
        accounts.put(CREDIT_ACCOUNT, GlAccountStatus.ACTIVE, currencyCode = "EUR")
        accounts.put(
            rounding,
            GlAccountStatus.ACTIVE,
            designation = GlAccountDesignation.FX_ROUNDING,
        )

        engine.post(
            request(),
            explicit(
                listOf(
                    PostingLeg(
                        DEBIT_ACCOUNT,
                        PostingSide.DEBIT,
                        MonetaryAmount(BigDecimal("100.01"), "USD"),
                        functionalPerUnitRate = BigDecimal("129.53"),
                        functionalAmount = BigDecimal("12954.30"),
                    ),
                    PostingLeg(
                        CREDIT_ACCOUNT,
                        PostingSide.CREDIT,
                        MonetaryAmount(BigDecimal("100.00"), "EUR"),
                        functionalPerUnitRate = BigDecimal("129.542948"),
                        functionalAmount = BigDecimal("12954.29"),
                    ),
                    PostingLeg(
                        rounding,
                        PostingSide.CREDIT,
                        MonetaryAmount(BigDecimal("0.01"), "KES"),
                    ),
                ),
            ),
        )

        assertEquals(1, journals.entries.size)
        assertEquals(3, journals.lines.size)
        assertEquals(2.0, count("within"), "only the two foreign legs are checked")
        assertEquals(0.0, count("outside"))
        assertEquals(listOf(setOf("USD", "EUR") to TODAY), rateReader.reads)
    }

    private fun count(outcome: String): Double =
        meters
            .find("finaxis.accounting.exchange_rate.checks")
            .tag("outcome", outcome)
            .counter()
            ?.count() ?: 0.0

    /** A USD debit at [rate] for [functional] KES against the KES credit that balances it. */
    private fun legsAt(
        rate: String,
        functional: String,
    ) = listOf(
        PostingLeg(
            DEBIT_ACCOUNT,
            PostingSide.DEBIT,
            MonetaryAmount(BigDecimal("100.00"), "USD"),
            functionalPerUnitRate = BigDecimal(rate),
            functionalAmount = BigDecimal(functional),
        ),
        PostingLeg(
            CREDIT_ACCOUNT,
            PostingSide.CREDIT,
            MonetaryAmount(BigDecimal(functional), "KES"),
        ),
    )
}
