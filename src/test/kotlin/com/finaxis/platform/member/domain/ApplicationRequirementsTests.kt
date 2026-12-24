package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberType
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals

/** The submission rules as functions over member data (#543). */
class ApplicationRequirementsTests {
    private val today = LocalDate.of(2027, 3, 1)

    @Test
    fun `an individual is an adult on the eighteenth birthday`() {
        assertEquals(listOf("member.under_age"), codes(born(today.minusYears(18).plusDays(1))))
        assertEquals(emptyList(), codes(born(today.minusYears(18))))
        assertEquals(emptyList(), codes(born(today.minusYears(18).minusDays(1))))
    }

    @Test
    fun `a leap day birth is an adult on the last day of February`() {
        val person = born(LocalDate.of(2008, 2, 29))

        assertEquals(
            listOf("member.under_age"),
            personalProblems(person, LocalDate.of(2026, 2, 27)).map { it.requirement.code },
        )
        assertEquals(emptyList(), personalProblems(person, LocalDate.of(2026, 2, 28)))
    }

    @Test
    fun `each missing detail is its own requirement`() {
        val nothing = PersonFacts(null, false, false, false, false)

        assertEquals(
            listOf(
                "member.date_of_birth_required",
                "member.address_required",
                "member.gender_required",
                "member.marital_status_required",
                "member.occupation_required",
            ),
            codes(nothing),
        )
    }

    @Test
    fun `one accepted identity number satisfies the pack, and a tax number only when asked`() {
        val accepted = setOf(IdentifierType.NATIONAL_ID, IdentifierType.PASSPORT)
        val phone = listOf(HeldIdentifier(IdentifierType.PHONE, null))
        val passport = listOf(HeldIdentifier(IdentifierType.PASSPORT, null))

        assertEquals(
            listOf("member.identity_identifier_required" to "NATIONAL_ID|PASSPORT"),
            identityProblems(phone, accepted).map { it.requirement.code to it.item },
        )
        assertEquals(emptyList(), identityProblems(passport, accepted))
        assertEquals(emptyList(), taxProblems(phone, required = false))
        assertEquals(
            listOf("member.tax_identifier_required"),
            taxProblems(phone, required = true).map { it.requirement.code },
        )
        assertEquals(
            emptyList(),
            taxProblems(listOf(HeldIdentifier(IdentifierType.TAX_ID, null)), required = true),
        )
    }

    @Test
    fun `a thing expires the day after its date`() {
        val passport = IdentifierType.PASSPORT

        assertEquals(
            emptyList(),
            expiredIdentifierProblems(listOf(HeldIdentifier(passport, today)), today),
        )
        assertEquals(
            listOf("PASSPORT"),
            expiredIdentifierProblems(
                listOf(HeldIdentifier(passport, today.minusDays(1))),
                today,
            ).map { it.item },
        )
        assertEquals(
            listOf("ID_SCAN"),
            expiredDocumentProblems(
                listOf(
                    held(MemberDocumentType.ID_SCAN, today.minusDays(1)),
                    held(MemberDocumentType.PHOTO, today),
                ),
                today,
            ).map { it.item },
        )
    }

    @Test
    fun `the documents asked follow the member type`() {
        val pack = setOf(MemberDocumentType.ID_SCAN, MemberDocumentType.PROOF_OF_PAYMENT)
        val entity = setOf(MemberDocumentType.SIGNED_FORM)
        val asked = { type: MemberType -> requiredDocuments(type, { pack }, { entity }) }

        assertEquals(setOf(MemberDocumentType.ID_SCAN), asked(MemberType.INDIVIDUAL))
        assertEquals(setOf(MemberDocumentType.MANDATE), asked(MemberType.JOINT))
        listOf(MemberType.GROUP, MemberType.CORPORATE).forEach {
            assertEquals(
                entity +
                    MemberDocumentType.MANDATE +
                    MemberDocumentType.REGISTRATION_CERTIFICATE,
                asked(it),
            )
        }
        assertEquals(
            listOf("member.document_required" to "MANDATE"),
            missingDocumentProblems(emptyList(), asked(MemberType.JOINT))
                .map { it.requirement.code to it.item },
        )
    }

    @Test
    fun `a fee above zero needs a proof of payment with its reference`() {
        val proof = MemberDocumentType.PROOF_OF_PAYMENT
        val bare = listOf(HeldDocument(proof, null, hasPaymentReference = false))
        val referenced = listOf(HeldDocument(proof, null, hasPaymentReference = true))

        assertEquals(emptyList(), paymentProblems(emptyList(), feeDue = false))
        assertEquals(
            listOf("member.payment_proof_required"),
            paymentProblems(emptyList(), feeDue = true).map { it.requirement.code },
        )
        assertEquals(
            listOf("member.payment_reference_required"),
            paymentProblems(bare, feeDue = true).map { it.requirement.code },
        )
        assertEquals(emptyList(), paymentProblems(bare + referenced, feeDue = true))
    }

    private fun born(date: LocalDate) = PersonFacts(date, true, true, true, true)

    private fun codes(person: PersonFacts) =
        personalProblems(person, today).map { it.requirement.code }

    private fun held(
        type: MemberDocumentType,
        expiresOn: LocalDate,
    ) = HeldDocument(type, expiresOn, hasPaymentReference = false)
}
