package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `V70` (#519, ADR 0061 A1, B1) on the context's schema, with a violation injected for each part
 * of the `INTER_BRANCH` designation's shape and its one-holder rule, and the two rules that already
 * held and must still hold after the migration: `V40`'s line-to-header agreement key and `V46`'s
 * commit-time balance trigger. The key that replaced `V7`'s is in
 * [JournalSchemaIntegrationTests] and `AuditIndexMigrationTests`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class InterBranchSchemaIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
) {
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    @Test
    fun `the inter-branch account is a postable, unwatched, plain asset or liability`() {
        val organisationId = chart.createOrganisation("v70-designation-shape")

        listOf(
            Shape("1101", accountClass = "EQUITY"),
            Shape("1102", accountClass = "INCOME"),
            Shape("1103", usage = "HEADER"),
            Shape("1104", contra = true),
            Shape("1105", controlKind = "SUSPENSE"),
            Shape("1106", manual = true),
            Shape("1107", monetary = true),
        ).forEach { shape ->
            assertViolates("chk_gl_account_designation_inter_branch") {
                chart.insertAccount(
                    organisationId,
                    shape.code,
                    accountClass = shape.accountClass,
                    usage = shape.usage,
                    contra = shape.contra,
                    manualPostingAllowed = shape.manual,
                    controlKind = shape.controlKind,
                    isMonetary = shape.monetary,
                    designation = INTER_BRANCH,
                )
            }
        }
        assertViolates("chk_gl_account_designation") {
            chart.insertAccount(
                organisationId,
                "1108",
                accountClass = "ASSET",
                designation = "SOME_FUTURE_DESIGNATION",
            )
        }
        chart.insertAccount(organisationId, "1001", "ASSET", designation = INTER_BRANCH)
        chart.insertAccount(
            chart.createOrganisation("v70-designation-liability"),
            "2001",
            "LIABILITY",
            designation = INTER_BRANCH,
        )
    }

    @Test
    fun `a watched account cannot be the inter-branch account`() {
        val organisationId = chart.createOrganisation("v70-designation-watch")
        val account =
            chart.insertAccount(organisationId, "1001", "ASSET", designation = INTER_BRANCH)

        assertViolates("chk_gl_account_designation_inter_branch") {
            jdbcTemplate.update(
                "UPDATE gl_account SET balance_watch = 'SUSPENSE' WHERE id = ?",
                account,
            )
        }
    }

    @Test
    fun `a tenant has one live inter-branch account beside the other designations`() {
        val organisationId = chart.createOrganisation("v70-designation-unique")
        chart.insertAccount(organisationId, "1001", "ASSET", designation = INTER_BRANCH)

        assertViolates("uq_gl_account_designation") {
            chart.insertAccount(organisationId, "1002", "ASSET", designation = INTER_BRANCH)
        }
        chart.insertAccount(organisationId, "4001", "INCOME", designation = "FX_REALISED")
        chart.insertAccount(
            chart.createOrganisation("v70-designation-other"),
            "1001",
            "ASSET",
            designation = INTER_BRANCH,
        )
    }

    @Test
    fun `the agreement key and the commit-time balance trigger are still in place`() {
        val constraints =
            jdbcTemplate.queryForList(
                """
                SELECT conname FROM pg_catalog.pg_constraint
                WHERE conrelid = 'public.journal_line'::regclass
                  AND conname = 'fk_journal_line_entry_agreement'
                UNION ALL
                SELECT conname FROM pg_catalog.pg_constraint
                WHERE conrelid = 'public.journal_entry'::regclass
                  AND conname = 'uq_journal_entry_line_agreement'
                """.trimIndent(),
                String::class.java,
            )
        assertEquals(
            setOf("fk_journal_line_entry_agreement", "uq_journal_entry_line_agreement"),
            constraints.toSet(),
        )
        val triggers =
            jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM pg_catalog.pg_trigger
                WHERE tgname = 'trg_journal_entry_balanced' AND NOT tgisinternal
                """.trimIndent(),
                Long::class.java,
            )
        assertTrue(triggers == 1L, "trg_journal_entry_balanced must still be installed")
    }

    private data class Shape(
        val code: String,
        val accountClass: String = "ASSET",
        val usage: String = "POSTABLE",
        val contra: Boolean = false,
        val manual: Boolean = false,
        val controlKind: String? = null,
        val monetary: Boolean = false,
    )

    private companion object {
        const val INTER_BRANCH = "INTER_BRANCH"
    }
}
