package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** What counts as a stated reason. */
class StatedReasonTests {
    @Test
    fun `a reason shown only by a character outside the basic plane is stated`() {
        requireStatedReason("\uD83D\uDE00")
    }

    @Test
    fun `a reason that shows nothing is refused`() {
        listOf("", " \u00A0", "\u200B", "\u3164", "\uD800", "\uDB40\uDC01", "a\u0000").forEach {
            assertFailsWith<InvalidOperationException>(it) { requireStatedReason(it) }
        }
    }
}
