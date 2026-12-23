package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberType
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MemberIdentifiersTests {
    @Test
    fun `a document number is compatibility-folded, upper-cased and stripped`() {
        // Full-width letters and digits, a no-break space, hyphens and a tab.
        val raw = " ａb-12\u00a0３4\t-z "

        assertEquals("AB1234Z", IdentifierNormalisation.documentNumber(raw))
    }

    @Test
    fun `a document number outside four to thirty letters and digits is refused`() {
        listOf("", "A-1 2", "A".repeat(31), "AB/1234", "AB.1234", "ÄB1234").forEach {
            assertNull(IdentifierNormalisation.documentNumber(it), it)
        }
        assertEquals("A".repeat(30), IdentifierNormalisation.documentNumber("a".repeat(30)))
    }

    @Test
    fun `a registration number keeps its separators and loses its spaces`() {
        assertEquals("CPR/2019-4.5", IdentifierNormalisation.registrationNumber(" cpr/2019 -4.5 "))
        listOf("A/1", "----", "AB_1234", "1".repeat(31)).forEach {
            assertNull(IdentifierNormalisation.registrationNumber(it), it)
        }
    }

    @Test
    fun `an email address is trimmed, lower-cased and bounded`() {
        assertEquals("jane@example.org", IdentifierNormalisation.email("  Jane@Example.ORG "))
        assertEquals("jos\u00e9@x.org", IdentifierNormalisation.email("Jose\u0301@x.org"))
        assertNull(IdentifierNormalisation.email("jane\u200b@example.org"))
        val longest = "a".repeat(242) + "@example.org"
        assertEquals(longest, IdentifierNormalisation.email(longest))
        listOf("a$longest", "jane", "@example.org", "jane@", "a b@c.d", "a@b@c").forEach {
            assertNull(IdentifierNormalisation.email(it), it)
        }
    }

    @Test
    fun `each member type holds only its own identifier types`() {
        val allowed =
            MemberType.entries.associateWith { memberType ->
                IdentifierType.entries.filter { it.allowedFor(memberType) }.toSet()
            }
        val entity =
            setOf(
                IdentifierType.REGISTRATION_NUMBER,
                IdentifierType.TAX_ID,
                IdentifierType.PHONE,
                IdentifierType.EMAIL,
            )

        assertEquals(
            mapOf(
                MemberType.INDIVIDUAL to
                    IdentifierType.entries.toSet() - IdentifierType.REGISTRATION_NUMBER,
                MemberType.JOINT to setOf(IdentifierType.EMAIL),
                MemberType.GROUP to entity,
                MemberType.CORPORATE to entity,
            ),
            allowed,
        )
    }

    @Test
    fun `a set of identifiers is refused for a repeated type, a wrong type or an expiry`() {
        val date = LocalDate.of(2030, 1, 1)

        assertNull(
            violation(
                IdentifierShape(IdentifierType.NATIONAL_ID, date),
                IdentifierShape(IdentifierType.PASSPORT, date),
                IdentifierShape(IdentifierType.PHONE),
            ),
        )
        assertEquals(
            IdentifierRuleViolation.DUPLICATE_TYPE,
            violation(
                IdentifierShape(IdentifierType.PHONE),
                IdentifierShape(IdentifierType.PHONE),
            ),
        )
        assertEquals(
            IdentifierRuleViolation.TYPE_NOT_ALLOWED,
            violation(IdentifierShape(IdentifierType.REGISTRATION_NUMBER)),
        )
        assertEquals(
            IdentifierRuleViolation.EXPIRY_NOT_ALLOWED,
            violation(IdentifierShape(IdentifierType.TAX_ID, date)),
        )
    }

    @Test
    fun `the blind-index context names the type`() {
        assertEquals(
            "member_identifier.national_id",
            IdentifierType.NATIONAL_ID.blindIndexContext,
        )
    }

    private fun violation(vararg identifiers: IdentifierShape): IdentifierRuleViolation? =
        identifierRuleViolation(MemberType.INDIVIDUAL, identifiers.toList())
}
