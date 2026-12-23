package com.finaxis.platform.notifications.domain

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The closed placeholder substitution of the message templates (#536). */
class TemplateTextTests {
    private val allowed = setOf("member_name", "code")

    @Test
    fun `only the named placeholders are admitted`() {
        assertTrue(TemplateText.usesOnly("Dear {member_name}, {code}", allowed))
        assertTrue(TemplateText.usesOnly("No placeholder", allowed))
        listOf("{other}", "{member_name", "a } b", "\${member_name", "{ member_name }", "<#x {}>")
            .forEach { assertFalse(TemplateText.usesOnly(it, allowed), it) }
    }

    @Test
    fun `a value is substituted once and never read again`() {
        val rendered =
            TemplateText.render(
                "Dear {member_name}, {code}",
                mapOf("member_name" to "{code} \$1 \\", "code" to "42"),
            )

        assertEquals("Dear {code} \$1 \\, 42", rendered)
    }

    @Test
    fun `a missing value is refused without naming any other`() {
        val error =
            assertFailsWith<IllegalStateException> {
                TemplateText.render("{member_name} {code}", mapOf("member_name" to "Asha"))
            }

        assertEquals("No value for the placeholder code.", error.message)
    }
}
