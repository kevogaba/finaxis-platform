package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberType
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The rules of next of kin, nominees and beneficiaries (#539). */
class MemberRelatedPartiesTests {
    private val today = LocalDate.parse("2027-03-10")

    private fun nominee(
        percent: String? = "100",
        dateOfBirth: LocalDate? = LocalDate.parse("1990-01-01"),
        contact: String? = "+255712000111",
    ) = RelatedParty(
        kind = RelationKind.NOMINEE,
        fullName = "Amani",
        relationship = "Child",
        contact = contact,
        allocationPercent = percent?.let(::BigDecimal),
        dateOfBirth = dateOfBirth,
    )

    private val kin =
        RelatedParty(RelationKind.NEXT_OF_KIN, "Neema", "Sister", contact = "0712000222")

    private fun violation(vararg parties: RelatedParty) =
        relatedPartyViolation(parties.toList()) { today }

    @Test
    fun `a nominee needs a contact, a share and a date of birth, a next of kin does not`() {
        assertNull(violation(kin.copy(contact = null), nominee()))
        listOf(nominee(percent = null), nominee(dateOfBirth = null), nominee(contact = null))
            .forEach { assertEquals(RelatedPartyViolation.NOMINEE_INCOMPLETE, violation(it)) }
    }

    @Test
    fun `only a nominee holds a share, above zero, at most one hundred and two decimals`() {
        assertEquals(
            RelatedPartyViolation.ALLOCATION_NOT_ALLOWED,
            violation(kin.copy(allocationPercent = BigDecimal.ONE)),
        )
        listOf("0", "-1", "100.01", "33.333").forEach {
            assertEquals(RelatedPartyViolation.ALLOCATION_INVALID, violation(nominee(it)))
        }
        assertNull(violation(nominee("0.01")))
    }

    @Test
    fun `shares may total less than one hundred while drafted, never more`() {
        assertNull(violation(nominee("50"), nominee("49.99")))
        assertNull(violation(nominee("50"), nominee("50.00")))
        assertEquals(
            RelatedPartyViolation.ALLOCATION_EXCEEDED,
            violation(nominee("50"), nominee("50.01")),
        )
    }

    @Test
    fun `a nominee under eighteen on the business date needs a guardian's name and contact`() {
        val minor = nominee(dateOfBirth = today.minusYears(18).plusDays(1))
        assertEquals(RelatedPartyViolation.GUARDIAN_REQUIRED, violation(minor))
        assertNull(violation(minor.copy(guardianName = "Juma", guardianContact = "0712")))
        assertNull(violation(nominee(dateOfBirth = today.minusYears(18))))
    }

    @Test
    fun `a guardian and an identification are each stated whole or not at all`() {
        assertEquals(
            RelatedPartyViolation.GUARDIAN_INCOMPLETE,
            violation(nominee().copy(guardianName = "Juma")),
        )
        assertEquals(
            RelatedPartyViolation.IDENTIFICATION_INCOMPLETE,
            violation(kin.copy(identificationNumber = "AB12")),
        )
        assertEquals(
            RelatedPartyViolation.IDENTIFICATION_INCOMPLETE,
            violation(kin.copy(identificationType = IdentificationType.PASSPORT)),
        )
    }

    @Test
    fun `submission needs a next of kin of an individual and nominee shares of exactly 100`() {
        fun check(
            type: MemberType = MemberType.INDIVIDUAL,
            vararg shares: Pair<RelationKind, String?>,
        ) = submissionViolations(
            type,
            shares.map { PartyShare(it.first, it.second?.let(::BigDecimal)) },
        ).firstOrNull()
        val ofKin = RelationKind.NEXT_OF_KIN to null

        assertEquals(RelatedPartyViolation.NEXT_OF_KIN_REQUIRED, check())
        assertNull(check(shares = arrayOf(ofKin)))
        assertNull(check(MemberType.GROUP))
        assertEquals(
            RelatedPartyViolation.ALLOCATION_INCOMPLETE,
            check(shares = arrayOf(ofKin, RelationKind.NOMINEE to "99.99")),
        )
        assertEquals(
            RelatedPartyViolation.ALLOCATION_INCOMPLETE,
            check(shares = arrayOf(ofKin, RelationKind.NOMINEE to "100.01")),
        )
        assertNull(
            check(
                shares =
                    arrayOf(
                        ofKin,
                        RelationKind.NOMINEE to "33.33",
                        RelationKind.NOMINEE to "33.33",
                        RelationKind.NOMINEE to "33.34",
                    ),
            ),
        )
    }

    @Test
    fun `masking hides contacts and identification numbers, and no string form holds them`() {
        val party =
            nominee().copy(
                guardianName = "Juma",
                guardianContact = "0712000333",
                identificationType = IdentificationType.NATIONAL_ID,
                identificationNumber = "19900131AB",
            )

        val masked = party.masked()

        assertEquals("*********0111", masked.contact)
        assertEquals("******0333", masked.guardianContact)
        assertEquals("******31AB", masked.identificationNumber)
        assertEquals("Juma", masked.guardianName)
        assertFalse("19900131AB" in party.toString())
        assertFalse("Amani" in party.toString())
    }
}
