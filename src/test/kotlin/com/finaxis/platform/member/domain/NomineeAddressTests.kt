package com.finaxis.platform.member.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val TODAY = LocalDate.of(2026, 3, 15)
private const val OWN = "+255712000111"
private const val GUARDIAN = "+255712000222"

/** Where a nominee is told of a death (#547). */
class NomineeAddressTests {
    @Test
    fun `a nominee under 18 is reached through the guardian until the 18th birthday`() {
        val turns18Tomorrow = nominee(born = TODAY.minusYears(18).plusDays(1))
        val turns18Today = nominee(born = TODAY.minusYears(18))

        assertEquals(GUARDIAN, nomineeContact(turns18Tomorrow, TODAY))
        assertEquals(OWN, nomineeContact(turns18Today, TODAY))
    }

    @Test
    fun `a nominee whose birth date is not held is reached directly`() {
        assertEquals(OWN, nomineeContact(nominee(born = null), TODAY))
    }

    @Test
    fun `an email address is written to and a phone number is sent to`() {
        assertEquals(
            NomineeAddress(null, "kin@example.org"),
            nomineeAddress(nominee(contact = " Kin@Example.org "), TODAY, "TZ"),
        )
        assertEquals(
            NomineeAddress(OWN, null),
            nomineeAddress(nominee(contact = "0712 000 111"), TODAY, "TZ"),
        )
    }

    @Test
    fun `a contact that is neither, or none at all, leaves the nominee to be called`() {
        val minorWithoutGuardian =
            nominee(born = TODAY.minusYears(10), guardianContact = null)

        listOf(
            nominee(contact = "P.O. Box 4, Arusha"),
            nominee(contact = null),
            minorWithoutGuardian,
        ).forEach {
            assertTrue(nomineeAddress(it, TODAY, "TZ").unreachable)
        }
        assertNull(nomineeContact(minorWithoutGuardian, TODAY))
    }

    private fun nominee(
        born: LocalDate? = LocalDate.of(1990, 1, 1),
        contact: String? = OWN,
        guardianContact: String? = GUARDIAN,
    ) = RelatedParty(
        kind = RelationKind.NOMINEE,
        fullName = "Baraka Nominee",
        relationship = "Son",
        contact = contact,
        dateOfBirth = born,
        guardianContact = guardianContact,
    )
}
