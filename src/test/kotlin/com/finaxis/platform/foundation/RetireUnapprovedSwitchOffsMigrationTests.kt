package com.finaxis.platform.foundation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * `V109` and `V112` (ADR 0066) close the current `false` of the switches they name (user
 * invitations and branch creation, then share reversals) and leave every other row alone. Each case
 * runs in a transaction that is rolled back.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RetireUnapprovedSwitchOffsMigrationTests(
    private val jdbcTemplate: JdbcTemplate,
    transactionManager: PlatformTransactionManager,
) {
    private val transactionTemplate = TransactionTemplate(transactionManager)

    @Test
    fun `only the current false of the two switches is closed, and a re-run changes nothing`() {
        inRolledBackTransaction {
            val off = seedOrganisation()
            val invitesOff = insertSetting(off, INVITES, "false", PAST)
            val branchesOff = insertSetting(off, BRANCHES, "false", PAST)
            val periodOff = insertSetting(off, PERIOD_CLOSE, "false", PAST)
            val notice = insertSetting(off, NOTICE, "false", PAST)
            val on = seedOrganisation()
            val invitesOn = insertSetting(on, INVITES, "true", PAST)
            val periodOn = insertSetting(on, PERIOD_CLOSE, "true", PAST)
            val future = insertSetting(on, BRANCHES, "false", FUTURE)

            runMigration()

            val closed = effectiveTo(invitesOff)
            assertNotNull(closed)
            assertNotNull(effectiveTo(branchesOff))
            assertNotNull(effectiveTo(future), "a future-dated false is closed after it starts")
            assertNull(effectiveTo(periodOff), "off is period close's default")
            assertNull(effectiveTo(notice), "not a maker-checker switch")
            assertNull(effectiveTo(invitesOn))
            assertNull(effectiveTo(periodOn))

            runMigration()

            assertEquals(closed, effectiveTo(invitesOff))
        }
    }

    @Test
    fun `V112 closes only the current false of the share-reversal switch`() {
        inRolledBackTransaction {
            val off = seedOrganisation()
            val reversalsOff = insertSetting(off, REVERSALS, "false", PAST)
            val invitesOff = insertSetting(off, INVITES, "false", PAST)
            val on = seedOrganisation()
            val reversalsOn = insertSetting(on, REVERSALS, "true", PAST)

            runMigration(SHARE_REVERSALS_MIGRATION)

            val closed = effectiveTo(reversalsOff)
            assertNotNull(closed)
            assertNull(effectiveTo(invitesOff), "V109's to close")
            assertNull(effectiveTo(reversalsOn))

            runMigration(SHARE_REVERSALS_MIGRATION)

            assertEquals(closed, effectiveTo(reversalsOff))
        }
    }

    private fun effectiveTo(id: UUID): Any? =
        jdbcTemplate.queryForObject(
            "SELECT effective_to FROM organisation_setting WHERE id = ?",
            { rs, _ -> rs.getTimestamp(1) },
            id,
        )

    private fun runMigration(script: String = OLDER_SWITCHES_MIGRATION) {
        val sql =
            ClassPathResource("db/migration/$script")
                .inputStream
                .use { String(it.readAllBytes()) }
        jdbcTemplate.execute(sql)
    }

    private fun seedOrganisation(): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone,
                status, created_at, updated_at
            ) VALUES (?, ?, 'V109 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW())
            """.trimIndent(),
            id,
            "V109-" + id,
        )
        return id
    }

    private fun insertSetting(
        organisationId: UUID,
        key: String,
        value: String,
        effectiveFrom: String,
    ): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation_setting (
                id, organisation_id, setting_key, setting_value, value_type, effective_from,
                created_at, updated_at
            ) VALUES (?, ?, ?, ?::jsonb, 'BOOLEAN', ?::timestamptz, NOW(), NOW())
            """.trimIndent(),
            id,
            organisationId,
            key,
            "\"$value\"",
            effectiveFrom,
        )
        return id
    }

    private fun inRolledBackTransaction(block: () -> Unit) =
        transactionTemplate.executeWithoutResult { transaction ->
            transaction.setRollbackOnly()
            block()
        }

    private companion object {
        const val OLDER_SWITCHES_MIGRATION =
            "V109__retire_unapproved_maker_checker_switch_offs.sql"
        const val SHARE_REVERSALS_MIGRATION =
            "V112__retire_unapproved_share_reversal_switch_offs.sql"
        const val REVERSALS = "require_maker_checker_for_share_reversals"
        const val PAST = "2026-01-01T00:00:00Z"
        const val FUTURE = "2999-01-01T00:00:00Z"
        const val INVITES = "require_maker_checker_for_user_invites"
        const val BRANCHES = "require_maker_checker_for_branch_creation"
        const val PERIOD_CLOSE = "require_maker_checker_for_period_close"
        const val NOTICE = "member_contact_change_notice_enabled"
    }
}
