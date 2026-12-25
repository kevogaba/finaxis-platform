package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.GuarantorCheck
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.StandingReason
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.MemberSummary
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The eligibility rule and the expiry instant (#548). */
class GuarantorEligibilityServiceTests {
    private val organisation = UUID.randomUUID()
    private val member = UUID.randomUUID()

    @Test
    fun `an individual with no restriction and nothing held against them may guarantee`() {
        val result = checkNotNull(service(MemberType.INDIVIDUAL).check(organisation, member))

        assertTrue(result.eligible)
    }

    @Test
    fun `each restriction, another member type and a product's code are reasons`() {
        val result =
            checkNotNull(
                service(
                    MemberType.GROUP,
                    setOf(StandingReason.KYC_EXPIRED),
                    GuarantorCheck { _, _ -> setOf("LOAN_IN_ARREARS") },
                ).check(organisation, member),
            )

        assertFalse(result.eligible)
        assertEquals(setOf("KYC_EXPIRED", "NOT_INDIVIDUAL", "LOAN_IN_ARREARS"), result.reasons)
    }

    @Test
    fun `an unknown member has no answer`() {
        val standings = mock<MemberStandings>()

        val service = GuarantorEligibilityService(standings, mock(), emptyList())

        assertNull(service.check(organisation, member))
    }

    @Test
    fun `a request is expired from its expiry instant on`() {
        val expiry = Instant.parse("2045-01-16T10:00:00Z")
        val record = record(expiry)

        assertFalse(record.expiredAt(expiry.minusMillis(1)))
        assertEquals(AcknowledgementStatus.EXPIRED, record.viewAt(expiry).status)
    }

    private fun service(
        type: MemberType,
        restrictions: Set<StandingReason> = emptySet(),
        vararg checks: GuarantorCheck,
    ): GuarantorEligibilityService {
        val standing =
            MemberStanding(
                memberId = member,
                status = MemberStandingStatus.ACTIVE,
                kycCurrent = true,
                kycDueOn = null,
                restrictions = restrictions,
                mandate = null,
            )
        val standings =
            mock<MemberStandings> { on { of(any(), any()) } doReturn standing }
        val summary = mock<MemberSummary> { on { memberType } doReturn type }
        val members =
            mock<MemberStore> {
                on { findSummary(any(), any(), anyOrNull(), any()) } doReturn summary
            }
        return GuarantorEligibilityService(standings, members, checks.toList())
    }

    private fun record(expiresAt: Instant) =
        AcknowledgementRecord(
            id = UUID.randomUUID(),
            organisationId = organisation,
            memberId = member,
            purpose = AcknowledgementPurpose.GUARANTEE,
            subjectRef = UUID.randomUUID(),
            status = AcknowledgementStatus.PENDING,
            expiresAt = expiresAt,
            method = null,
            signedFormDocumentId = null,
            requestedBy = null,
            requestedAt = expiresAt.minusSeconds(60),
            recordedBy = null,
            recordedAt = null,
            confirmedBy = null,
            confirmedAt = null,
            decidedAt = null,
            rowVersion = 0,
        )
}
