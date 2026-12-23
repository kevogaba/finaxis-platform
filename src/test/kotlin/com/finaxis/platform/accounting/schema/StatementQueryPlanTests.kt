package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.adapter.outbound.persistence.JooqStatementMovementQueries
import com.finaxis.platform.jooq.tables.references.BRANCH
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertTrue

/**
 * The plan of the classified statements' class read (#526) over the ledger volume of
 * [LedgerVolumeFixture]: it stays inside the window, whatever the history.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class StatementQueryPlanTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
) {
    @Test
    fun `the movement classes come off the header index, tenant-wide and by branch`() {
        val organisationId = LedgerVolumeFixture(dsl, database.ownerDsl).seed()
        val branchId =
            dsl
                .select(BRANCH.ID)
                .from(BRANCH)
                .where(BRANCH.ORGANISATION_ID.eq(organisationId))
                .and(BRANCH.BRANCH_CODE.eq("B001"))
                .fetchOne(BRANCH.ID)!!
        val queries = JooqStatementMovementQueries(dsl)
        val from = LedgerVolumeFixture.START.plusMonths(6)
        val to = from.plusMonths(1).minusDays(1)
        // And a year, the normal request (the comparative reads a second one).
        val yearEnd = from.plusYears(1).minusDays(1)
        // A share of the year's journals made classed ones, so the line probes are measured too.
        classEveryFiftieth(organisationId, "STANDARD" to "REVALUATION", from, yearEnd)
        try {
            listOf(
                Budget(null, to, MONTH_BUDGET),
                Budget(branchId, to, BRANCH_MONTH_BUDGET),
                Budget(null, yearEnd, YEAR_BUDGET),
                Budget(branchId, yearEnd, BRANCH_YEAR_BUDGET),
            ).forEach { (branch, until, budget) ->
                val query = queries.movementsByClassQuery(organisationId, branch, from, until)
                val plan = explain(dsl.renderInlined(query).replace("\"public\".", ""))

                assertPlan(plan, budget)
                // A year here is half the ledger, where reading the headers in full is the
                // cheaper plan; the month shows the window is served by its index.
                if (until == to) assertOffHeaderIndex(plan)
            }
        } finally {
            classEveryFiftieth(organisationId, "REVALUATION" to "STANDARD", from, yearEnd)
        }
    }

    private data class Budget(
        val branchId: UUID?,
        val toDate: LocalDate,
        val blocks: Int,
    )

    private fun blocksOf(plan: JsonNode) =
        plan["Shared Hit Blocks"].asInt() + plan["Shared Read Blocks"].asInt()

    private fun assertPlan(
        plan: JsonNode,
        budget: Int,
    ) {
        val shown = plan.toPrettyString()
        assertTrue(
            nodes(plan).none { it.isSequentialScanOf("journal_line") },
            "a sequential scan of the journal lines in\n$shown",
        )
        assertTrue(plan["Actual Rows"].asInt() > 0, "classed journals were read")
        val blocks = blocksOf(plan)
        assertTrue(blocks <= budget, "shared blocks $blocks exceed $budget:\n$shown")
    }

    private fun assertOffHeaderIndex(plan: JsonNode) {
        val nodes = nodes(plan).toList()
        assertTrue(
            nodes.none { it.isSequentialScanOf("journal_entry") } &&
                nodes.any { it["Index Name"]?.asString() == "idx_journal_entry_posting_date" },
            plan.toPrettyString(),
        )
    }

    private fun JsonNode.isSequentialScanOf(table: String) =
        this["Node Type"].asString() == "Seq Scan" && this["Relation Name"].asString() == table

    private fun nodes(plan: JsonNode): Sequence<JsonNode> =
        sequenceOf(plan) + plan["Plans"]?.asSequence().orEmpty().flatMap(::nodes)

    private fun explain(sql: String): JsonNode =
        ObjectMapper()
            .readTree(
                dsl.fetchValue("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) $sql").toString(),
            )[0]["Plan"]

    private fun classEveryFiftieth(
        organisationId: UUID,
        change: Pair<String, String>,
        from: LocalDate,
        to: LocalDate,
    ) {
        database.ownerDsl.execute(
            "UPDATE public.journal_entry SET entry_type = ? WHERE organisation_id = ? " +
                "AND entry_type = ? AND posting_date BETWEEN ? AND ? AND entry_number % 50 = 0",
            change.second,
            organisationId,
            change.first,
            from,
            to,
        )
        database.ownerDsl.execute("ANALYZE public.journal_entry")
    }

    private companion object {
        /** A month: its headers and the classed journals' lines (about 350 and 200 blocks). */
        const val MONTH_BUDGET = 1_000
        const val BRANCH_MONTH_BUDGET = 1_000

        /** A year: ten times a month (about 3,500 blocks tenant-wide). */
        const val YEAR_BUDGET = 8_000
        const val BRANCH_YEAR_BUDGET = 8_000
    }
}
