package com.finaxis.platform.regulatory.seed

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The owner's sign-off record against the definition (#511, Task 5). The check is not circular.
 * The primary record is the ERD's own "The keys" table and its "Quoted clauses", which the test
 * reads and compares with [RegulatoryPackSeedV1]: each VERIFIED figure (commas removed), each W7
 * language, each identity fact the owner accepted (ADR 0060 Q15 as amended), each omitted key's
 * status word, and the instrument and regulation each VERIFIED citation names as quoted in the ERD.
 * The two lists in the ERD's "As built (#511)" section ("Seeded by V64" and "Not seeded by V64")
 * are generated from the definition, and this test checks them against it: the values in canonical
 * JSON, the citations exactly, and the omitted reasons byte for byte (an ERD line wrapped at a
 * space is joined back with one space).
 *
 * The ERD's status words are compared with the definition's status words only; a cell's extra
 * text (a figure, a parenthesised note) is not a claim this test makes about the reason.
 */
class RegulatoryPackSeedDocumentationTests {
    private val mapper = ObjectMapper()
    private val erd: List<String> by lazy { File(ERD_PATH).readLines() }

    /** A value or omission as the ERD's sign-off list states it. */
    private data class ListedParameter(
        val pack: String,
        val key: String,
        val value: String,
        val citation: String,
        val evidence: String,
    )

    /** A key left out as the ERD's not-seeded list states it. */
    private data class ListedOmission(
        val pack: String,
        val key: String,
        val status: String,
        val reason: String,
    )

    @Test
    fun `the ERD's key table lists the nineteen catalogue keys once each, in four pack columns`() {
        assertTrue(KEYS_HEADER in block(KEYS_HEADING), "the table's header is as expected")
        val rows = keyRows
        assertEquals(19, rows.size)
        assertEquals(RegulatoryParameterCatalog.keys(), rows.keys)
    }

    @Test
    fun `each VERIFIED figure and its quoted instrument match the ERD's table`() {
        RegulatoryPackSeedV1.packs.forEach { pack ->
            pack.parameters.filter { it.evidence == SeedEvidence.VERIFIED }.forEach { p ->
                val cell = cell(pack, p.key)
                val match =
                    requireNotNull(VERIFIED_CELL.matchEntire(cell)) {
                        "${pack.packCode} ${p.key}: not VERIFIED in the ERD: $cell"
                    }
                val figure = match.groupValues[1].replace(",", "")
                assertEquals(displayValue(p), figure, "${pack.packCode} ${p.key}: the figure")
                val clause = match.groupValues[2].substringBefore("; ")
                assertEquals(shortCitation(p.citation), clause, "${pack.packCode} ${p.key}: cited")
            }
        }
    }

    @Test
    fun `each owner-decided language matches the ERD's W7 cell`() {
        RegulatoryPackSeedV1.packs.forEach { pack ->
            pack.parameters.filter { it.evidence == SeedEvidence.OWNER_DECISION }.forEach { p ->
                val match =
                    requireNotNull(W7_CELL.matchEntire(cell(pack, p.key))) {
                        "${pack.packCode} ${p.key}: not a W7 cell"
                    }
                assertEquals(displayValue(p), match.groupValues[1], "${pack.packCode} ${p.key}")
            }
        }
    }

    @Test
    fun `each owner-accepted identity fact matches the ERD's cell, which records the acceptance`() {
        RegulatoryPackSeedV1.packs.forEach { pack ->
            val accepted = SeedEvidence.OWNER_ACCEPTED_STANDARD
            pack.parameters.filter { it.evidence == accepted }.forEach { p ->
                val match =
                    requireNotNull(OWNER_ACCEPTED_CELL.matchEntire(cell(pack, p.key))) {
                        "${pack.packCode} ${p.key}: not an owner-accepted cell in the ERD"
                    }
                assertEquals(displayValue(p), match.groupValues[1], "${pack.packCode} ${p.key}")
            }
        }
        val identityKeys =
            RegulatoryPackSeedV1.packs
                .flatMap { pack ->
                    pack.parameters.filter { it.evidence == SeedEvidence.OWNER_ACCEPTED_STANDARD }
                }.map { it.key }
                .toSet()
        assertEquals(setOf("market_currency", "market_timezone"), identityKeys)
    }

    @Test
    fun `each key a pack omits carries the ERD's status word, and each key is seeded or omitted`() {
        RegulatoryPackSeedV1.packs.forEach { pack ->
            val seeded = pack.parameters.map { it.key }
            val omitted = pack.omitted.map { it.key }
            assertEquals(
                RegulatoryParameterCatalog.keys(),
                (seeded + omitted).toSet(),
                pack.packCode,
            )
            assertEquals(seeded.size + omitted.size, (seeded + omitted).size, pack.packCode)
            pack.omitted.forEach { o ->
                val match =
                    requireNotNull(STATUS_CELL.find(cell(pack, o.key))) {
                        "${pack.packCode} ${o.key}: no status word"
                    }
                assertEquals(o.erdStatus.name, match.groupValues[1], "${pack.packCode} ${o.key}")
            }
        }
    }

    @Test
    fun `every VERIFIED citation is quoted in the ERD under its own instrument`() {
        val body = block(QUOTES_HEADING)
        val split = body.indexOfFirst { it.startsWith("LN 82 (") }
        assertTrue(split > 0, "the quoted clauses name the LN 82 part")
        val clauses =
            mapOf(
                GN_675 to clauseNumbers(body.take(split)),
                LN_82 to clauseNumbers(body.drop(split)),
            )
        RegulatoryPackSeedV1.packs.forEach { pack ->
            pack.parameters.filter { it.evidence == SeedEvidence.VERIFIED }.forEach { p ->
                val instrument = p.citation.substringBefore(" of ")
                assertEquals(expectedInstrument(pack), instrument, "${pack.packCode} ${p.key}")
                val regulation = REG_IN_CITATION.find(p.citation)!!.groupValues[1]
                assertTrue(regulation in clauses.getValue(instrument), "${p.citation} is quoted")
            }
        }
    }

    @Test
    fun `the ERD's sign-off list is the definition's seeded values, in order`() {
        assertEquals(expectedParameters(), listedParameters())
    }

    @Test
    fun `the ERD's not-seeded list is the definition's omissions, reasons byte for byte`() {
        assertEquals(expectedOmissions(), listedOmissions())
    }

    /** The one table row of [key] in [pack]'s column, as the ERD writes it. */
    private fun cell(
        pack: SeedPack,
        key: String,
    ): String = keyRows.getValue(key).getValue(COLUMNS.getValue(pack.packCode))

    /** The body of an ERD section: the lines after its heading, up to the next `##` heading. */
    private fun block(heading: String): List<String> {
        val start = erd.indexOf(heading)
        require(start >= 0) { "the ERD has no heading $heading" }
        val rest = erd.drop(start + 1)
        val end = rest.indexOfFirst { it.startsWith("## ") || it.startsWith("### ") }
        return if (end < 0) rest else rest.take(end)
    }

    /** The ERD's "The keys" rows: key to its pack column cells (TZ A, TZ B, DT, NWDT). */
    private val keyRows: Map<String, Map<String, String>> by lazy {
        block(KEYS_HEADING)
            .filter { it.startsWith("| `") }
            .associate { line ->
                val cells =
                    line
                        .split("|")
                        .drop(1)
                        .dropLast(1)
                        .map { it.trim() }
                val byColumn = PACK_COLUMNS.zip(cells.subList(3, 7)).toMap()
                cells[0].trim('`') to byColumn
            }
    }

    private fun listedParameters(): List<ListedParameter> {
        val body = block(SEEDED_HEADING)
        val rows = mutableListOf<ListedParameter>()
        var pack = ""
        body.forEachIndexed { i, line ->
            PACK_HEADING.matchEntire(line)?.let { pack = it.groupValues[1] }
            ITEM_HEADING.matchEntire(line)?.let { item ->
                val detail =
                    requireNotNull(SEEDED_DETAIL.matchEntire(body[i + 1])) {
                        "no detail line under ${item.groupValues[1]}"
                    }
                rows +=
                    ListedParameter(
                        pack,
                        item.groupValues[1],
                        detail.groupValues[1],
                        detail.groupValues[2],
                        detail.groupValues[3],
                    )
            }
        }
        return rows
    }

    private fun listedOmissions(): List<ListedOmission> {
        val rows = mutableListOf<ListedOmission>()
        var pack = ""
        var key: String? = null
        var status = ""
        val reason = mutableListOf<String>()

        fun commit() {
            key?.let { rows += ListedOmission(pack, it, status, reason.joinToString(" ")) }
            key = null
            reason.clear()
        }
        block(NOT_SEEDED_HEADING).forEach { line ->
            val item = OMISSION_HEADING.matchEntire(line)
            val heading = PACK_HEADING.matchEntire(line)
            when {
                heading != null -> {
                    commit()
                    pack = heading.groupValues[1]
                }

                item != null -> {
                    commit()
                    key = item.groupValues[1]
                    status = item.groupValues[2]
                }

                key != null && line.startsWith("  ") -> {
                    reason += line.trim()
                }

                line.isBlank() -> {
                    commit()
                }
            }
        }
        commit()
        return rows
    }

    private fun expectedParameters(): List<ListedParameter> =
        RegulatoryPackSeedV1.packs.flatMap { pack ->
            pack.parameters.map {
                ListedParameter(
                    pack.packCode,
                    it.key,
                    it.canonicalValueJson,
                    it.citation,
                    it.evidence.name,
                )
            }
        }

    private fun expectedOmissions(): List<ListedOmission> =
        RegulatoryPackSeedV1.packs.flatMap { pack ->
            pack.omitted.map { ListedOmission(pack.packCode, it.key, it.erdStatus.name, it.reason) }
        }

    /** The value as the ERD writes it: a language list in brackets, an amount, or the text. */
    private fun displayValue(p: SeedParameter): String {
        val node = mapper.readTree(p.canonicalValueJson)
        return when (p.valueType) {
            RegulatoryParameterValueType.LANGUAGE_LIST -> {
                node.map { it.asText() }.joinToString(", ", "[", "]")
            }

            RegulatoryParameterValueType.MONEY -> {
                node.get("amount").asText()
            }

            else -> {
                node.asText()
            }
        }
    }

    /**
     * A citation as the ERD's cells write it: `GN 675 of 2019, reg 18(1)` is written
     * `GN 675 reg 18(1)`.
     */
    private fun shortCitation(citation: String): String =
        citation.replace(Regex(" of \\d{4}, reg "), " reg ")

    private fun expectedInstrument(pack: SeedPack): String =
        when (pack.marketCode) {
            "TZ" -> GN_675
            else -> LN_82
        }

    /** The regulation numbers quoted in one instrument's part: `18(1)`, `11(1)`. */
    private fun clauseNumbers(lines: List<String>): Set<String> =
        lines.mapNotNull { CLAUSE.matchEntire(it)?.groupValues?.get(1) }.toSet()

    private companion object {
        const val ERD_PATH = "docs/database/regulatory-erd.md"
        const val KEYS_HEADING = "### The keys"
        const val QUOTES_HEADING = "### Quoted clauses (`VERIFIED` rows)"
        const val SEEDED_HEADING = "### Seeded by V64 (sign-off table)"
        const val NOT_SEEDED_HEADING = "### Not seeded by V64"
        const val KEYS_HEADER = "| Key | Type | Unit | TZ A | TZ B | DT | NWDT |"
        const val GN_675 = "GN 675"
        const val LN_82 = "LN 82"
        val PACK_COLUMNS = listOf("TZ A", "TZ B", "DT", "NWDT")
        val COLUMNS =
            mapOf(
                "TZ-TCDC-TIER3A" to "TZ A",
                "TZ-TCDC-TIER3B" to "TZ B",
                "KE-SASRA-DT" to "DT",
                "KE-SASRA-NWDT" to "NWDT",
            )
        val VERIFIED_CELL = Regex("^`([^`]+)` VERIFIED \\((.+)\\)$")
        val W7_CELL = Regex("^`([^`]+)` \\(owner, W7\\)$")
        val OWNER_ACCEPTED_CELL = Regex("^`([^`]+)` VERIFIED \\(owner, #511 O1\\)$")
        val STATUS_CELL = Regex("^(?:`[^`]*` )?(GAP|UNVERIFIED)(?: |$)")
        val REG_IN_CITATION = Regex("reg (\\d+\\(\\d+\\))")
        val CLAUSE = Regex("^- Reg (\\d+\\(\\d+\\)):.*")
        val PACK_HEADING = Regex("^#### `([A-Z0-9-]+)`$")
        val ITEM_HEADING = Regex("^- `([a-z_]+)`$")
        val SEEDED_DETAIL = Regex("^  value `(.+)`; citation `(.+)`; ([A-Z0-9_]+)$")
        val OMISSION_HEADING = Regex("^- `([a-z_]+)`: (GAP|UNVERIFIED)$")
    }
}
