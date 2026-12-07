package com.finaxis.platform.architecture

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** [KotlinSourceText] tells code from comments and string literals as Kotlin does (#405). */
class KotlinSourceTextTests {
    @Test
    fun `a nested block comment is one comment, and the code after it is code`() {
        val source = "a /* x /* y */ z */ b"

        assertEquals("a b", KotlinSourceText.codeOnly(source).replace(Regex("\\s+"), " "))
    }

    @Test
    fun `comments and literals are blanked, offsets kept, and joined literals merged`() {
        val source = "f(\"one \" + \"\$x two\", 'c') // note\n/** doc */ g()"

        val code = KotlinSourceText.codeOnly(source)

        assertEquals(source.length, code.length)
        assertEquals("f( + , ) g()", code.replace(Regex("\\s+"), " "))
        assertEquals(listOf("one \$X two"), KotlinSourceText.stringLiterals(source).map { it.text })
        assertEquals(2, KotlinSourceText.lineOf(source, source.indexOf("g()")))
    }
}
