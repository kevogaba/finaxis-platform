package com.finaxis.platform.member.application.employer

import com.finaxis.platform.common.application.InvalidOperationException
import org.mockito.kotlin.mock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class EmployerChecksTests {
    private val checks = EmployerChecks(mock<EmployerStore>())

    @Test
    fun `codes are canonical, so one employer cannot be registered twice by spelling`() {
        listOf("co-1", " CO-1 ", "C O-1", "\uFF23\uFF2F-\uFF11", "CO-1\u00A0").forEach {
            assertEquals("CO-1", checks.code(it))
            assertEquals("CO-1", checks.checkOffCode(it))
        }
        assertNull(checks.checkOffCode(null))
        assertNull(checks.checkOffCode("\u00A0 "))
    }

    @Test
    fun `a code with other characters or too long is refused`() {
        listOf("", "-", "CO_1", "CO\u200B1", "A".repeat(41)).forEach {
            refused(EmployerErrors.VALUE_INVALID) { checks.code(it) }
        }
    }

    @Test
    fun `a name is trimmed and may not be blank, hidden or too long`() {
        assertEquals("Mlima Estates", checks.name("\u00A0Mlima Estates "))
        listOf("\u00A0", "\u3164", "a\u0000b", "a\u202Eb", "a".repeat(201)).forEach {
            refused(EmployerErrors.VALUE_INVALID) { checks.name(it) }
        }
    }

    @Test
    fun `a reason is required, visible and at most 500 characters`() {
        assertEquals("Unknown", checks.reason(" Unknown\u00A0"))
        listOf(null, "", "\u00A0\u00A0").forEach {
            refused(EmployerErrors.REASON_REQUIRED) { checks.reason(it) }
        }
        refused(EmployerErrors.REASON_TOO_LONG) { checks.reason("a".repeat(501)) }
        refused(EmployerErrors.VALUE_INVALID) { checks.reason("a\u200Bb") }
    }

    private fun refused(
        code: String,
        act: () -> Unit,
    ) {
        assertEquals(code, assertFailsWith<InvalidOperationException> { act() }.code)
    }
}
