package com.finaxis.platform.accounting.seed

/**
 * What `V75` seeds (#525): the templates and reporting lines of the four packs, as data. The rows
 * are in `accounting/seed/chart-template-v1-*.psv`; the ERD's "As built (#525)" section is pinned
 * to them by [ChartTemplateSeedDocumentationTests], and the migrated database by
 * [ChartTemplateSeedMigrationIntegrationTests].
 */
object ChartTemplateSeedV1 {
    const val TEMPLATE_CODE = "SACCO-GENERIC"
    const val TEMPLATE_NAME = "Generic SACCO chart (provisional)"
    const val EFFECTIVE_FROM = "2026-01-01"

    /** One account of a market's template; [source] says where its code and name come from. */
    data class Account(
        val market: String,
        val code: String,
        val parent: String?,
        val names: Map<String, String>,
        val accountClass: String,
        val usage: String,
        val contra: Boolean,
        val manual: Boolean,
        val monetary: Boolean,
        val control: String?,
        val designation: String?,
        val watch: String?,
        val cashFlow: String?,
        val equityComponent: String?,
        val source: String,
        val sortOrder: Int,
    ) {
        /** The `classifications` object of the template row, by scheme. */
        val classifications: Map<String, String>
            get() =
                listOfNotNull(
                    cashFlow?.let { "CASH_FLOW" to it },
                    equityComponent?.let { "EQUITY_COMPONENT" to it },
                ).toMap()
    }

    /** A reporting line; [citations] are for TZ, KE-SASRA-NWDT and KE-SASRA-DT, in that order. */
    data class Line(
        val sortOrder: Int,
        val scheme: String,
        val section: String?,
        val code: String,
        val labelEn: String,
        val labelSw: String,
        val citations: List<String>,
    )

    /** A seeded pack and the market whose chart it takes. */
    data class Pack(
        val code: String,
        val market: String,
    ) {
        val languages: List<String>
            get() = if (market == "TZ") listOf("en", "sw") else listOf("en")
    }

    val packs =
        listOf(
            Pack("TZ-TCDC-TIER3A", "TZ"),
            Pack("TZ-TCDC-TIER3B", "TZ"),
            Pack("KE-SASRA-DT", "KE"),
            Pack("KE-SASRA-NWDT", "KE"),
        )

    val accounts: List<Account> by lazy {
        rows("accounts")
            .groupBy { it[0] }
            .values
            .flatMap { market -> market.mapIndexed { index, row -> account(row, index) } }
    }

    val lines: List<Line> by lazy {
        rows("lines").map {
            Line(
                sortOrder = it[0].toInt(),
                scheme = it[1],
                section = it[2].ifEmpty { null },
                code = it[3],
                labelEn = it[4],
                labelSw = it[5],
                citations = it.subList(6, 9),
            )
        }
    }

    fun accountsOf(market: String): List<Account> = accounts.filter { it.market == market }

    /** The labels of [line] in the languages of [pack]. */
    fun labels(
        pack: Pack,
        line: Line,
    ): Map<String, String> =
        pack.languages.associateWith { if (it == "sw") line.labelSw else line.labelEn }

    private fun account(
        row: List<String>,
        index: Int,
    ) = Account(
        market = row[0],
        code = row[1],
        parent = row[2].ifEmpty { null },
        names =
            listOf("en" to row[3], "sw" to row[4])
                .filter { it.second.isNotEmpty() }
                .toMap(),
        accountClass = row[5],
        usage = row[6],
        contra = row[7] == "yes",
        manual = row[8] == "yes",
        monetary = row[9] == "yes",
        control = row[10].ifEmpty { null },
        designation = row[11].ifEmpty { null },
        watch = row[12].ifEmpty { null },
        cashFlow = row[13].ifEmpty { null },
        equityComponent = row[14].ifEmpty { null },
        source = row[15],
        sortOrder = (index + 1) * SORT_STEP,
    )

    private fun rows(name: String): List<List<String>> {
        val path = "/accounting/seed/chart-template-v1-$name.psv"
        return checkNotNull(javaClass.getResource(path)) { "missing $path" }
            .readText()
            .lineSequence()
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { it.split('|') }
            .toList()
    }

    private const val SORT_STEP = 10
}
