package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.balances.SignedBalances
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.architecture.KotlinSourceText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyAcquireCommand
import com.finaxis.platform.common.web.idempotency.IdempotencyAcquisition
import com.finaxis.platform.common.web.idempotency.IdempotencyRequestFingerprint
import com.finaxis.platform.common.web.idempotency.IdempotencyScope
import com.finaxis.platform.common.web.idempotency.JooqIdempotencyStore
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import com.finaxis.platform.lifecycle.adapter.outbound.persistence.JooqAuditRetentionStore
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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
 *
 * **Function calls** (#405) are held to the same rule by a different mechanism. `pg_catalog` is
 * searched before the search path, so a planted function cannot take the place of a built-in with
 * the same signature, but overload resolution prefers an exact match wherever it is: a
 * `platform_runtime.hashtextextended(text, integer)` beats `pg_catalog`'s `(text, bigint)` for
 * `hashtextextended(x, 0)`, whose literal `0` is an `integer`. So every function call in the
 * hand-written SQL of production code is schema-qualified (normally `pg_catalog.`), and
 * `every function call in hand-written production SQL is schema-qualified` scans the source for
 * one that is not. "Hand-written SQL" is a string literal (with the literals `+` joins to it) that
 * starts with `SELECT`, `WITH`, `INSERT`, `UPDATE` or `DELETE`, or is the first argument of a
 * jOOQ plain-SQL entry point ([PLAIN_SQL_ENTRY]); a call is a name before a `(`, whitespace
 * allowed (`max (x)`), that is not in [SQL_SYNTAX]. The scan is lexical, not a parser: it accepts
 * any schema qualifier, and a CTE or alias declared with a column list must be listed by name in
 * [SQL_SYNTAX]. Out of scope: SQL jOOQ's DSL renders
 * (it qualifies what it names), type names in a cast (a type has no overloads, so `pg_catalog`'s
 * wins), migrations (Flyway runs as the owner with the owner's search path) and test code.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class RawSqlSchemaQualificationIntegrationTests(
    private val dsl: DSLContext,
    private val glAccounts: JooqGlAccountStore,
    private val chart: JooqChartReportingQueries,
    private val checkpoints: JooqBalanceCheckpointQueries,
    private val dailyBalances: JooqDailyBalanceStore,
    private val idempotency: JooqIdempotencyStore,
    private val auditRetention: JooqAuditRetentionStore,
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
                    tenant.debitAccountId to
                        SignedBalances(BigDecimal("70.000000"), BigDecimal("70.000000")),
                    tenant.creditAccountId to
                        SignedBalances(BigDecimal("70.000000"), BigDecimal("70.000000")),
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

    @Test
    fun `every function call in hand-written production SQL is schema-qualified`() {
        val unqualified =
            Files
                .walk(PRODUCTION_SOURCES)
                .use { paths -> paths.filter { it.extension == "kt" }.toList() }
                .flatMap { file ->
                    unqualifiedCalls(PRODUCTION_SOURCES.relativize(file), file.readText())
                }

        assertEquals(
            emptyList(),
            unqualified,
            "write pg_catalog.<function>( in hand-written SQL, or add a name that is SQL " +
                "syntax rather than a function to SQL_SYNTAX",
        )
    }

    @Test
    fun `the scan finds an unqualified call and passes a qualified one or SQL syntax`() {
        val source =
            """
            fun lock() = dsl.execute("select pg_advisory_xact_lock(hashtextextended(?, 0))")
            val ok = DSL.field("pg_catalog.pg_current_snapshot()::text")
            val q =
                ${"\"\"\""}
                SELECT coalesce(pg_catalog.max(depth), 1), CAST(x AS NUMERIC(20,6))
                -- a comment naming lag(x) is not a call
                FROM public.t WHERE name = 'starts_with(' AND id IN (?)
                ${"\"\"\""}.trimIndent()
            val q2 = "SELECT " + "count(*) FROM public.t"
            val message = "pg_export_snapshot() returned no snapshot identity"
            val q3 = "SELECT unnest (?), pg_catalog.max (x) FROM public.t"
            """.trimIndent()

        assertEquals(
            listOf(
                "X.kt:1 pg_advisory_xact_lock",
                "X.kt:1 hashtextextended",
                "X.kt:9 count",
                "X.kt:11 unnest",
            ),
            unqualifiedCalls(Path.of("X.kt"), source),
        )
    }

    /**
     * The attack the qualification closes, shown directly: an exact-match overload the
     * application role creates in `platform_runtime` runs in place of `pg_catalog`'s for an
     * unqualified call, and not for a qualified one.
     */
    @Test
    fun `a planted exact-match overload replaces an unqualified call and not a qualified one`() {
        underPlantedOverload {
            val planted =
                assertFailsWith<DataAccessException> {
                    dsl.fetchValue("SELECT hashtextextended(CAST(? AS text), 0)", "key")
                }
            assertTrue(PLANTED_MESSAGE in planted.message.orEmpty(), planted.message)
            dsl.execute("ROLLBACK TO SAVEPOINT planted")
            dsl.fetchValue("SELECT pg_catalog.hashtextextended(CAST(? AS text), 0)", "key")
        }
    }

    @Test
    fun `the advisory-lock keys are hashed by pg_catalog under a planted overload`() {
        val tenant = fixture.createTenant("raw-sql-function")

        underPlantedOverload {
            val acquired =
                idempotency.acquire(
                    IdempotencyAcquireCommand(
                        scope = IdempotencyScope(tenant.organisationId),
                        key = uuidV7(),
                        fingerprint =
                            IdempotencyRequestFingerprint(
                                actorFingerprint = "actor",
                                method = "POST",
                                normalizedPath = "/api/v1/raw-sql",
                                requestHash = "body",
                            ),
                        now = Instant.now(),
                        expiresAt = Instant.now().plus(Duration.ofDays(1)),
                        inProgressTimeout = Duration.ofSeconds(1),
                    ),
                )
            assertIs<IdempotencyAcquisition.Acquired>(acquired)
            assertTrue(auditRetention.tryLockOrganisation(tenant.organisationId))
        }
    }

    /**
     * Runs [block] in a rolled-back transaction after planting, as the application role,
     * `platform_runtime.hashtextextended(text, integer)`: an exact match for a call whose second
     * argument is an `integer` literal, which raises [PLANTED_MESSAGE] when it runs. A savepoint
     * named `planted` follows the plant, so [block] may roll back to it after an expected failure.
     */
    private fun underPlantedOverload(block: () -> Unit) {
        transactions.execute { status ->
            dsl.execute(
                """
                CREATE FUNCTION platform_runtime.hashtextextended(text, integer) RETURNS bigint
                LANGUAGE plpgsql AS ${'$'}${'$'}
                BEGIN RAISE EXCEPTION '$PLANTED_MESSAGE'; END
                ${'$'}${'$'}
                """.trimIndent(),
            )
            dsl.execute("SAVEPOINT planted")
            block()
            status.setRollbackOnly()
        }
    }

    /** Each unqualified call in the hand-written SQL of [source], as `file:line name`. */
    private fun unqualifiedCalls(
        file: Path,
        source: String,
    ): List<String> =
        KotlinSourceText
            .stringLiterals(source)
            .filter { literal ->
                SQL_START.containsMatchIn(literal.text) ||
                    PLAIN_SQL_ENTRY.containsMatchIn(source.substring(0, literal.start))
            }.flatMap { literal ->
                val sql = literal.text.replace(SQL_COMMENT, "").replace(SQL_STRING, "''")
                CALL
                    .findAll(sql)
                    .map { it.groupValues[1] }
                    .filter { it.lowercase() !in SQL_SYNTAX }
                    .map { "$file:${KotlinSourceText.lineOf(source, literal.start)} $it" }
                    .toList()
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
        }

    private fun insertHeader(
        organisationId: UUID,
        code: String,
    ): UUID =
        dsl
            .insertInto(GL_ACCOUNT)
            .set(GL_ACCOUNT.IS_MONETARY, false)
            .set(GL_ACCOUNT.ORGANISATION_ID, organisationId)
            .set(GL_ACCOUNT.ACCOUNT_CODE, code)
            .set(GL_ACCOUNT.ACCOUNT_NAME, "Header $code")
            .set(GL_ACCOUNT.ACCOUNT_CLASS, "ASSET")
            .set(GL_ACCOUNT.ACCOUNT_USAGE, "HEADER")
            .set(GL_ACCOUNT.CURRENCY_CODE, "KES")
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
            .set(GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE, "KES")
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY, BigDecimal("0.000000"))
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY, BigDecimal("100.000000"))
            .set(GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY, BigDecimal("30.000000"))
            .set(GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT, 2)
            .set(GL_ACCOUNT_DAILY_BALANCE.BUILT_AT, OffsetDateTime.now())
            .set(GL_ACCOUNT_DAILY_BALANCE.BUILT_FOR_BUSINESS_DATE, postingDate)
            .execute()
    }

    private companion object {
        val PRODUCTION_SOURCES: Path = Path.of("src/main/kotlin")
        const val PLANTED_MESSAGE = "planted overload ran"
        val SQL_START = Regex("""^\s*(?i:select|with|insert|update|delete)\b""")
        val PLAIN_SQL_ENTRY =
            Regex(
                """\b(?:field|condition|resultQuery|fetch|fetchOne|fetchValue|fetchSingle|""" +
                    """fetchExists|execute|query|sql)\s*\(\s*$""",
            )
        val SQL_COMMENT = Regex("""--[^\n]*""")
        val SQL_STRING = Regex("""'[^']*'""")
        val CALL = Regex("""(?<![\w.$])([A-Za-z_][A-Za-z0-9_]*)\s*\(""")

        /**
         * Names before a `(` that are not a function the search path resolves. The one place the
         * scan's exceptions live. Since the scan tolerates whitespace before the `(`, this holds
         * three kinds: SQL syntax and type modifiers (`CAST(`, `NUMERIC(20,6)`); keywords that
         * may precede a parenthesised expression or list (`IN (`, `EXISTS (`, `ON CONFLICT (`,
         * `OVER (`, `JOIN LATERAL (`, `THEN (`); and the names a query itself declares with a
         * column list, which are relations, not calls (the recursive CTE `walk (id, ...)` and the
         * alias `AS p (prefix)`). A new CTE or alias with a column list is added here by name.
         */
        val SQL_SYNTAX =
            setOf(
                // SQL syntax and type modifiers
                "all",
                "and",
                "any",
                "array",
                "as",
                "between",
                "by",
                "case",
                "cast",
                "char",
                "character",
                "coalesce",
                "conflict",
                "decimal",
                "distinct",
                "else",
                "exists",
                "extract",
                "filter",
                "from",
                "greatest",
                "in",
                "interval",
                "is",
                "join",
                "key",
                "lateral",
                "least",
                "like",
                "not",
                "nullif",
                "numeric",
                "on",
                "or",
                "over",
                "returning",
                "row",
                "select",
                "set",
                "some",
                "then",
                "time",
                "timestamp",
                "union",
                "using",
                "values",
                "varchar",
                "when",
                "where",
                // Relations a query declares with a column list
                "p", // DatabaseApplicationRoleCheck: unnest(...) AS p (prefix)
                "walk", // the recursive CTEs of the chart walks
            )
    }
}
