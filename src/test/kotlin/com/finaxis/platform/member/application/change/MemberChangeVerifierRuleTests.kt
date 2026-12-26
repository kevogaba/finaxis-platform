package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.member.application.ApplicationDecision
import com.finaxis.platform.member.application.ApplicationSecondPerson
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberImporterExclusion
import com.finaxis.platform.member.application.MemberRecord
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemberChangeVerifierRuleTests {
    private val organisation = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val member =
        mock<MemberRecord> { on { organisationId } doReturn organisation }
    private val identity = mock<ApplicationSecondPerson>()
    private val importers = mock<MemberImporterExclusion>()
    private val rule = MemberChangeVerifierRule(identity, importers)
    private var denials = 0

    private fun identityRequired(value: Boolean) =
        whenever(identity.requiredBy(organisation, ApplicationDecision.IDENTITY)).thenReturn(value)

    private fun ask(ownChange: Boolean) =
        rule.requireMayVerify(actor, member, ownChange) { denials++ }

    @Test
    fun `an own change is refused while the identity switch is on`() {
        identityRequired(true)

        val refusal = assertFailsWith<ForbiddenOperationException> { ask(ownChange = true) }

        assertEquals(MemberErrors.VERIFIER_IS_MAKER, refusal.code)
        assertEquals(1, denials)
        verifyNoInteractions(importers)
    }

    @Test
    fun `with the identity switch off an own change still passes the importer rule`() {
        identityRequired(false)
        whenever(importers.requireNotImporter(eq(actor), eq(member), any())).thenReturn(false)
        assertFalse(ask(ownChange = true))

        whenever(importers.requireNotImporter(eq(actor), eq(member), any()))
            .thenThrow(ForbiddenOperationException(MemberErrors.VERIFIER_IS_MAKER, "No"))
        assertFailsWith<ForbiddenOperationException> { ask(ownChange = true) }
    }

    @Test
    fun `another person's change never reads the identity switch`() {
        whenever(importers.requireNotImporter(eq(actor), eq(member), any())).thenReturn(true)

        assertTrue(ask(ownChange = false))

        verifyNoInteractions(identity)
    }
}
