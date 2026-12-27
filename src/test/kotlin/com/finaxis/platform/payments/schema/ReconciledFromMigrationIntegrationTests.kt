package com.finaxis.platform.payments.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.common.id.uuidV7
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The day `V121` gives an account already in use (#579): the business date on which it was
 * approved, whatever the clock said. A scratch database is migrated to `V120` and given accounts.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ReconciledFromMigrationIntegrationTests(
    private val flyway: Flyway,
) {
    private val scratchName = "v121_${uuidV7().toString().replace("-", "")}"
    private lateinit var scratch: JdbcTemplate

    @BeforeEach
    fun createScratchDatabase() {
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $scratchName")
        val (user, password) = SharedTestContainers.superuser
        scratch =
            JdbcTemplate(
                DriverManagerDataSource(SharedTestContainers.jdbcUrl(scratchName), user, password),
            )
    }

    @AfterEach
    fun dropScratchDatabase() {
        SharedTestContainers.executeAsSuperuser("DROP DATABASE $scratchName WITH (FORCE)")
    }

    @Test
    fun `an account counts from the business date of its approval`() {
        migrateTo("120")
        val between = approvedBy("2026-03-10T09:00Z")
        history(between, "2026-03-01T08:00Z", from = null, to = "2026-02-20")
        history(between, "2026-03-09T08:00Z", from = "2026-02-20", to = "2026-02-21")
        history(between, "2026-03-11T08:00Z", from = "2026-02-21", to = "2026-02-22")
        val before = approvedBy("2026-03-10T09:00Z")
        history(before, "2026-03-11T08:00Z", from = "2026-02-21", to = "2026-02-22")
        val unmoved = approvedBy("2026-03-10T09:00Z")
        current(unmoved, "2026-02-18")
        val undated = approvedBy("2026-03-10T09:00Z")

        migrateTo("121")

        assertEquals(
            mapOf<UUID, String?>(
                between to "2026-02-21",
                before to "2026-02-21",
                unmoved to "2026-02-18",
                undated to "2026-03-10",
            ),
            listOf(between, before, unmoved, undated).associateWith { reconciledFrom(it) },
        )
    }

    private fun reconciledFrom(organisation: UUID): String? =
        scratch.queryForObject(
            "SELECT reconciled_from::text FROM public.settlement_account WHERE organisation_id = ?",
            String::class.java,
            organisation,
        )

    /** An account approved [at], of a tenant that is only an identifier here; the tenant. */
    private fun approvedBy(at: String): UUID =
        uuidV7().also {
            plant(
                """
                INSERT INTO public.settlement_account
                    (organisation_id, code, name, kind, branch_id, currency_code, mapping_set_id,
                     gl_account_id, statement_expected, status, proposed_by, proposed_at,
                     decided_by, decided_at, created_at, updated_at)
                VALUES ('$it', 'MAIN', 'Main', 'BANK', '$it', 'KES', '$it', '$it', FALSE,
                    'APPROVED', '${uuidV7()}', '$at', '${uuidV7()}', '$at', '$at', '$at')
                """,
            )
        }

    private fun history(
        organisation: UUID,
        at: String,
        from: String?,
        to: String,
    ) = plant(
        """
        INSERT INTO public.business_date_history
            (organisation_id, event_type, to_status, from_business_date, to_business_date,
             occurred_at, created_at)
        VALUES ('$organisation', 'ADVANCED', 'OPEN', ${from?.let { "'$it'" } ?: "NULL"}, '$to',
            '$at', '$at')
        """,
    )

    private fun current(
        organisation: UUID,
        date: String,
    ) = plant(
        """
        INSERT INTO public.business_date (organisation_id, current_business_date, status)
        VALUES ('$organisation', '$date', 'OPEN')
        """,
    )

    /** Writes a row without the rows it refers to, which the backfill never reads. */
    private fun plant(sql: String) =
        scratch.execute(
            "SET session_replication_role = replica; ${sql.trimIndent()}; " +
                "SET session_replication_role = DEFAULT",
        )

    private fun migrateTo(version: String) {
        Flyway
            .configure()
            .configuration(flyway.configuration)
            .configuration(mapOf("flyway.postgresql.transactional.lock" to "false"))
            .dataSource(scratch.dataSource)
            .target(version)
            .load()
            .migrate()
    }
}
