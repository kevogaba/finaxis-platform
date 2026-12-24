package com.finaxis.platform.member.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FreeTextTests {
    @Test
    fun `no-break and other blanks are trimmed`() {
        assertEquals("Mlima", FreeText.trim("\u00A0\u2007Mlima\u3000\u3164"))
        assertEquals("", FreeText.trim("\u00A0\u202F "))
    }

    @Test
    fun `control and format characters are not clean`() {
        assertTrue(FreeText.isClean("Mlima & Sons (K) \u00E9"))
        listOf("a\u0000", "a\nb", "a\u200Bb", "a\u202Eb", "a\u2028b").forEach {
            assertFalse(FreeText.isClean(it))
        }
    }
}
