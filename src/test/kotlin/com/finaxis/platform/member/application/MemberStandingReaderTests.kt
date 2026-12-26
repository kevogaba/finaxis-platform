package com.finaxis.platform.member.application

import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandingContributor
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.StandingReason
import com.finaxis.platform.member.application.kyc.KycReviewStore
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.VerificationStatus
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What a member's status, expiry dates and signatories say about them (#546). */
class MemberStandingReaderTests {
    private val organisation = UUID.randomUUID()
    private val memberId = UUID.randomUUID()
    private val today = LocalDate.parse("2027-03-10")

    private fun summary(
        status: MemberStatus = MemberStatus.ACTIVE,
        type: MemberType = MemberType.INDIVIDUAL,
        rule: MandateRule? = null,
    ) = MemberSummary(
        id = memberId,
        memberNumber = "1",
        memberType = type,
        status = status,
        homeBranchId = UUID.randomUUID(),
        displayName = "Test",
        rowVersion = 0,
        createdBy = null,
        createdAt = Instant.EPOCH,
        mandateRule = rule,
    )

    private fun identifier(expiresOn: LocalDate?) =
        StoredIdentifierIndex(
            UUID.randomUUID(),
            IdentifierType.NATIONAL_ID,
            byteArrayOf(1),
            expiresOn,
            VerificationStatus.VERIFIED,
        )

    private fun document(
        type: MemberDocumentType,
        expiresOn: LocalDate?,
    ) = MemberDocument(
        UUID.randomUUID(),
        type,
        UUID.randomUUID(),
        null,
        expiresOn,
        Instant.EPOCH,
    )

    private fun signatory(status: MemberStatus) =
        MemberSignatory(
            id = UUID.randomUUID(),
            signatoryMemberId = UUID.randomUUID(),
            role = "Chair",
            status = status,
            memberNumber = null,
            displayName = "Signer",
            homeBranchId = UUID.randomUUID(),
        )

    /** The date of the open review the next [standing] reads. */
    private var reviewDueOn: LocalDate? = null

    /** What other modules answer of the next [standing]. */
    private var contributors: List<MemberStandingContributor> = emptyList()

    private fun standing(
        member: MemberSummary = summary(),
        identifiers: List<StoredIdentifierIndex> = emptyList(),
        documents: List<MemberDocument> = emptyList(),
        signatories: List<MemberSignatory> = emptyList(),
        date: LocalDate? = today,
    ): MemberStanding {
        val members =
            mock<MemberStore> {
                on { findSummary(any(), any(), anyOrNull(), any()) } doReturn member
            }
        val dates =
            mock<MemberBusinessDateLookup> { on { currentBusinessDate(any()) } doReturn date }
        val signatoryStore =
            mock<MemberSignatoryStore> { on { current(any(), any()) } doReturn signatories }
        val identifierStore =
            mock<MemberIdentifierStore> {
                on { currentIndexes(any(), any()) } doReturn identifiers
            }
        val documentStore =
            mock<MemberDocumentStore> { on { current(any(), any()) } doReturn documents }
        val reviews =
            mock<KycReviewStore> { on { openDueOn(any(), any()) } doReturn reviewDueOn }
        val reader =
            MemberStandingReader(
                members,
                signatoryStore,
                identifierStore,
                documentStore,
                reviews,
                dates,
                contributors,
            )
        return assertNotNull(reader.of(organisation, memberId))
    }

    @Test
    fun `every status is published and only an active member is unrestricted`() {
        val notAdmitted =
            listOf(
                MemberStatus.DRAFT,
                MemberStatus.SUBMITTED,
                MemberStatus.UNDER_REVIEW,
                MemberStatus.APPROVED,
                MemberStatus.REJECTED,
                MemberStatus.WITHDRAWN,
            ).associateWith {
                MemberStandingStatus.NOT_ADMITTED to setOf(StandingReason.NOT_ACTIVE)
            }
        val admitted =
            mapOf(
                MemberStatus.ACTIVE to (MemberStandingStatus.ACTIVE to emptySet()),
                MemberStatus.DORMANT to
                    (
                        MemberStandingStatus.DORMANT to
                            setOf(StandingReason.NOT_ACTIVE, StandingReason.DORMANT)
                    ),
                MemberStatus.SUSPENDED to
                    (
                        MemberStandingStatus.SUSPENDED to
                            setOf(StandingReason.NOT_ACTIVE, StandingReason.SUSPENDED)
                    ),
                MemberStatus.EXITING to
                    (
                        MemberStandingStatus.EXITING to
                            setOf(StandingReason.NOT_ACTIVE, StandingReason.EXITING)
                    ),
                MemberStatus.EXITED to
                    (MemberStandingStatus.EXITED to setOf(StandingReason.NOT_ACTIVE)),
            )
        val expected = notAdmitted + admitted

        assertEquals(MemberStatus.entries.toSet(), expected.keys)
        expected.forEach { (status, answer) ->
            val standing = standing(summary(status))
            assertEquals(answer, standing.status to standing.restrictions, status.name)
            assertEquals(true, standing.kycCurrent)
            assertNull(standing.kycDueOn)
            assertNull(standing.mandate)
        }
    }

    @Test
    fun `an identity number expires the day after its date`() {
        fun current(expiresOn: LocalDate?) =
            standing(identifiers = listOf(identifier(expiresOn))).kycCurrent

        assertEquals(false, current(today.minusDays(1)))
        assertEquals(true, current(today))
        assertEquals(true, current(today.plusDays(1)))
        assertEquals(true, current(null))
        assertEquals(
            setOf(StandingReason.KYC_EXPIRED),
            standing(identifiers = listOf(identifier(today.minusDays(1)))).restrictions,
        )
    }

    @Test
    fun `a review is overdue the day after its date`() {
        val due = { on: LocalDate ->
            reviewDueOn = on
            standing()
        }

        assertEquals(false, due(today.minusDays(1)).kycCurrent)
        assertEquals(setOf(StandingReason.KYC_EXPIRED), due(today.minusDays(1)).restrictions)
        assertEquals(true, due(today).kycCurrent)
        assertEquals(true, due(today.plusDays(1)).kycCurrent)
        assertEquals(today.plusDays(1), due(today.plusDays(1)).kycDueOn)
    }

    @Test
    fun `only an identity, registration or mandate document counts towards KYC`() {
        val expired =
            MemberDocumentType.entries.filterNot {
                standing(documents = listOf(document(it, today.minusDays(1)))).kycCurrent
            }

        assertEquals(
            listOf(
                MemberDocumentType.ID_SCAN,
                MemberDocumentType.REGISTRATION_CERTIFICATE,
                MemberDocumentType.MANDATE,
            ),
            expired,
        )
        assertEquals(
            true,
            standing(documents = listOf(document(MemberDocumentType.ID_SCAN, today))).kycCurrent,
        )
    }

    @Test
    fun `with no business date KYC is not current`() {
        val standing = standing(date = null)

        assertEquals(false, standing.kycCurrent)
        assertEquals(setOf(StandingReason.KYC_EXPIRED), standing.restrictions)
    }

    @Test
    fun `too few signatories who can sign is a restriction, with the mandate`() {
        val group = summary(type = MemberType.GROUP, rule = MandateRule.ANY_TWO)
        val short =
            standing(
                group,
                signatories =
                    listOf(signatory(MemberStatus.ACTIVE), signatory(MemberStatus.SUSPENDED)),
            )
        assertEquals(setOf(StandingReason.SIGNATORIES_INSUFFICIENT), short.restrictions)
        assertEquals(1, assertNotNull(short.mandate).signatoryMemberIds.size)

        val enough =
            standing(
                group,
                signatories =
                    listOf(signatory(MemberStatus.ACTIVE), signatory(MemberStatus.DORMANT)),
            )
        assertEquals(emptySet(), enough.restrictions)
    }

    @Test
    fun `another module adds its reason to a member who is still one`() {
        val overdue = setOf(StandingReason.SHARE_BUILDUP_OVERDUE)
        contributors =
            listOf(
                MemberStandingContributor { _, _, _ -> emptySet() },
                MemberStandingContributor { _, _, _ -> overdue },
            )

        assertEquals(overdue, standing().restrictions)
        listOf(MemberStatus.SUBMITTED, MemberStatus.EXITED).forEach {
            assertEquals(setOf(StandingReason.NOT_ACTIVE), standing(summary(it)).restrictions)
        }
    }

    @Test
    fun `an unknown member has no standing`() {
        val members = mock<MemberStore>()
        val signatories = mock<MemberSignatoryStore>()
        val reader =
            MemberStandingReader(
                members,
                signatories,
                mock(),
                mock(),
                mock(),
                mock(),
                emptyList(),
            )

        assertNull(reader.of(organisation, memberId))
        verify(signatories, never()).current(any(), any())
    }
}
