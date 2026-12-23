package com.finaxis.platform.accounting.seed

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.common.id.uuidV7
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.TestConstructor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What `V75` writes (#525), read back and compared with [ChartTemplateSeedV1] in both directions,
 * and its pre-conditions. A scratch database is migrated to `V74`, offered each obstacle, then
 * migrated; nothing on the shared database is changed.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChartTemplateSeedMigrationIntegrationTests(
    private val flyway: Flyway,
) {
    private val scratchName = "v75_${uuidV7().toString().replace("-", "")}"
    private lateinit var scratch: JdbcTemplate
    private lateinit var refusals: List<String>
    private val mapper = ObjectMapper()

    @BeforeAll
    fun migrateScratchDatabase() {
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $scratchName")
        val source = dataSource()
        scratch = JdbcTemplate(source)
        configured(source).target("74").load().migrate()
        refusals =
            listOf(
                refusalWith(source, PLANTED_LINE, "DELETE FROM public.reporting_line"),
                refusalWith(source, PLANTED_TEMPLATE, "DELETE FROM public.chart_template"),
                refusalWith(source, RETIRED_PACK, ACTIVE_PACK),
                refusalWith(source, OTHER_LANGUAGES, KENYAN_LANGUAGES),
            )
        configured(source).target("75").load().migrate()
    }

    @AfterAll
    fun dropScratchDatabase() {
        SharedTestContainers.executeAsSuperuser("DROP DATABASE $scratchName WITH (FORCE)")
    }

    @Test
    fun `a pack that already has a line or a template is refused`() {
        assertTrue("already has a reporting line" in refusals[0], refusals[0])
        assertTrue("already has a chart template" in refusals[1], refusals[1])
    }

    @Test
    fun `a retired pack or one without its languages is refused`() {
        assertTrue("is missing or not ACTIVE" in refusals[2], refusals[2])
        assertTrue("does not list the languages" in refusals[3], refusals[3])
    }

    @Test
    fun `a second run is refused and writes nothing`() {
        val before = counts()
        val sql =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }

        val refused = assertFailsWith<DataAccessException> { scratch.execute(sql) }

        assertTrue("already has a reporting line" in refused.mostSpecificCause.message.orEmpty())
        assertEquals(before, counts())
    }

    @Test
    fun `each pack's lines equal the definition`() {
        ChartTemplateSeedV1.packs.forEach { pack ->
            val stored =
                scratch.queryForList(
                    """
                    SELECT l.sort_order, l.scheme, l.statement_code, l.section, l.line_code,
                           l.sign, l.parent_line_id, l.labels::text AS labels,
                           l.effective_from::text AS effective_from, l.effective_to
                    FROM public.reporting_line l
                    JOIN public.regulatory_pack p ON p.id = l.pack_id
                    WHERE p.pack_code = ? ORDER BY l.sort_order
                    """.trimIndent(),
                    pack.code,
                )
            val expected =
                ChartTemplateSeedV1.lines.map { line ->
                    mapOf(
                        "sort_order" to line.sortOrder,
                        "scheme" to line.scheme,
                        "statement_code" to line.scheme,
                        "section" to line.section,
                        "line_code" to line.code,
                        "sign" to 1,
                        "parent_line_id" to null,
                        "labels" to ChartTemplateSeedV1.labels(pack, line),
                        "effective_from" to ChartTemplateSeedV1.EFFECTIVE_FROM,
                        "effective_to" to null,
                    )
                }
            assertEquals(
                expected,
                stored.map { row ->
                    row + ("labels" to json(row["labels"])) + ("sign" to number(row["sign"]))
                },
                pack.code,
            )
        }
    }

    @Test
    fun `each pack's one template equals the definition`() {
        ChartTemplateSeedV1.packs.forEach { pack ->
            val template =
                scratch.queryForList(
                    """
                    SELECT t.code, t.version_number, t.name, t.status,
                           t.effective_from::text AS effective_from
                    FROM public.chart_template t
                    JOIN public.regulatory_pack p ON p.id = t.pack_id
                    WHERE p.pack_code = ?
                    """.trimIndent(),
                    pack.code,
                )
            assertEquals(
                listOf(
                    mapOf(
                        "code" to ChartTemplateSeedV1.TEMPLATE_CODE,
                        "version_number" to 1,
                        "name" to ChartTemplateSeedV1.TEMPLATE_NAME,
                        "status" to "ACTIVE",
                        "effective_from" to ChartTemplateSeedV1.EFFECTIVE_FROM,
                    ),
                ),
                template,
                pack.code,
            )
            assertEquals(expectedAccounts(pack), storedAccounts(pack), pack.code)
        }
    }

    private fun expectedAccounts(pack: ChartTemplateSeedV1.Pack): List<Map<String, Any?>> =
        ChartTemplateSeedV1.accountsOf(pack.market).map { account ->
            mapOf(
                "account_code" to account.code,
                "parent_code" to account.parent,
                "account_class" to account.accountClass,
                "account_usage" to account.usage,
                "is_contra_account" to account.contra,
                "manual_posting_allowed" to account.manual,
                "is_monetary" to account.monetary,
                "control_subledger_kind" to account.control,
                "designation" to account.designation,
                "balance_watch" to account.watch,
                "names" to account.names,
                "classifications" to
                    account.classifications.mapValues { mapOf(it.key to it.value) },
                "sort_order" to account.sortOrder,
            )
        }

    private fun storedAccounts(pack: ChartTemplateSeedV1.Pack): List<Map<String, Any?>> =
        scratch
            .queryForList(
                """
                SELECT a.account_code, a.parent_code, a.account_class, a.account_usage,
                       a.is_contra_account, a.manual_posting_allowed, a.is_monetary,
                       a.control_subledger_kind, a.designation, a.balance_watch,
                       a.names::text AS names, a.classifications::text AS classifications,
                       a.sort_order
                FROM public.chart_template_account a
                JOIN public.chart_template t ON t.id = a.chart_template_id
                JOIN public.regulatory_pack p ON p.id = t.pack_id
                WHERE p.pack_code = ? ORDER BY a.sort_order
                """.trimIndent(),
                pack.code,
            ).map { row ->
                row + ("names" to json(row["names"])) +
                    ("classifications" to json(row["classifications"]))
            }

    private fun json(value: Any?): Map<String, Any?> =
        mapper.readValue(value as String, object : TypeReference<Map<String, Any?>>() {})

    private fun number(value: Any?): Int = (value as Number).toInt()

    private fun counts(): List<Int> =
        listOf("reporting_line", "chart_template", "chart_template_account").map {
            scratch.queryForObject("SELECT count(*) FROM public.$it", Int::class.java)!!
        }

    /** Plants [obstacle], returns the message of the refused migration, and runs [cleanup]. */
    private fun refusalWith(
        source: DriverManagerDataSource,
        obstacle: String,
        cleanup: String,
    ): String {
        scratch.execute(obstacle)
        val refused =
            assertFailsWith<FlywayException> { configured(source).target("75").load().migrate() }
        scratch.execute(cleanup)
        return refused.message.orEmpty()
    }

    private fun dataSource(): DriverManagerDataSource {
        val (user, password) = SharedTestContainers.superuser
        return DriverManagerDataSource(SharedTestContainers.jdbcUrl(scratchName), user, password)
    }

    private fun configured(source: DriverManagerDataSource) =
        Flyway
            .configure()
            .configuration(flyway.configuration)
            .configuration(mapOf("flyway.postgresql.transactional.lock" to "false"))
            .dataSource(source)

    private companion object {
        const val MIGRATION = "db/migration/V75__accounting_seed_chart_templates.sql"
        const val PACK = "(SELECT id FROM public.regulatory_pack WHERE pack_code = 'KE-SASRA-DT')"
        const val RETIRED_PACK =
            "UPDATE public.regulatory_pack SET status = 'RETIRED' WHERE id = $PACK"
        const val ACTIVE_PACK =
            "UPDATE public.regulatory_pack SET status = 'ACTIVE' WHERE id = $PACK"
        const val LANGUAGES =
            "UPDATE public.regulatory_parameter SET value = '%s'::jsonb " +
                "WHERE parameter_key = 'supported_languages' AND pack_version_id IN " +
                "(SELECT id FROM public.regulatory_pack_version WHERE pack_id = $PACK)"
        val OTHER_LANGUAGES = LANGUAGES.format("""["sw"]""")
        val KENYAN_LANGUAGES = LANGUAGES.format("""["en"]""")
        const val PLANTED_LINE =
            "INSERT INTO public.reporting_line (pack_id, scheme, statement_code, section, " +
                "line_code, sign, sort_order, labels, effective_from, created_at, updated_at) " +
                "VALUES ($PACK, 'CASH_FLOW', 'CASH_FLOW', 'CASH', 'PLANTED', 1, 1, " +
                "'{\"en\":\"Planted\"}', DATE '2026-01-01', now(), now())"
        const val PLANTED_TEMPLATE =
            "INSERT INTO public.chart_template (pack_id, code, version_number, name, status, " +
                "effective_from, created_at, updated_at) VALUES ($PACK, 'PLANTED', 1, " +
                "'Planted', 'ACTIVE', DATE '2026-01-01', now(), now())"
    }
}
