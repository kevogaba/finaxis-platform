package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.MemberRevisionStatus
import com.finaxis.platform.member.domain.MemberStatus
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemberChangeSecondPersonTests {
    private val organisation = UUID.randomUUID()
    private val proposer = UUID.randomUUID()
    private val member =
        mock<MemberRecord> {
            on { id } doReturn UUID.randomUUID()
            on { organisationId } doReturn organisation
            on { homeBranchId } doReturn UUID.randomUUID()
            on { status } doReturn MemberStatus.ACTIVE
        }
    private val revision =
        mock<MemberRevision> {
            on { id } doReturn UUID.randomUUID()
            on { proposedBy } doReturn proposer
            on { sections } doReturn listOf(ChangeSection.HOME_BRANCH)
            on { status } doReturn MemberRevisionStatus.PENDING
        }
    private val secondPerson = mock<MemberChangeSecondPerson>()
    private val auditService = mock<AuditService>()
    private val lock =
        MemberChangeLock(mock(), mock(), mock(), mock(), auditService, secondPerson)

    private fun ask(actor: UUID) =
        lock.requireSecondPerson(actor, ChangeInHand(member, revision), "member.x")

    @Test
    fun `a second person is no self-approval and reads no switch`() {
        assertFalse(ask(UUID.randomUUID()))

        verifyNoInteractions(secondPerson, auditService)
    }

    @Test
    fun `the proposer is refused and recorded while the switch is on`() {
        whenever(secondPerson.requiredBy(organisation)).thenReturn(true)

        val refusal = assertFailsWith<ForbiddenOperationException> { ask(proposer) }

        assertEquals(MemberErrors.CHANGE_CHECKER_IS_PROPOSER, refusal.code)
        verify(auditService).recordIndependently(any())
    }

    @Test
    fun `with the switch off the proposer is a self-approval`() {
        whenever(secondPerson.requiredBy(organisation)).thenReturn(false)

        assertTrue(ask(proposer))

        verifyNoInteractions(auditService)
    }
}
