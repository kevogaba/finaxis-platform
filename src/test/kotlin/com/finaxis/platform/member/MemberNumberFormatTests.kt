package com.finaxis.platform.member

import com.finaxis.platform.common.application.InvalidOperationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MemberNumberFormatTests {
    @Test
    fun `renders the prefix, the branch code and the padded number`() {
        assertEquals("000007", format().render(7))
        assertEquals("M/000007", format(prefix = "M/").render(7))
        assertEquals("MHQ-007", format(prefix = "M", branchCode = "HQ", padding = 3).render(7))
        assertEquals("1234", format(padding = 2).render(1234))
    }

    @Test
    fun `parse reads back exactly what render writes, branch codes with hyphens and digits too`() {
        val formats =
            listOf(
                format(),
                format(prefix = "A-1", padding = 1),
                format(branchCode = "B-01"),
                format(prefix = "9", branchCode = "12-34", padding = 12),
            )
        for (format in formats) {
            for (number in listOf(1L, 7L, 10_000_000L, 999_999_999_999L)) {
                assertEquals(number, format.parse(format.render(number)), "$format $number")
            }
        }
    }

    @Test
    fun `parse reads nothing that render would write differently`() {
        val format = format(prefix = "M", branchCode = "HQ", padding = 4)
        listOf(
            "MHQ-7", // short padding
            "MHQ-00007", // long padding
            "HQ-0007", // no prefix
            "MBR-0007", // another branch
            "MHQ-000A",
            "MHQ-",
            "MHQ-0000",
            "MHQ--007",
            "MHQ-1234567890123", // thirteen digits
            "MHQ-١٢٣٤", // non-ASCII digits
        ).forEach { assertNull(format.parse(it), it) }
    }

    @Test
    fun `a number outside twelve digits or forty characters is refused`() {
        assertFailsWith<InvalidOperationException> { format().render(0) }
        assertFailsWith<InvalidOperationException> { format().render(1_000_000_000_000) }
        val long = format(prefix = "ABCDEF", branchCode = "B".repeat(27), padding = 6)
        assertEquals(40, long.render(1).length)
        assertFailsWith<InvalidOperationException> { long.render(10_000_000) }
        assertNull(long.parse("x".repeat(41)))
    }

    private fun format(
        prefix: String? = null,
        branchCode: String? = null,
        padding: Int = 6,
    ) = MemberNumberFormat(prefix, branchCode, padding)
}
