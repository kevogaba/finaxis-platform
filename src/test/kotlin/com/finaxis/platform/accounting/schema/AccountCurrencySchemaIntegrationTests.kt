package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `V48` (#122, ADR 0050) on the context's schema, through the application's own connection, which
 * is what production writes with: a line is in its account's currency and an account's currency
 * cannot move under a line, one journal may hold several currencies and still agrees with its
 * header on the rest, the catalogue holds the rebuilt keys, and the `FX_ROUNDING` designation's
 * shape and uniqueness. The backfills, the fail-closed pre-condition, the currency column's own
 * shape and the manual-journal conversion pair are `AccountCurrencyMigrationIntegrationTests`';
 * together they are one test per bullet of the ERD's "What `V48` proves before it merges". That
 * the application role's privileges are unchanged is `ApplicationRolePrivilegesTests`, which
 * fails for any table or grant it does not list.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountCurrencySchemaIntegrationTests(
    private val dsl: DSLContext,
    private val jdbcTemplate: JdbcTemplate,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    @Test
    fun `a line outside its account's currency is refused, as is re-denominating the account`() {
        val tenant = journals.createTenant("v48-line-currency")
        journals.inRolledBackTransaction { journal ->
            val journalId = journal.insertJournalEntry(tenant)
            val failure =
                assertFailsWith<DataIntegrityViolationException> {
                    journal.inTransaction {
                        it.insertJournalLine(
                            tenant,
                            journalId,
                            currencyCode = "USD",
                            amount = BigDecimal("10.000000"),
                            functionalAmount = BigDecimal("1300.000000"),
                            exchangeRate = BigDecimal("130"),
                        )
                    }
                }
            assertConstraint(ACCOUNT_CURRENCY_KEY, FOREIGN_KEY_VIOLATION, failure)
        }

        journals.insertBalancedJournal(tenant)
        val failure =
            assertFailsWith<DataIntegrityViolationException> {
                rename(tenant.debitAccountId, "USD")
            }
        assertConstraint(ACCOUNT_CURRENCY_KEY, FOREIGN_KEY_VIOLATION, failure)
        assertEquals("KES", accountCurrency(tenant.debitAccountId))

        // An account no line references, a DRAFT as the chart service would hold it, still changes.
        val draft =
            chart.insertAccount(tenant.organisationId, "1999", status = "DRAFT")
        rename(draft, "USD")
        assertEquals("USD", accountCurrency(draft))
    }

    // ---- several currencies in one journal -----------------------------------------------------

    @Test
    fun `a journal may hold two currencies and still agrees with its header on the rest`() {
        val tenant = journals.createTenant("v48-mixed")
        val usdAccount =
            journals.insertAccount(tenant.organisationId, "1110", "ASSET", currencyCode = "USD")
        // Rolled back so no proof in another test of this context sees the journal: the header
        // versus lines proof still compares the header's transaction currency until ADR 0050's
        // third pull request. V46's commit-time check is moved to now and passes.
        journals.inRolledBackTransaction { journal ->
            val journalId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = BigDecimal("1300.000000"),
                    totalCredit = BigDecimal("1300.000000"),
                )
            journal.insertJournalLine(
                tenant,
                journalId,
                glAccountId = usdAccount,
                currencyCode = "USD",
                amount = BigDecimal("10.000000"),
                functionalAmount = BigDecimal("1300.000000"),
                exchangeRate = BigDecimal("130"),
            )
            journal.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = BigDecimal("1300.000000"),
            )
            dsl.execute("SET CONSTRAINTS trg_journal_entry_balanced IMMEDIATE")
            assertEquals(
                setOf("USD", "KES"),
                dsl
                    .select(JOURNAL_LINE.CURRENCY_CODE)
                    .from(JOURNAL_LINE)
                    .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))
                    .fetchSet(JOURNAL_LINE.CURRENCY_CODE),
            )

            // The key still holds on the functional currency and the posting date (the period
            // and the branch are JournalIntegrityAttackTests'). Against an open journal, declaring
            // three lines and holding none, because a line is numbered within its header's count
            // (V50) and the CHECK would answer first against the full one above; deferred again
            // so the transaction, which is rolled back, never asks it to be whole.
            dsl.execute("SET CONSTRAINTS trg_journal_entry_balanced DEFERRED")
            val open = journal.insertJournalEntry(tenant, lineCount = 3)
            assertViolates(AGREEMENT_KEY) {
                journal.inTransaction {
                    it.insertJournalLine(
                        tenant,
                        open,
                        currencyCode = "KES",
                        functionalCurrencyCode = "USD",
                    )
                }
            }
            assertViolates(AGREEMENT_KEY) {
                journal.inTransaction {
                    it.insertJournalLine(tenant, open, postingDate = PERIOD_DAY.plusDays(1))
                }
            }
        }
    }

    @Test
    fun `the catalogue holds the rebuilt keys and none of the replaced ones`() {
        val keys =
            dsl
                .fetch(
                    """
                    SELECT c.conname, c.condeferrable, c.convalidated,
                           (SELECT string_agg(a.attname, ',' ORDER BY k.ord)
                            FROM unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord)
                            JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                           ) AS columns
                    FROM pg_constraint c
                    WHERE c.conname IN ('fk_journal_line_account',
                                        'fk_journal_line_account_currency',
                                        'uq_gl_account_currency_key',
                                        'uq_journal_entry_line_agreement')
                    """.trimIndent(),
                ).associateBy { it.get("conname", String::class.java) }

        assertEquals(
            setOf(
                ACCOUNT_CURRENCY_KEY,
                "uq_gl_account_currency_key",
                "uq_journal_entry_line_agreement",
            ),
            keys.keys,
            "V7's fk_journal_line_account was replaced, not kept beside the new key",
        )
        val accountKey = keys.getValue(ACCOUNT_CURRENCY_KEY)
        assertEquals("organisation_id,gl_account_id,currency_code", accountKey.get("columns"))
        assertEquals(false, accountKey.get("condeferrable"))
        assertEquals(true, accountKey.get("convalidated"))
        assertEquals(
            "organisation_id,id,currency_code",
            keys.getValue("uq_gl_account_currency_key").get("columns"),
        )
        assertEquals(
            "organisation_id,id,fiscal_period_id,posting_date,functional_currency_code," +
                "branch_key,line_count",
            keys.getValue("uq_journal_entry_line_agreement").get("columns"),
        )
    }

    // ---- the FX-rounding designation -----------------------------------------------------------

    @Test
    fun `FX rounding needs a postable, manual, non-control profit-and-loss account`() {
        val organisationId = chart.createOrganisation("v48-designation-shape")

        listOf(
            Shape("1010", accountClass = "ASSET"),
            Shape("2010", accountClass = "LIABILITY"),
            Shape("3010", accountClass = "EQUITY"),
            Shape("5000", usage = "HEADER", manual = false),
            Shape("5010", manual = false),
            Shape("5020", manual = false, controlKind = "SAVINGS_DEPOSITS"),
        ).forEach { shape ->
            assertViolates(FX_ROUNDING_SHAPE) {
                chart.insertAccount(
                    organisationId,
                    shape.code,
                    accountClass = shape.accountClass,
                    usage = shape.usage,
                    manualPostingAllowed = shape.manual,
                    designation = FX_ROUNDING,
                    controlKind = shape.controlKind,
                )
            }
        }
        assertViolates("chk_gl_account_designation") {
            chart.insertAccount(organisationId, "5030", designation = "SOME_FUTURE_DESIGNATION")
        }

        // The controls: an expense and an income account of the right shape each take it, in
        // tenants of their own.
        chart.insertAccount(
            organisationId,
            "5090",
            accountClass = "EXPENSE",
            manualPostingAllowed = true,
            designation = FX_ROUNDING,
        )
        chart.insertAccount(
            chart.createOrganisation("v48-designation-income"),
            "4090",
            accountClass = "INCOME",
            manualPostingAllowed = true,
            designation = FX_ROUNDING,
        )
    }

    @Test
    fun `a tenant holds one FX-rounding account, a draft counts, a cancelled draft frees it`() {
        val organisationId = chart.createOrganisation("v48-designation-unique")
        val draft = roundingAccount(organisationId, "5090", status = "DRAFT")

        assertViolates("uq_gl_account_designation") {
            roundingAccount(organisationId, "5091")
        }
        // Another tenant's designation is its own.
        roundingAccount(chart.createOrganisation("v48-designation-other"), "5090")

        jdbcTemplate.update("UPDATE gl_account SET status = 'CANCELLED' WHERE id = ?", draft)
        val replacement = roundingAccount(organisationId, "5091")

        assertEquals(
            listOf(replacement),
            jdbcTemplate.queryForList(
                "SELECT id FROM gl_account WHERE organisation_id = ? AND designation IS NOT NULL " +
                    "AND status <> 'CANCELLED'",
                UUID::class.java,
                organisationId,
            ),
        )
    }

    // ---- helpers -------------------------------------------------------------------------------

    private data class Shape(
        val code: String,
        val accountClass: String = "EXPENSE",
        val usage: String = "POSTABLE",
        val manual: Boolean = true,
        val controlKind: String? = null,
    )

    private fun roundingAccount(
        organisationId: UUID,
        code: String,
        status: String = "ACTIVE",
    ): UUID =
        chart.insertAccount(
            organisationId,
            code,
            accountClass = "EXPENSE",
            manualPostingAllowed = true,
            status = status,
            designation = FX_ROUNDING,
        )

    private fun rename(
        accountId: UUID,
        currency: String,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.CURRENCY_CODE, currency)
            .where(GL_ACCOUNT.ID.eq(accountId))
            .execute()
    }

    private fun accountCurrency(accountId: UUID): String? =
        dsl
            .select(GL_ACCOUNT.CURRENCY_CODE)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ID.eq(accountId))
            .fetchOne(GL_ACCOUNT.CURRENCY_CODE)

    private fun assertConstraint(
        constraint: String,
        sqlState: String,
        failure: Exception,
    ) {
        val causes = generateSequence<Throwable>(failure) { it.cause }.toList()
        assertTrue(causes.any { constraint in it.message.orEmpty() }, failure.message)
        assertEquals(
            sqlState,
            causes.filterIsInstance<SQLException>().firstNotNullOfOrNull { it.sqlState },
        )
    }

    private companion object {
        const val ACCOUNT_CURRENCY_KEY = "fk_journal_line_account_currency"
        const val AGREEMENT_KEY = "fk_journal_line_entry_agreement"
        const val FX_ROUNDING_SHAPE = "chk_gl_account_designation_fx_rounding"
        const val FX_ROUNDING = "FX_ROUNDING"

        /** SQLSTATE `23503`, `foreign_key_violation`. */
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
