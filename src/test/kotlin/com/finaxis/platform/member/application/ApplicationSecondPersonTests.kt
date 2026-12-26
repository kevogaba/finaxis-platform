package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberStatus
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApplicationSecondPersonTests {
    private val organisation = UUID.randomUUID()
    private val captor = UUID.randomUUID()
    private val submitter = UUID.randomUUID()
    private val member =
        mock<MemberRecord> {
            on { id } doReturn UUID.randomUUID()
            on { organisationId } doReturn organisation
            on { createdBy } doReturn captor
            on { homeBranchId } doReturn UUID.randomUUID()
            on { status } doReturn MemberStatus.SUBMITTED
        }
    private val verifications =
        mock<IdentityVerificationStore> {
            on { hasSubmitted(any(), any(), eq(submitter)) } doReturn true
        }
    private val switches = mock<MakerCheckerSwitches>()
    private val identity = IdentityVerificationSwitch()
    private val applicationSwitch = MemberApplicationSwitch()
    private val auditService = mock<AuditService>()
    private val lock =
        MemberApplicationLock(
            mock(),
            verifications,
            auditService,
            ApplicationSecondPerson(switches, identity, applicationSwitch),
        )

    private fun required(
        switch: MakerCheckerSwitch,
        value: Boolean,
    ) = whenever(switches.requiresSecondPerson(organisation, switch)).thenReturn(value)

    private fun ask(
        actor: UUID,
        decision: ApplicationDecision,
    ) = lock.requireSecondPerson(MemberActor(actor, organisation), member, "member.x", decision)

    @Test
    fun `a second person is never a self-approval and reads no switch`() {
        ApplicationDecision.entries.forEach { assertFalse(ask(UUID.randomUUID(), it)) }

        verifyNoInteractions(switches, auditService)
    }

    @Test
    fun `the captor and a past submitter are refused while the switch is on`() {
        required(identity, true)
        required(applicationSwitch, true)

        listOf(captor, submitter).forEach { actor ->
            ApplicationDecision.entries.forEach { decision ->
                val refusal =
                    assertFailsWith<ForbiddenOperationException> { ask(actor, decision) }
                assertEquals(decision.refusalCode, refusal.code)
            }
        }
        verify(auditService, times(4)).recordIndependently(any())
    }

    @Test
    fun `each decision reads only its own switch`() {
        required(identity, false)
        required(applicationSwitch, true)

        assertTrue(ask(captor, ApplicationDecision.IDENTITY))
        assertTrue(ask(submitter, ApplicationDecision.IDENTITY))
        assertFailsWith<ForbiddenOperationException> {
            ask(captor, ApplicationDecision.APPLICATION)
        }

        required(identity, true)
        required(applicationSwitch, false)
        assertTrue(ask(captor, ApplicationDecision.APPLICATION))
        assertFailsWith<ForbiddenOperationException> {
            ask(captor, ApplicationDecision.IDENTITY)
        }
    }
}
