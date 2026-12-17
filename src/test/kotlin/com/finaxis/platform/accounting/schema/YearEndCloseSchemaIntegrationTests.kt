package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor

/**
 * `V58` (#370, ADR 0059) on the context's schema, through the application's own connection, with a
 * violation injected for each rule it adds: the shape of the `RETAINED_EARNINGS` account, its
 * uniqueness beside the other designations, and the `CLOSING` entry type. The close's engine half
 * is `YearEndCloseIntegrationTests`'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class YearEndCloseSchemaIntegrationTests(
    dsl: DSLContext,
    jdbcTemplate: JdbcTemplate,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    @Test
    fun `the retained earnings account is a postable, non-contra, non-control equity account`() {
        val organisationId = chart.createOrganisation("v58-designation-shape")

        listOf(
            Shape("3011", accountClass = "ASSET"),
            Shape("3012", accountClass = "INCOME"),
            Shape("3013", accountClass = "LIABILITY"),
            Shape("3014", usage = "HEADER"),
            Shape("3015", contra = true),
            Shape("3016", controlKind = "SUSPENSE"),
        ).forEach { shape ->
            assertViolates("chk_gl_account_designation_retained_earnings") {
                chart.insertAccount(
                    organisationId,
                    shape.code,
                    accountClass = shape.accountClass,
                    usage = shape.usage,
                    contra = shape.contra,
                    controlKind = shape.controlKind,
                    designation = RETAINED,
                )
            }
        }
        // Manual posting stays free: dividends are manual journals out of the account.
        chart.insertAccount(
            organisationId,
            "3100",
            accountClass = "EQUITY",
            manualPostingAllowed = true,
            designation = RETAINED,
        )
    }

    @Test
    fun `a tenant has one live retained earnings account beside the other designations`() {
        val organisationId = chart.createOrganisation("v58-designation-unique")
        chart.insertAccount(organisationId, "3100", "EQUITY", designation = RETAINED)

        assertViolates("uq_gl_account_designation") {
            chart.insertAccount(organisationId, "3200", "EQUITY", designation = RETAINED)
        }
        chart.insertAccount(organisationId, "5001", "EXPENSE", designation = "FX_REVALUATION")
        chart.insertAccount(
            chart.createOrganisation("v58-designation-other"),
            "3100",
            "EQUITY",
            designation = RETAINED,
        )
    }

    @Test
    fun `the entry type set admits a closing journal and nothing outside it`() {
        val tenant = journals.createTenant("v58-entry-type")
        journals.inRolledBackTransaction { journal ->
            journal.insertJournalEntry(tenant, entryType = "CLOSING")
            assertViolates("chk_journal_entry_type") {
                journal.inTransaction { it.insertJournalEntry(tenant, entryType = "YEAR_END") }
            }
        }
    }

    private data class Shape(
        val code: String,
        val accountClass: String = "EQUITY",
        val usage: String = "POSTABLE",
        val contra: Boolean = false,
        val controlKind: String? = null,
    )

    private companion object {
        const val RETAINED = "RETAINED_EARNINGS"
    }
}
