package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.application.change.MemberChangeActCommand
import com.finaxis.platform.member.application.change.RejectMemberChangeCommand
import com.finaxis.platform.member.application.query.MemberActor
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A reason for an act on an application must show something. */
class MemberReasonCommandTests {
    @Test
    fun `a reason of only blank or invisible characters is refused`() {
        listOf("", "   ", "\u00a0", "\u200b\u200d\ufeff", "\u2800\u3164", "a\u0000").forEach {
            val refused = assertFailsWith<InvalidOperationException> { command(it) }
            assertEquals(MemberErrors.REASON_REQUIRED, refused.code)
        }
    }

    @Test
    fun `a reason that shows something is kept`() {
        assertEquals("\u200bDuplicate", command("\u200bDuplicate").reason)
        assertEquals("\uD83D\uDC4E", command("\uD83D\uDC4E").reason)
    }

    @Test
    fun `a change rejection judges its reason by the same rule`() {
        assertFailsWith<InvalidOperationException> { rejection("\u200b\u2800") }
        assertEquals("\uD83D\uDC4E", rejection("\uD83D\uDC4E").reason)
    }

    private fun rejection(reason: String) =
        RejectMemberChangeCommand(
            MemberChangeActCommand(
                MemberActor(UUID.randomUUID(), UUID.randomUUID()),
                UUID.randomUUID(),
                UUID.randomUUID(),
                0,
            ),
            reason,
        )

    private fun command(reason: String) =
        MemberReasonCommand(
            MemberActor(UUID.randomUUID(), UUID.randomUUID()),
            UUID.randomUUID(),
            0,
            reason,
        )
}
