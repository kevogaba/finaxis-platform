package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberType
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MemberIdentifiersTests {
    @Test
    fun `each verifiable type is proved by one document`() {
        assertEquals(
            mapOf(
                IdentifierType.NATIONAL_ID to DocumentSeen.NATIONAL_ID_CARD,
                IdentifierType.PASSPORT to DocumentSeen.PASSPORT,
                IdentifierType.TAX_ID to DocumentSeen.TAX_CERTIFICATE,
                IdentifierType.REGISTRATION_NUMBER to DocumentSeen.REGISTRATION_CERTIFICATE,
                IdentifierType.PHONE to null,
                IdentifierType.EMAIL to null,
            ),
            IdentifierType.entries.associateWith { it.provingDocument },
        )
    }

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

    @Test
    fun `a phone number is read into E164 in the given region`() {
        val expected = "+255712345678"
        listOf("0712 345 678", "(0712) 345-678", "+255 712 345 678", "712345678").forEach {
            assertEquals(expected, IdentifierNormalisation.phone(it, "TZ"), it)
        }
        assertEquals("+254712345678", IdentifierNormalisation.phone("0712345678", "KE"))
        assertEquals("+254712345678", IdentifierNormalisation.phone("+254 712 345678", "TZ"))
    }

    @Test
    fun `a contact that can only be a phone number is one, and any other text is kept`() {
        val tanzania = { "TZ" }
        assertEquals("+255712000222", IdentifierNormalisation.contact("0712 000 222", tanzania))
        listOf("0712000", "+255 712 000 22", "0712000222000").forEach {
            assertNull(IdentifierNormalisation.contact(it, tanzania), it)
        }
        listOf("neema@example.test", "P.O. Box 1234567 Moshi", "123456").forEach {
            assertEquals(it, IdentifierNormalisation.contact(it, tanzania))
        }
    }

    @Test
    fun `text that is not a whole phone number is refused`() {
        listOf("", "12", "07123", "0712-FLOWERS", "0712 345 678 ext 9", "++255712345678")
            .forEach { assertNull(IdentifierNormalisation.phone(it, "TZ"), it) }
        assertNull(IdentifierNormalisation.phone("0712345678", "ZZ"))
    }

    @Test
    fun `a masked value hides at least half of it`() {
        mapOf("1234" to "**34", "12345" to "***45", "+255712345678" to "*********5678")
            .forEach { (value, masked) -> assertEquals(masked, IdentifierType.PHONE.mask(value)) }
        assertEquals("j***@x.org", IdentifierType.EMAIL.mask("jane@x.org"))
        assertEquals("***@x.org", IdentifierType.EMAIL.mask("j@x.org"))
    }
}

class PayrollNumberTests {
    @Test
    fun `a payroll number loses its spaces, is upper-cased and keeps its separators`() {
        assertEquals("PAY/00-1.2", IdentifierNormalisation.shortReference(" pay/00 -1.2 "))
        assertEquals("7", IdentifierNormalisation.shortReference("7"))
        listOf("", " ", "--", "A_1", "1".repeat(41)).forEach {
            assertNull(IdentifierNormalisation.shortReference(it), it)
        }
    }
}
