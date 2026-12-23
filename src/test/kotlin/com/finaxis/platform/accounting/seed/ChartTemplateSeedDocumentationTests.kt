package com.finaxis.platform.accounting.seed

import com.finaxis.platform.accounting.seed.ChartTemplateSeedV1.Account
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The ERD's "As built (#525)" tables against the seeded definition, inferred marks included. */
class ChartTemplateSeedDocumentationTests {
    private val section: List<String> by lazy {
        File("docs/database/accounting-erd.md")
            .readLines()
            .dropWhile { !it.startsWith(HEADING) }
            .drop(1)
            .takeWhile { !it.startsWith("## ") && !it.startsWith("### ") }
    }

    @Test
    fun `the reporting line table equals the definition`() {
        val expected =
            ChartTemplateSeedV1.lines.map {
                listOf(it.sortOrder.toString(), it.scheme, it.section ?: "-", "`${it.code}`") +
                    listOf(it.labelEn, it.labelSw) + it.citations
            }
        assertEquals(expected, table(0))
    }

    @Test
    fun `the Tanzanian chart table equals the definition`() {
        assertEquals(chart("TZ"), table(1))
    }

    @Test
    fun `the Kenyan chart table equals the definition`() {
        assertEquals(chart("KE"), table(2))
    }

    private fun chart(market: String): List<List<String>> {
        val accounts = ChartTemplateSeedV1.accountsOf(market)
        val byCode = accounts.associateBy { it.code }
        return accounts.map { account ->
            val depth = generateSequence(account) { a -> a.parent?.let(byCode::getValue) }
            listOf(
                "`${account.code}`",
                depth.count().toString(),
                account.parent?.let { "`$it`" } ?: "-",
            ) + account.names.values +
                listOf(
                    account.accountClass,
                    account.usage,
                    if (account.contra) "**yes**" else "no",
                    if (account.manual) "yes" else "no",
                    if (account.monetary) "yes" else "no",
                    special(account),
                    account.cashFlow.orEmpty(),
                    account.equityComponent.orEmpty(),
                    account.source,
                )
        }
    }

    private fun special(account: Account) =
        listOfNotNull(
            account.control?.let { "control `$it`" },
            account.designation?.let { "`$it`" },
            account.watch?.let { "watch `$it`" },
        ).joinToString(" ")

    /** The body rows of the [index]th table of the section, each a list of its cells. */
    private fun table(index: Int): List<List<String>> {
        val tables = mutableListOf<MutableList<List<String>>>()
        var inTable = false
        section.forEach { line ->
            val row = line.startsWith("|")
            if (row && !inTable) tables += mutableListOf<List<String>>()
            if (row) {
                tables.last() +=
                    line
                        .split('|')
                        .drop(1)
                        .dropLast(1)
                        .map { it.trim() }
            }
            inTable = row
        }
        return tables[index].drop(HEADER_ROWS)
    }

    private companion object {
        const val HEADING = "### As built (#525)"
        const val HEADER_ROWS = 2
    }
}
