package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.common.id.uuidV7
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `V52`'s rekey of `uq_gl_account_control_kind` over the class and the currency (#446, ADR 0056),
 * proved on a scratch database migrated to `V51` and holding the control accounts an upgraded
 * installation has: one per class, all functional. The migration is not re-runnable, so it runs
 * once on a copy of that database; the key it leaves is also exercised by
 * [ControlAccountSchemaIntegrationTests] on the shared schema.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ControlAccountCurrencyMigrationIntegrationTests(
    private val flyway: Flyway,
) {
    private val scratchName = "v52_${uuidV7().toString().replace("-", "")}"
    private lateinit var scratch: JdbcTemplate
    private lateinit var organisationId: UUID

    @BeforeAll
    fun migrateScratchDatabase() {
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $scratchName")
        val source = dataSource()
        scratch = JdbcTemplate(source)
        configured(source).target("51").load().migrate()
        organisationId = seedOrganisation()
        control("2100", "SAVINGS_DEPOSITS", "KES", flagged = false)
        control("2200", "SHARE_CAPITAL", "KES", flagged = false)
        configured(source).target("latest").load().migrate()
    }

    @AfterAll
    fun dropScratchDatabase() {
        SharedTestContainers.executeAsSuperuser("DROP DATABASE $scratchName WITH (FORCE)")
    }

    @Test
    fun `existing control accounts survive and the key is over class and currency`() {
        val definition =
            scratch.queryForObject(
                "SELECT indexdef FROM pg_indexes " +
                    "WHERE schemaname = 'public' AND indexname = 'uq_gl_account_control_kind'",
                String::class.java,
            )!!
        assertTrue("currency_code" in definition, definition)
        assertEquals(
            2,
            scratch.queryForObject(
                "SELECT count(*) FROM public.gl_account WHERE is_control_account",
                Int::class.java,
            ),
        )
    }

    @Test
    fun `a second currency of a class is admitted and a repeated pair is refused`() {
        control("2101", "SAVINGS_DEPOSITS", "USD")

        assertFailsWith<DuplicateKeyException> { control("2102", "SAVINGS_DEPOSITS", "USD") }
        assertFailsWith<DuplicateKeyException> { control("2103", "SAVINGS_DEPOSITS", "KES") }
    }

    /**
     * One control account. [flagged] is whether the schema already has `is_monetary` (`V54`): the
     * two seeded before the migration do not, the later inserts must set it.
     */
    private fun control(
        code: String,
        kind: String,
        currency: String,
        flagged: Boolean = true,
    ) {
        val column = if (flagged) "is_monetary, " else ""
        val value = if (flagged) "FALSE, " else ""
        scratch.update(
            """
            INSERT INTO public.gl_account (
                organisation_id, account_code, account_name, account_class, account_usage,
                currency_code, manual_posting_allowed, is_control_account,
                control_subledger_kind, status, ${column}created_at, updated_at
            )
            VALUES (
                ?, ?, ?, 'LIABILITY', 'POSTABLE', ?, FALSE, TRUE, ?, 'ACTIVE', ${value}NOW(),
                NOW()
            )
            """.trimIndent(),
            organisationId,
            code,
            "Account $code",
            currency,
            kind,
        )
    }

    private fun seedOrganisation(): UUID =
        scratch.queryForObject(
            """
            INSERT INTO organisation (
                tenant_code, display_name, country_code, base_currency_code, timezone, status,
                created_at, updated_at
            )
            VALUES (?, 'V52 tenant', 'KE', 'KES', 'Africa/Nairobi', 'ACTIVE', NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            "v52-${uuidV7()}",
        )!!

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
}
