package com.finaxis.platform.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DatabaseApplicationRoleCheck] against roles that are neither the owner nor a superuser (#391):
 * each privilege wider than what `V42` leaves the application role on a narrowed table
 * ([NarrowedTablePrivileges]) refuses the start, as do ownership of the ledger by an ordinary role
 * and membership of a non-superuser owner. Starter-managed tables left in schema `public` are
 * logged at `ERROR` with the operator step and never stop the start; `OFF` logs nothing.
 *
 * Each case builds a scratch database on the shared server whose narrowed tables are owned by the
 * superuser, a fresh LOGIN role granted what `V42` grants, and then the one grant under test, and
 * refreshes a context holding only the check on a pool connected as that role.
 */
class DatabaseApplicationRolePrivilegeCheckTests {
    private lateinit var scratch: IsolatedPostgresDatabase
    private val detach = mutableListOf<() -> Unit>()
    private val login = "role_check_login_${sequence.incrementAndGet()}"
    private val ownerRole = "role_check_owner_${sequence.incrementAndGet()}"

    @BeforeEach
    fun scratchDatabase() {
        scratch = SharedTestContainers.newDatabase()
        SharedTestContainers.executeAsSuperuser(
            "CREATE ROLE $login LOGIN PASSWORD '$PASSWORD'",
            "CREATE ROLE $ownerRole NOLOGIN",
        )
        val tables = NarrowedTablePrivileges.TABLES.keys
        owner(
            "REVOKE CREATE ON SCHEMA public FROM PUBLIC",
            "GRANT USAGE ON SCHEMA public TO $login",
            *tables
                .map {
                    "CREATE TABLE public.$it (id INT, status TEXT, source_reference TEXT, " +
                        "line_count INT)"
                }.toTypedArray(),
            *NarrowedTablePrivileges.TABLES
                .map { (table, narrowed) ->
                    "GRANT ${narrowed.tablePrivileges.joinToString()} ON public.$table TO $login"
                }.toTypedArray(),
            "GRANT UPDATE (status) ON public.posting_request TO $login",
            "GRANT UPDATE (status) ON public.control_account_reconciliation_run TO $login",
        )
    }

    @AfterEach
    fun dropScratch() {
        detach.forEach { it() }
        scratch.close()
        SharedTestContainers.executeAsSuperuser(
            "DROP ROLE IF EXISTS $login",
            "DROP ROLE IF EXISTS $ownerRole",
        )
    }

    @Test
    fun `a role holding exactly what V42 leaves it starts`() {
        contextAsLogin().run { context -> assertNull(context.startupFailure) }
    }

    @ParameterizedTest(name = "{0} on {1} is refused")
    @CsvSource(
        "UPDATE, journal_entry",
        "UPDATE, journal_line",
        "DELETE, journal_line",
        "DELETE, posting_request",
        "TRUNCATE, journal_entry",
        "TRUNCATE, control_account_reconciliation_run",
        "DELETE, gl_account",
        "UPDATE, audit_event",
        "TRUNCATE, audit_event",
    )
    fun `a table-level write beyond V42's is refused`(
        privilege: String,
        table: String,
    ) {
        owner("GRANT $privilege ON public.$table TO $login")

        contextAsLogin().run { context ->
            val message = refusal(context)
            assertTrue("it holds $privilege on $table" in message, message)
        }
    }

    @Test
    fun `a column-level UPDATE on the journal header is refused`() {
        // line_count is the column V50's line-count key and V46's commit check trust (ADR 0052).
        owner("GRANT UPDATE (line_count) ON public.journal_entry TO $login")

        contextAsLogin().run { context ->
            val message = refusal(context)
            assertTrue("it may UPDATE journal_entry (line_count)" in message, message)
        }
    }

    @Test
    fun `a column-level UPDATE beyond posting_request's documented columns is refused`() {
        owner("GRANT UPDATE (source_reference) ON public.posting_request TO $login")

        contextAsLogin().run { context ->
            val message = refusal(context)
            assertTrue("it may UPDATE posting_request (source_reference)" in message, message)
            assertFalse("status" in message, "a documented column is not a reason: $message")
        }
    }

    @Test
    fun `an ordinary role that owns journal_line is refused without being called a superuser`() {
        owner("ALTER TABLE public.journal_line OWNER TO $login")

        contextAsLogin().run { context ->
            val message = refusal(context)
            assertTrue("it owns journal_line" in message, message)
            assertFalse("superuser" in message, message)
        }
    }

    @Test
    fun `a member of a non-superuser owner of journal_line is refused`() {
        owner("ALTER TABLE public.journal_line OWNER TO $ownerRole")
        SharedTestContainers.executeAsSuperuser("GRANT $ownerRole TO $login")

        contextAsLogin().run { context ->
            val message = refusal(context)
            assertTrue("it is a member of the role that owns journal_line" in message, message)
            assertFalse("it owns journal_line" in message, message)
            assertFalse("superuser" in message, message)
        }
    }

    @Test
    fun `starter-managed tables left in schema public are logged at ERROR and the start goes on`() {
        owner(
            "CREATE TABLE public.outbox_record (id INT)",
            "CREATE TABLE public.jobrunr_jobs (id INT)",
        )

        val errors = capture()
        contextAsLogin().run { context ->
            assertNull(context.startupFailure, "starter tables in public never stop the start")
        }

        val message = errors.single()
        assertTrue("jobrunr_jobs, outbox_record" in message, message)
        assertTrue("platform_runtime" in message, message)
        assertTrue("docs/operations/coolify-deployment.md" in message, message)
        assertFalse(
            "modify the ledger" in message,
            "starter tables are not a ledger privilege: $message",
        )
    }

    @Test
    fun `a ledger refusal still holds when starter tables are also in public`() {
        owner(
            "CREATE TABLE public.jobrunr_jobs (id INT)",
            "GRANT DELETE ON public.journal_line TO $login",
        )

        val errors = capture()
        contextAsLogin().run { context ->
            val message = refusal(context)
            assertTrue("it holds DELETE on journal_line" in message, message)
            assertFalse("jobrunr_jobs" in message, "the refusal is the ledger's alone: $message")
        }
        assertTrue(errors.single().contains("jobrunr_jobs"), errors.toString())
    }

    @Test
    fun `WARN starts a role holding a wider privilege and logs the finding`() {
        owner("GRANT DELETE ON public.journal_entry TO $login")

        val errors = capture()
        contextAsLogin()
            .withPropertyValues("finaxis.database.application-role-check=WARN")
            .run { context -> assertNull(context.startupFailure) }

        assertTrue(errors.single().contains("it holds DELETE on journal_entry"), errors.toString())
    }

    @Test
    fun `OFF starts with a wider privilege and starter tables in public and logs nothing`() {
        owner(
            "GRANT DELETE ON public.journal_entry TO $login",
            "GRANT UPDATE (line_count) ON public.journal_entry TO $login",
            "CREATE TABLE public.event_publication (id INT)",
        )

        val errors = capture()
        contextAsLogin()
            .withPropertyValues("finaxis.database.application-role-check=OFF")
            .run { context -> assertNull(context.startupFailure) }

        assertTrue(errors.isEmpty(), errors.toString())
    }

    /** The check's ERROR lines, from now until the test ends. */
    private fun capture(): List<String> {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        checkLogger.addAppender(appender)
        detach += { checkLogger.detachAppender(appender) }
        return object : AbstractList<String>() {
            private fun lines() =
                appender.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }

            override val size: Int get() = lines().size

            override fun get(index: Int): String = lines()[index]
        }
    }

    private fun refusal(context: AssertableApplicationContext): String {
        val failure = assertNotNull(context.startupFailure, "the role must not start")
        val message =
            generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") {
                it.message.orEmpty()
            }
        assertFalse(PASSWORD in message, "the message must not echo a credential")
        assertFalse("jdbc:" in message, "the message must not echo the URL")
        return message
    }

    private fun owner(vararg statements: String) = statements.forEach(scratch.ownerDsl::execute)

    private fun contextAsLogin(): ApplicationContextRunner {
        val pool: DataSource = DriverManagerDataSource(scratch.jdbcUrl, login, PASSWORD)
        return ApplicationContextRunner()
            .withUserConfiguration(CheckOnly::class.java)
            .withBean(DataSource::class.java, { pool })
    }

    private companion object {
        val sequence = AtomicInteger()
        val checkLogger =
            LoggerFactory.getLogger(DatabaseApplicationRoleCheck::class.java) as Logger
        const val PASSWORD = "role-check-test-password"
    }
}
