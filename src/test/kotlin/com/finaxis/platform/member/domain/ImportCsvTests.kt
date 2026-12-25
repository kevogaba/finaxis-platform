package com.finaxis.platform.member.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/** The CSV reader of the member import (#549). */
class ImportCsvTests {
    @Test
    fun `reads quoted cells, both line endings and a byte-order mark`() {
        val text = "\uFEFFa,\"b,\r\nc\",\"say \"\"hi\"\"\"\r\nd,,\n\ne,"

        // The blank third record is counted and not handed over.
        assertEquals(
            listOf(
                1 to listOf("a", "b,\r\nc", "say \"hi\""),
                2 to listOf("d", "", ""),
                4 to listOf("e", ""),
            ),
            records(text),
        )
    }

    @Test
    fun `refuses a stray quote, text after a quote and an unclosed quote by record`() {
        listOf("ok\na\"b", "ok\n\"a\"b", "ok\n\"a").forEach { text ->
            assertEquals(2, assertThrows<MalformedCsvException> { records(text) }.row)
        }
    }

    private fun records(text: String): List<Pair<Int, List<String>>> {
        val records = mutableListOf<Pair<Int, List<String>>>()
        ImportCsv.parse(text) { number, cells -> records += number to cells }
        return records
    }
}
