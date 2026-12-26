package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberStatus
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KycReviewSecondPersonTests {
    private val organisation = UUID.randomUUID()
    private val submitter = UUID.randomUUID()
    private val member =
        mock<MemberRecord> {
            on { id } doReturn UUID.randomUUID()
            on { organisationId } doReturn organisation
            on { homeBranchId } doReturn UUID.randomUUID()
            on { status } doReturn MemberStatus.ACTIVE
        }
    private val review =
        mock<KycReview> {
            on { id } doReturn UUID.randomUUID()
            on { submittedBy } doReturn submitter
            on { status } doReturn KycReviewStatus.PENDING_APPROVAL
            on { dueOn } doReturn LocalDate.of(2045, 1, 1)
        }
    private val secondPerson = mock<KycReviewSecondPerson>()
    private val auditService = mock<AuditService>()
    private val lock = KycReviewLock(mock(), mock(), auditService, secondPerson)

    private fun ask(actor: UUID) =
        lock.requireSecondPerson(actor, KycReviewInHand(member, review), "member.x")

    @Test
    fun `a second person is no self-approval and reads no switch`() {
        assertFalse(ask(UUID.randomUUID()))

        verifyNoInteractions(secondPerson, auditService)
    }

    @Test
    fun `the submitter is refused and recorded while the switch is on`() {
        whenever(secondPerson.requiredBy(organisation)).thenReturn(true)

        val refusal = assertFailsWith<ForbiddenOperationException> { ask(submitter) }

        assertEquals(MemberErrors.KYC_REVIEW_CHECKER_IS_SUBMITTER, refusal.code)
        verify(auditService).recordIndependently(any())
    }

    @Test
    fun `with the switch off the submitter is a self-approval`() {
        whenever(secondPerson.requiredBy(organisation)).thenReturn(false)

        assertTrue(ask(submitter))

        verifyNoInteractions(auditService)
    }
}
