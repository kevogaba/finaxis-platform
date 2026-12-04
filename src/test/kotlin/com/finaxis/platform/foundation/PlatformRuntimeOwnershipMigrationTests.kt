package com.finaxis.platform.foundation

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.core.io.ClassPathResource
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertTrue

/**
 * `V44` asserts that schema `platform_runtime` belongs to the role Flyway migrates as (#391).
 *
 * The migration file itself, read from the classpath, runs as the owner of a scratch database on
 * the shared server (the superuser, as Flyway does in every test context): it accepts a schema the
 * migrating role owns, any number of times, and refuses, with the operator step, a schema another
 * role owns or a missing one.
 */
class PlatformRuntimeOwnershipMigrationTests {
    private lateinit var scratch: IsolatedPostgresDatabase
    private val otherRole = "platform_runtime_other_${sequence.incrementAndGet()}"

    @BeforeEach
    fun scratchDatabase() {
        scratch = SharedTestContainers.newDatabase()
        SharedTestContainers.executeAsSuperuser("CREATE ROLE $otherRole NOLOGIN")
    }

    @AfterEach
    fun dropScratch() {
        scratch.close()
        SharedTestContainers.executeAsSuperuser("DROP ROLE IF EXISTS $otherRole")
    }

    @Test
    fun `a schema the migrating role owns passes, and re-running it changes nothing`() {
        scratch.ownerDsl.execute("CREATE SCHEMA platform_runtime")

        repeat(2) { runMigration() }
    }

    @Test
    fun `a schema another role owns is refused with the operator step`() {
        scratch.ownerDsl.execute("CREATE SCHEMA platform_runtime AUTHORIZATION $otherRole")

        val message = refusal()
        assertTrue("owned by $otherRole, not by the migrating role" in message, message)
        assertTrue("ALTER SCHEMA platform_runtime OWNER TO" in message, message)
    }

    @Test
    fun `a missing schema is refused`() {
        val message = refusal()
        assertTrue("schema platform_runtime does not exist" in message, message)
    }

    private fun refusal(): String {
        val failure = assertThrows<Exception> { runMigration() }
        return generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") {
            it.message.orEmpty()
        }
    }

    private fun runMigration() {
        scratch.ownerDsl.execute(
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() },
        )
    }

    private companion object {
        val sequence = AtomicInteger()
        const val MIGRATION = "db/migration/V44__platform_runtime_owned_by_migrating_role.sql"
    }
}
