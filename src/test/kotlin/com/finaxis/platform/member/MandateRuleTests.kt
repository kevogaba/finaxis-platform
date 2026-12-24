package com.finaxis.platform.member

import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.countsTowardsMandate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The signatories each mandate rule needs, and who still signs (#541). */
class MandateRuleTests {
    @Test
    fun `a joint member needs at least two holders whatever the rule`() {
        val needed =
            MandateRule.entries.associateWith { rule ->
                MemberType.entries
                    .filter { it != MemberType.INDIVIDUAL }
                    .map { rule.requiredSignatories(it) }
            }

        // JOINT, GROUP, CORPORATE.
        assertEquals(
            mapOf(
                MandateRule.ANY_ONE to listOf(2, 1, 1),
                MandateRule.ANY_TWO to listOf(2, 2, 2),
                MandateRule.ALL to listOf(2, 1, 1),
            ),
            needed,
        )
    }

    @Test
    fun `only an active or dormant signatory still signs`() {
        assertEquals(
            listOf(MemberStatus.ACTIVE, MemberStatus.DORMANT),
            MemberStatus.entries.filter { it.countsTowardsMandate },
        )
    }
}
