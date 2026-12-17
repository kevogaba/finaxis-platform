package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `V57` (#489, ADR 0058) on the context's schema, through the application's own connection, with a
 * violation injected for every rule it adds: the `FX_REALISED` designation's shape and uniqueness,
 * the market amount on a line, and the two `settles_at_carrying` flags with the rounding-leg CHECK.
 * The engine's half is `RealisedFxSettlementIntegrationTests`'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RealisedFxSchemaIntegrationTests(
    dsl: DSLContext,
    private val jdbcTemplate: JdbcTemplate,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    @Test
    fun `the realised account is a postable, non-manual, non-control income or expense`() {
        val organisationId = chart.createOrganisation("v57-designation-shape")

        listOf(
            Shape("4011", accountClass = "ASSET"),
            Shape("4012", accountClass = "EQUITY"),
            Shape("4013", manual = true),
            Shape("4014", usage = "HEADER"),
            Shape("4015", controlKind = "SUSPENSE"),
        ).forEach { shape ->
            assertViolates("chk_gl_account_designation_fx_realised") {
                chart.insertAccount(
                    organisationId,
                    shape.code,
                    accountClass = shape.accountClass,
                    usage = shape.usage,
                    manualPostingAllowed = shape.manual,
                    controlKind = shape.controlKind,
                    designation = REALISED,
                )
            }
        }
        assertViolates("chk_gl_account_designation") {
            chart.insertAccount(
                organisationId,
                "4016",
                accountClass = "EQUITY",
                designation = "SOME_FUTURE_DESIGNATION",
            )
        }
        chart.insertAccount(organisationId, "4001", "INCOME", designation = REALISED)
    }

    @Test
    fun `a tenant has one live realised account beside the other designations`() {
        val organisationId = chart.createOrganisation("v57-designation-unique")
        chart.insertAccount(organisationId, "4001", "INCOME", designation = REALISED)

        assertViolates("uq_gl_account_designation") {
            chart.insertAccount(organisationId, "4002", "EXPENSE", designation = REALISED)
        }
        chart.insertAccount(organisationId, "5001", "EXPENSE", designation = "FX_REVALUATION")
        chart.insertAccount(
            chart.createOrganisation("v57-designation-other"),
            "4001",
            "INCOME",
            designation = REALISED,
        )
    }

    @Test
    fun `a market amount sits within half a unit per line of amount times rate`() {
        val tenant = journals.createTenant("v57-market")
        val usd = journals.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true)
        journals.inRolledBackTransaction { journal ->
            val entry = journal.insertJournalEntry(tenant, lineCount = 3)

            fun line(
                number: Int,
                market: String?,
            ) = journal.insertJournalLine(
                tenant,
                entry,
                lineNumber = number,
                glAccountId = usd,
                currencyCode = "USD",
                amount = BigDecimal("400.000000"),
                functionalAmount = BigDecimal("51800.000000"),
                exchangeRate = BigDecimal("132"),
                marketFunctionalAmount = market?.let(::BigDecimal),
            )

            line(1, "52800.000000")
            line(2, null)
            // A residual leg is the rest of the fact's total, so its market amount may sit up to
            // half a unit per line of the journal from amount x rate: 1.2 of 1.5 here.
            journal.inTransaction { line(3, "52801.200000") }
            // Beyond half a functional unit per line of 400 x 132, or not positive.
            listOf("52801.500001", "52798.499999", "0").forEach { market ->
                assertViolates("chk_journal_line_market_amount") {
                    journal.inTransaction { line(3, market) }
                }
            }
            // A functional-currency line has nothing to restate.
            assertViolates("chk_journal_line_market_amount") {
                journal.inTransaction {
                    it.insertJournalLine(
                        tenant,
                        entry,
                        lineNumber = 3,
                        marketFunctionalAmount = BigDecimal("100.000000"),
                    )
                }
            }
        }
    }

    @Test
    fun `the settlement flags are required, default false and never on a rounding leg`() {
        listOf("manual_journal_line", "posting_rule_leg").forEach { table ->
            val column =
                jdbcTemplate.queryForMap(
                    """
                    SELECT is_nullable, column_default FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = ? AND
                          column_name = 'settles_at_carrying'
                    """.trimIndent(),
                    table,
                )
            assertEquals("NO", column["is_nullable"], table)
            assertEquals("false", column["column_default"], table)
        }
        val definition =
            jdbcTemplate.queryForObject(
                """
                SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint
                WHERE conrelid = 'public.posting_rule_leg'::regclass
                  AND conname = 'chk_posting_rule_leg_settles_not_rounding'
                """.trimIndent(),
                String::class.java,
            )
        assertTrue(
            definition!!.contains("settles_at_carrying") && definition.contains("is_rounding"),
        )
    }

    private data class Shape(
        val code: String,
        val accountClass: String = "INCOME",
        val usage: String = "POSTABLE",
        val manual: Boolean = false,
        val controlKind: String? = null,
    )

    private companion object {
        const val REALISED = "FX_REALISED"
    }
}
