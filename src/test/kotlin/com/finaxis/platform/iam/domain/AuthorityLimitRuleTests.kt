package com.finaxis.platform.iam.domain

import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The pure authority-limit resolution rule (ADR 0060 Q11, decisions C, D and M of #508). */
class AuthorityLimitRuleTests {
    private fun bd(value: String): BigDecimal = BigDecimal(value)

    private fun resolve(
        amount: String,
        userLimit: String?,
        roleLimits: List<String>,
    ): AuthorityLimitOutcome =
        AuthorityLimitRule.resolve(
            amount = bd(amount),
            userLimit = userLimit?.let { bd(it) },
            roleLimits = roleLimits.map { bd(it) },
        )

    @Test
    fun `no user limit and no role limit is none configured`() {
        assertEquals(AuthorityLimitOutcome.NONE_CONFIGURED, resolve("500", null, emptyList()))
        assertEquals(AuthorityLimitOutcome.NONE_CONFIGURED, resolve("0", null, emptyList()))
    }

    @Test
    fun `a user limit lower than the role limit replaces it and refuses above itself`() {
        assertEquals(AuthorityLimitOutcome.OVER, resolve("500", "100", listOf("1000")))
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("100", "100", listOf("1000")))
    }

    @Test
    fun `a user limit higher than the role limit replaces it and admits up to itself`() {
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("500", "1000", listOf("100")))
        assertEquals(AuthorityLimitOutcome.OVER, resolve("1001", "1000", listOf("100")))
    }

    @Test
    fun `a user limit applies with no role limit at all`() {
        assertEquals(AuthorityLimitOutcome.OVER, resolve("500", "100", emptyList()))
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("50", "100", emptyList()))
    }

    @Test
    fun `the highest of several role limits applies, not the lowest (Q11)`() {
        val roles = listOf("100", "5000", "300")
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("4000", null, roles))
        assertEquals(AuthorityLimitOutcome.OVER, resolve("6000", null, roles))
    }

    @Test
    fun `a single role limit applies on its own`() {
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("999.999999", null, listOf("1000")))
        assertEquals(AuthorityLimitOutcome.OVER, resolve("1000.000001", null, listOf("1000")))
    }

    @Test
    fun `a user limit equal to a role limit replaces it at the same figure`() {
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("100", "100", listOf("100")))
        assertEquals(AuthorityLimitOutcome.OVER, resolve("100.000001", "100", listOf("100")))
    }

    @Test
    fun `an amount equal to the limit is within, at any scale`() {
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("100", "100.000000", emptyList()))
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("100.000000", "100", emptyList()))
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("100.0", "100.00", listOf("1")))
    }

    @Test
    fun `an amount one scale step above the limit is over`() {
        assertEquals(AuthorityLimitOutcome.OVER, resolve("100.000001", "100.000000", emptyList()))
        assertEquals(AuthorityLimitOutcome.OVER, resolve("100.01", "100", emptyList()))
    }

    @Test
    fun `a zero limit admits only a zero amount`() {
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("0", "0", emptyList()))
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("0.000000", "0.000000", emptyList()))
        assertEquals(AuthorityLimitOutcome.OVER, resolve("0.000001", "0", emptyList()))
    }

    @Test
    fun `a zero role limit is outranked by a higher role limit`() {
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("500", null, listOf("0", "500")))
        assertEquals(AuthorityLimitOutcome.OVER, resolve("500.000001", null, listOf("0", "500")))
    }

    @Test
    fun `a zero amount is within any configured limit`() {
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("0", "10", emptyList()))
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("0.000000", null, listOf("1")))
    }

    @Test
    fun `equal role limits resolve to the same answer as one of them`() {
        assertEquals(AuthorityLimitOutcome.WITHIN, resolve("200", null, listOf("200", "200")))
        assertEquals(AuthorityLimitOutcome.OVER, resolve("201", null, listOf("200", "200")))
    }

    @Test
    fun `a negative amount is a programming error`() {
        assertFailsWith<IllegalArgumentException> {
            resolve("-0.000001", "100", emptyList())
        }
    }

    @Test
    fun `a negative amount is refused even with no limit configured`() {
        assertFailsWith<IllegalArgumentException> {
            resolve("-1", null, emptyList())
        }
    }
}
