package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The hand-written SQL in the GL account store, the reporting adapters and the daily-balance store
 * names its tables with their schema (#391), so a relation of the same name planted in
 * `platform_runtime`, which leads the pool's search path and in which the application role may
 * create (`V42`), cannot stand in for the table in `public`.
 *
 * Each case reads once, then plants an empty view of the same name and shape in `platform_runtime`
 * for every table the SQL names, as the application role itself, and reads again in the same
 * transaction: the answer must not change. The transaction is rolled back, so the views are never
 * visible to any other session of the shared context.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RawSqlSchemaQualificationIntegrationTests(
    private val dsl: DSLContext,
    private val glAccounts: JooqGlAccountStore,
    private val chart: JooqChartReportingQueries,
    private val checkpoints: JooqBalanceCheckpointQueries,
    private val dailyBalances: JooqDailyBalanceStore,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `the chart walks read public's gl_account through a shadowing relation`() {
        val tenant = fixture.createTenant("raw-sql-chart")
        val header = insertHeader(tenant.organisationId, "1000")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.PARENT_ACCOUNT_ID, header)
            .where(GL_ACCOUNT.ID.eq(tenant.debitAccountId))
            .execute()

        unchangedUnderShadows("gl_account") {
            listOf<Any>(
                glAccounts.ancestorsOf(tenant.organisationId, tenant.debitAccountId).map { it.id },
                glAccounts.subtreeHeightOf(tenant.organisationId, header),
                chart
                    .hierarchy(
                        tenant.organisationId,
                        null,
                    ).map { it.account.accountId to it.depth },
            )
        }.also { (ancestors, height, nodes) ->
            assertEquals(listOf(header), ancestors)
            assertEquals(2, height)
            assertTrue((nodes as List<*>).size >= 3, "the whole chart: $nodes")
        }
    }

    @Test
    fun `the checkpoint closings read public's projection, chart and branches`() {
        val tenant = fixture.createTenant("raw-sql-checkpoint")
        insertBalance(tenant.organisationId, tenant.debitAccountId, tenant.branchId, PERIOD_DAY)
        insertBalance(tenant.organisationId, tenant.creditAccountId, null, PERIOD_DAY)

        unchangedUnderShadows("gl_account", "gl_account_daily_balance", "branch") {
            listOf<Any>(checkpoints.closingsAt(tenant.organisationId, null, "KES", PERIOD_DAY))
        }.also { (closings) ->
            assertEquals(
                mapOf(
                    tenant.debitAccountId to BigDecimal("70.000000"),
                    tenant.creditAccountId to BigDecimal("70.000000"),
                ),
                closings,
            )
        }
    }

    @Test
    fun `the opening-chain proof reads public's projection`() {
        val tenant = fixture.createTenant("raw-sql-chain")
        insertBalance(tenant.organisationId, tenant.debitAccountId, null, PERIOD_DAY)
        // Opens at 0 rather than the previous day's closing 70: one break.
        insertBalance(tenant.organisationId, tenant.debitAccountId, null, PERIOD_DAY.plusDays(1))

        unchangedUnderShadows("gl_account_daily_balance") {
            listOf<Any>(
                dailyBalances
                    .openingChainBreaks(
                        tenant.organisationId,
                        tenant.debitAccountId,
                        PERIOD_DAY,
                        PERIOD_DAY.plusDays(1),
                    ).map { it.postingDate },
            )
        }.also { (breaks) -> assertEquals(listOf(PERIOD_DAY.plusDays(1)), breaks) }
    }

    /**
     * [read] before and after planting an empty `platform_runtime` view over each of [tables], in
     * one rolled-back transaction; asserts the two answers are equal and returns the first.
     */
    private fun unchangedUnderShadows(
        vararg tables: String,
        read: () -> List<Any>,
    ): List<Any> =
        transactions.execute { status ->
            val before = read()
            tables.forEach { table ->
                dsl.execute(
                    "CREATE VIEW platform_runtime.$table AS " +
                        "SELECT * FROM public.$table WHERE FALSE",
                )
            }
            val shadowed =
                dsl.fetchValue(
                    "SELECT count(*) FROM pg_class c JOIN pg_namespace n " +
                        "ON n.oid = c.relnamespace WHERE n.nspname = 'platform_runtime' " +
                        "AND c.relname = ANY (?::text[])",
                    tables,
                )
            assertEquals(tables.size.toLong(), (shadowed as Number).toLong())
            val after = read()
            status.setRollbackOnly()
            assertEquals(before, after, "a relation in platform_runtime changed the answer")
            before
        }!!

    private fun insertHeader(
        organisationId: UUID,
        code: String,
    ): UUID =
        dsl
            .insertInto(GL_ACCOUNT)
            .set(GL_ACCOUNT.ORGANISATION_ID, organisationId)
            .set(GL_ACCOUNT.ACCOUNT_CODE, code)
            .set(GL_ACCOUNT.ACCOUNT_NAME, "Header $code")
            .set(GL_ACCOUNT.ACCOUNT_CLASS, "ASSET")
            .set(GL_ACCOUNT.ACCOUNT_USAGE, "HEADER")
            .set(GL_ACCOUNT.STATUS, "ACTIVE")
            .set(GL_ACCOUNT.CREATED_AT, OffsetDateTime.now())
            .set(GL_ACCOUNT.UPDATED_AT, OffsetDateTime.now())
            .returning(GL_ACCOUNT.ID)
            .fetchOne()!!
            .id!!

    /** One day of +70 (100 debit, 30 credit) opening at zero. */
    private fun insertBalance(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        postingDate: LocalDate,
    ) {
        dsl
            .insertInto(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID, organisationId)
            .set(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID, accountId)
            .set(GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID, branchId)
            .set(GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE, "KES")
            .set(GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE, postingDate)
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_FUNCTIONAL, BigDecimal("0.000000"))
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL, BigDecimal("100.000000"))
            .set(GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL, BigDecimal("30.000000"))
            .set(GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT, 2)
            .set(GL_ACCOUNT_DAILY_BALANCE.BUILT_AT, OffsetDateTime.now())
            .set(GL_ACCOUNT_DAILY_BALANCE.BUILT_FOR_BUSINESS_DATE, postingDate)
            .execute()
    }
}
