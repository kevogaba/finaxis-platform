package com.finaxis.platform.payments.application.allocation

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.member.application.policy.DatedSocietyMoney
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.application.policy.SocietyPolicyValues
import com.finaxis.platform.payments.TestObligationProvider
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.RequestedPart
import com.finaxis.platform.payments.domain.RequestedSplit
import com.finaxis.platform.payments.obligation
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The allocation engine over the products and the by-laws (#569, ADR 0067 M5). */
class AllocationPlannerTests {
    private val fees =
        TestObligationProvider(ObligationType.FEE, listOf(obligation("fee", "10", DAY)))
    private val shares =
        TestObligationProvider(ObligationType.SHARES, listOf(obligation("shares", "20", DAY)))
    private val savings =
        TestObligationProvider(ObligationType.DEPOSIT, excessTarget = obligation("savings"))

    @Test
    fun `without by-laws on it, fees come before shares and the excess is held`() {
        assertEquals("fee=10.00 shares=20.00 held=5.00", plan("35"))
        assertEquals("fee=10.00 shares=5.00 held=0.00", plan("15"))
    }

    @Test
    fun `the by-laws give the order and send the excess to savings`() {
        val reversed = values().copy(paymentAllocationPriority = ObligationType.entries.reversed())
        assertEquals("shares=20.00 fee=5.00 held=0.00", plan("25", reversed))
        val toSavings = values().copy(excessMoneyRoute = "SAVINGS")
        assertEquals("fee=10.00 shares=20.00 savings=5.00 held=0.00", plan("35", toSavings))
    }

    @Test
    fun `excess is held while no product takes it, whatever the by-laws say`() {
        val toSavings = values().copy(excessMoneyRoute = "SAVINGS")
        assertEquals("fee=10.00 held=25.00", plan("35", toSavings, listOf(fees)))
        assertEquals("held=35.00", plan("35", toSavings, emptyList()))
    }

    @Test
    fun `a stated split needs no by-laws and is refused rather than adjusted`() {
        val part = RequestedPart(ObligationType.SHARES, "shares", BigDecimal("35"))
        val split = RequestedSplit(listOf(part))
        assertEquals("shares=35.00 held=0.00", plan("35", null, split = split))
        listOf(
            PaymentErrors.AMOUNT_INVALID to listOf(part.copy(amount = BigDecimal.ZERO)),
            PaymentErrors.SPLIT_DUPLICATE to listOf(part, part),
            PaymentErrors.SPLIT_UNKNOWN to listOf(part.copy(reference = "other")),
            PaymentErrors.SPLIT_TOTAL to listOf(part.copy(amount = BigDecimal("34"))),
        ).forEach { (code, parts) ->
            assertRefused(code) { plan("35", null, split = RequestedSplit(parts)) }
        }
        val capped =
            TestObligationProvider(
                ObligationType.SHARES,
                listOf(obligation("shares", accepts = "34")),
            )
        assertRefused(PaymentErrors.SPLIT_EXCEEDED) {
            plan("35", null, listOf(capped), split)
        }
    }

    @Test
    fun `an amount the currency cannot hold is refused`() {
        listOf("0", "-1", "0.005").forEach {
            assertRefused(PaymentErrors.AMOUNT_INVALID) { plan(it) }
        }
    }

    @Test
    fun `an obligation is named once, by one product`() {
        assertFailsWith<IllegalStateException> { plan("1", providers = listOf(fees, fees)) }
        assertFailsWith<IllegalStateException> {
            ObligationProviders(listOf(fees, fees)).of(ObligationType.FEE, "entrance")
        }
        val twice =
            TestObligationProvider(ObligationType.FEE, listOf(obligation("a"), obligation("a")))
        assertFailsWith<IllegalStateException> { plan("1", providers = listOf(twice)) }
    }

    private fun plan(
        amount: String,
        values: SocietyPolicyValues? = values(),
        providers: List<ObligationProvider> = listOf(savings, shares, fees),
        split: RequestedSplit? = null,
    ): String =
        AllocationPlanner(ObligationProviders(providers), policy(values))
            .plan(AllocationRequest(QUERY, BigDecimal(amount), "KES", split))
            .shown()

    private fun AllocationPlan.shown(): String =
        (parts.map { "${it.reference}=${it.amount}" } + "held=$held").joinToString(" ")

    /** By-laws of [values]; reading them fails the test when there are none. */
    private fun policy(values: SocietyPolicyValues?) =
        object : SocietyPolicy {
            override fun forTenant(
                organisationId: UUID,
                date: LocalDate,
            ): SocietyPolicySnapshot {
                assertEquals(QUERY.organisationId to QUERY.on, organisationId to date)
                return SocietyPolicySnapshot(UUID(0, 1), 1, checkNotNull(values))
            }

            override fun version(
                organisationId: UUID,
                policyVersionId: UUID,
            ): SocietyPolicySnapshot = error("The planner reads the by-laws of a date.")

            override fun minimumMonthlyDeposits(
                organisationId: UUID,
                until: LocalDate,
            ): List<DatedSocietyMoney> = error("The planner reads the by-laws of a date.")
        }

    private fun values() = SocietyPolicyValues(null, null, null, null, null)

    private fun assertRefused(
        code: String,
        block: () -> Unit,
    ) = assertEquals(code, assertFailsWith<InvalidOperationException> { block() }.code)

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 1, 31)
        val QUERY = ObligationQuery(UUID(0, 2), UUID(0, 3), LocalDate.of(2026, 2, 1))
    }
}
