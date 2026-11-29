package com.finaxis.platform.accounting.config

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The operational bounds refuse a value that would silently disable the bound it configures.
 *
 * `SET LOCAL lock_timeout` is expressed in milliseconds and the conversion truncates, so a positive
 * but sub-millisecond duration arrives as `0` - which PostgreSQL reads as *no timeout at all*. A
 * deployment that wrote `500us` meaning "fail almost immediately" would get the exact opposite: an
 * unbounded wait, and for the currency lock that means every new posting for the tenant queued
 * behind it. Rejecting it here turns a silent inversion into a startup failure.
 */
class AccountingPropertiesTests {
    @Test
    fun `a sub-millisecond bound is refused rather than truncated to no bound at all`() {
        listOf(Duration.ofNanos(500_000), Duration.ofNanos(1)).forEach { belowOneMilli ->
            assertEquals(0L, belowOneMilli.toMillis(), "the premise: this truncates to zero")

            assertFailsWith<IllegalArgumentException> {
                AccountingProperties(functionalCurrencyLockTimeout = belowOneMilli)
            }
            assertFailsWith<IllegalArgumentException> {
                AccountingProperties(fiscalPeriodCloseLockTimeout = belowOneMilli)
            }
        }
    }

    @Test
    fun `zero and negative bounds are refused`() {
        listOf(Duration.ZERO, Duration.ofSeconds(-1)).forEach { invalid ->
            assertFailsWith<IllegalArgumentException> {
                AccountingProperties(functionalCurrencyLockTimeout = invalid)
            }
            assertFailsWith<IllegalArgumentException> {
                AccountingProperties(fiscalPeriodCloseLockTimeout = invalid)
            }
        }
    }

    @Test
    fun `exactly one millisecond is the smallest bound that survives the conversion`() {
        val properties = AccountingProperties(functionalCurrencyLockTimeout = Duration.ofMillis(1))

        assertEquals(1L, properties.functionalCurrencyLockTimeout.toMillis())
    }

    @Test
    fun `the shipped defaults are expressible in the unit they are sent in`() {
        val properties = AccountingProperties()

        assertEquals(10_000L, properties.fiscalPeriodCloseLockTimeout.toMillis())
        assertEquals(10_000L, properties.functionalCurrencyLockTimeout.toMillis())
    }

    @Test
    fun `a break does not block a close unless a deployment says it must`() {
        assertEquals(false, AccountingProperties().closeRequiresNoReconciliationBreak)
        assertEquals(
            true,
            AccountingProperties(closeRequiresNoReconciliationBreak = true)
                .closeRequiresNoReconciliationBreak,
        )
    }

    @Test
    fun `the reconciliation tolerance is exact equality unless a deployment says otherwise`() {
        assertEquals(0, BigDecimal.ZERO.compareTo(AccountingProperties().reconciliationTolerance))
    }

    @Test
    fun `a tolerance is bounded by the hard ceiling, never negative, and storable`() {
        val ceiling = AccountingProperties.MAXIMUM_RECONCILIATION_TOLERANCE

        // The ceiling itself is the largest value a deployment can choose.
        assertEquals(
            0,
            ceiling.compareTo(
                AccountingProperties(reconciliationTolerance = ceiling).reconciliationTolerance,
            ),
        )
        listOf(
            ceiling.add(BigDecimal("0.000001")),
            BigDecimal("50"),
            BigDecimal("-0.01"),
            BigDecimal("0.0000001"),
        ).forEach { refused ->
            assertFailsWith<IllegalArgumentException>("tolerance $refused") {
                AccountingProperties(reconciliationTolerance = refused)
            }
        }
    }
}
