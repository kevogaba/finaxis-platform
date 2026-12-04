package com.finaxis.platform.accounting.application.reconciliation

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.accounting.config.AccountingProperties
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Where a reconciliation's tolerance comes from, and how the evidence names it (#362), read in the
 * run's currency (#392).
 */
class ReconciliationTolerancePolicyTests {
    @Test
    fun `the default is exact equality, named EXACT`() {
        val tolerance = ReconciliationTolerancePolicy(AccountingProperties()).current(TWO_DECIMALS)

        assertEquals(0, tolerance.amount.signum())
        assertEquals(ToleranceSource.EXACT, tolerance.source)
    }

    @Test
    fun `a zero configured at any scale is still exact`() {
        listOf("0", "0.00", "0.000000").forEach { zero ->
            val policy = policy(zero)

            assertEquals(ToleranceSource.EXACT, policy.current(TWO_DECIMALS).source, zero)
        }
    }

    @Test
    fun `a configured tolerance is named CONFIGURED and stored at the evidence scale`() {
        val tolerance = policy("0.5").current(TWO_DECIMALS)

        assertEquals(ToleranceSource.CONFIGURED, tolerance.source)
        assertEquals(BigDecimal("0.500000"), tolerance.amount)
    }

    @Test
    fun `a two-decimal currency keeps the whole-unit cap and drops what is finer than a cent`() {
        assertEquals(applied("1.000000", ToleranceSource.CONFIGURED), policy("1").current("USD"))
        assertEquals(applied("0.010000", ToleranceSource.CONFIGURED), policy("0.01").current("USD"))
        assertEquals(
            applied("0.010000", ToleranceSource.CONFIGURED),
            policy("0.019").current("USD"),
        )
        assertEquals(applied("0.000000", ToleranceSource.EXACT), policy("0.009").current("USD"))
    }

    @Test
    fun `a three-decimal currency is capped at one hundred minor units, not a whole unit`() {
        assertEquals(applied("0.100000", ToleranceSource.CONFIGURED), policy("1").current("KWD"))
        assertEquals(applied("0.100000", ToleranceSource.CONFIGURED), policy("0.1").current("KWD"))
        assertEquals(
            applied("0.099000", ToleranceSource.CONFIGURED),
            policy("0.099").current("KWD"),
        )
        assertEquals(
            applied("0.001000", ToleranceSource.CONFIGURED),
            policy("0.001").current("KWD"),
        )
        assertEquals(applied("0.000000", ToleranceSource.EXACT), policy("0.0009").current("KWD"))
    }

    @Test
    fun `a zero-decimal currency forgives whole units only, at most the deployment's one`() {
        assertEquals(applied("1.000000", ToleranceSource.CONFIGURED), policy("1").current("JPY"))
        assertEquals(applied("0.000000", ToleranceSource.EXACT), policy("0.99").current("JPY"))
        assertEquals(applied("0.000000", ToleranceSource.EXACT), policy("0.5").current("JPY"))
    }

    @Test
    fun `a non-zero tolerance is announced once at construction, naming the value`() {
        val logger =
            LoggerFactory.getLogger(ReconciliationTolerancePolicy::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            policy("0").also { it.current(TWO_DECIMALS) }
            policy("0.000")
            assertTrue(appender.list.isEmpty(), "exact equality is not announced")

            policy("0.25").also {
                it.current(TWO_DECIMALS)
                it.current("KWD")
            }

            val warnings = appender.list.filter { it.level == Level.WARN }
            assertEquals(1, warnings.size, "once, not per run: ${appender.list}")
            assertTrue("0.25" in warnings.single().formattedMessage)
            assertTrue("reconciliation-tolerance" in warnings.single().formattedMessage)
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `a tolerance and its source cannot disagree`() {
        assertFailsWith<IllegalArgumentException> {
            ReconciliationTolerance(BigDecimal("0.5"), ToleranceSource.EXACT)
        }
        assertFailsWith<IllegalArgumentException> {
            ReconciliationTolerance(BigDecimal.ZERO, ToleranceSource.CONFIGURED)
        }
        assertFailsWith<IllegalArgumentException> {
            ReconciliationTolerance(BigDecimal("-0.01"), ToleranceSource.CONFIGURED)
        }
    }

    private fun policy(configured: String) =
        ReconciliationTolerancePolicy(
            AccountingProperties(reconciliationTolerance = BigDecimal(configured)),
        )

    private fun applied(
        amount: String,
        source: ToleranceSource,
    ) = ReconciliationTolerance(BigDecimal(amount), source)

    private companion object {
        const val TWO_DECIMALS = "KES"
    }
}
