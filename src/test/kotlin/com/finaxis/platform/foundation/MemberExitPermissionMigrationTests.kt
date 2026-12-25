package com.finaxis.platform.foundation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `V97`'s permission section and template rewording (#547c), run again as the owner. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MemberExitPermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    private val jdbcTemplate: JdbcTemplate = database.ownerJdbcTemplate
    private val organisations = mutableListOf<UUID>()

    /** Re-grants the shared seed roles even when an assertion failed after a revoke. */
    @AfterEach
    fun restoreSharedSeedGrants() {
        runPermissionSection()
    }

    @AfterEach
    fun removeSeededOrganisations() {
        organisations.forEach { organisationId ->
            listOf("role_permission", "role").forEach { table ->
                jdbcTemplate.update(
                    "DELETE FROM $table WHERE organisation_id = ?",
                    organisationId,
                )
            }
            jdbcTemplate.update("DELETE FROM organisation WHERE id = ?", organisationId)
        }
        organisations.clear()
    }

    @Test
    fun `administrators receive the codes and no other seeded role does`() {
        val organisationId = seedOrganisation()
        val tenantAdmin = seedRole(organisationId, "TENANT_ADMIN", system = true)
        val customised = seedRole(organisationId, "TENANT_ADMIN_COPY", system = false)
        val auditor = seedRole(organisationId, "TENANT_AUDITOR", system = true)
        val administrators = listOf(tenantAdmin, LOCAL_ADMIN_ROLE, PLATFORM_SUPER_ADMIN)
        administrators.forEach(::revoke)
        administrators.forEach { role -> CODES.forEach { assertFalse(holds(role, it)) } }

        runPermissionSection()

        CODES.forEach { code ->
            administrators.forEach { role -> assertTrue(holds(role, code), "$role holds $code") }
            listOf(customised, auditor, PLATFORM_SUPPORT).forEach { role ->
                assertFalse(holds(role, code), "$role does not hold $code")
            }
        }
    }

    @Test
    fun `the default exit notice is reworded, and a rewritten one is left alone`() {
        val reworded = exitTemplates()
        reworded.values.forEach { (_, body) ->
            assertFalse("received" in body || "limepokelewa" in body, body)
        }
        try {
            setExitTemplates("en", "SMS", "{society_name}: Dear {member_name}. $OLD_ENGLISH")
            setExitTemplates(
                "en",
                "EMAIL",
                "Dear {member_name},\n\n$OLD_ENGLISH\n\n{society_name}",
            )
            setExitTemplates("sw", "SMS", REWRITTEN)
            setExitTemplates("sw", "EMAIL", REWRITTEN)

            runRewording()

            val after = exitTemplates()
            assertEquals(
                reworded.filterKeys { it.startsWith("en ") },
                after.filterKeys { it.startsWith("en ") },
            )
            after.filterKeys { it.startsWith("sw ") }.values.forEach { (_, body) ->
                assertEquals(REWRITTEN, body)
            }
        } finally {
            restore(reworded)
        }
    }

    @Test
    fun `a default whose subject was rewritten keeps its subject and body`() {
        val reworded = exitTemplates()
        val body = "Dear {member_name},\n\n$OLD_ENGLISH\n\n{society_name}"
        try {
            setExitTemplates("en", "EMAIL", body, subject = REWRITTEN)

            runRewording()

            assertEquals(REWRITTEN to body, exitTemplates().getValue("en EMAIL"))
        } finally {
            restore(reworded)
        }
    }

    /** "language channel" to subject and body of the platform's exit notice. */
    private fun exitTemplates(): Map<String, Pair<String?, String>> =
        jdbcTemplate
            .query(
                "SELECT language, channel, subject, body FROM notification_template " +
                    EXIT_DEFAULTS.removePrefix(" "),
            ) { row, _ ->
                "${row.getString("language")} ${row.getString("channel")}" to
                    (row.getString("subject") to row.getString("body"))
            }.toMap()
            .also { assertTrue(it.isNotEmpty()) }

    private fun restore(templates: Map<String, Pair<String?, String>>) =
        templates.forEach { (key, text) ->
            val (language, channel) = key.split(" ")
            setExitTemplates(language, channel, text.second, text.first)
        }

    private fun setExitTemplates(
        language: String,
        channel: String,
        body: String,
        subject: String? = OLD_SUBJECTS.getValue(language).takeIf { channel == "EMAIL" },
    ) {
        val changed =
            jdbcTemplate.update(
                "UPDATE notification_template SET subject = ?, body = ?$EXIT_DEFAULTS " +
                    "AND language = ? AND channel = ?",
                subject,
                body,
                language,
                channel,
            )
        assertEquals(1, changed)
    }

    private fun runRewording() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val start = file.indexOf(REWORDING_START)
        val end = file.indexOf(REWORDING_END, start)
        assertTrue(start > 0 && end > start, "the rewording is in $MIGRATION")
        jdbcTemplate.execute(file.substring(start, end + REWORDING_END.length))
    }

    @Test
    fun `a second run changes nothing`() {
        runPermissionSection()
        val first = snapshot()

        runPermissionSection()

        assertEquals(first, snapshot())
    }

    private fun snapshot(): List<Long> =
        listOf("permission", "permission_view_requirement", "role_permission").map {
            count("SELECT COUNT(*) FROM $it")
        }

    private fun count(sql: String): Long = jdbcTemplate.queryForObject(sql, Long::class.java)!!

    private fun holds(
        roleId: String,
        code: String,
    ): Boolean =
        count(
            "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                "ON p.id = rp.permission_id WHERE p.permission_code = '$code' " +
                "AND rp.role_id = '$roleId'::uuid",
        ) > 0L

    private fun revoke(roleId: String) {
        jdbcTemplate.update(
            "DELETE FROM role_permission WHERE role_id = ?::uuid AND permission_id IN " +
                "(SELECT id FROM permission WHERE permission_code IN " +
                "('member_exit.approve'))",
            roleId,
        )
    }

    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val start = file.indexOf(MARKER)
        assertTrue(start > 0, "the permission section marker exists in $MIGRATION")
        assertEquals(start, file.lastIndexOf(MARKER), "the marker occurs once")
        val end = file.indexOf(POST_CONDITIONS)
        assertTrue(end > start, "the post-conditions follow the grants in $MIGRATION")
        jdbcTemplate.execute(file.substring(start, end))
    }

    private fun seedOrganisation(): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone,
                status, activated_at, created_at, updated_at
            ) VALUES (?, ?, 'V97 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V97-" + id.toString().takeLast(12),
        )
        organisations += id
        return id
    }

    private fun seedRole(
        organisationId: UUID,
        roleCode: String,
        system: Boolean,
    ): String {
        val roleId = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO role (
                id, organisation_id, role_code, role_name, system_role, status, created_at,
                updated_at
            ) VALUES (?, ?, ?, ?, ?, 'ACTIVE', NOW(), NOW())
            """.trimIndent(),
            roleId,
            organisationId,
            roleCode,
            roleCode,
            system,
        )
        return roleId.toString()
    }

    private companion object {
        const val MIGRATION = "db/migration/V97__member_exit_completion.sql"
        const val MARKER = "INSERT INTO permission ("
        const val POST_CONDITIONS = "-- Post-conditions (the permission section)"
        const val REWORDING_START = "UPDATE public.notification_template t"
        const val REWORDING_END = "END;"
        const val REWRITTEN = "Ujumbe wa jukwaa {member_number}."
        const val EXIT_DEFAULTS =
            " WHERE organisation_id IS NULL AND event_code = 'member.exit.requested'"
        const val OLD_ENGLISH =
            "A request to end membership {member_number} has been received. If you have " +
                "questions, please contact our office."
        val OLD_SUBJECTS =
            mapOf(
                "en" to "Request to end membership received",
                "sw" to "Ombi la kusitisha uanachama limepokelewa",
            )
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT = "50000000-0000-0000-0000-000000000002"
        const val LOCAL_ADMIN_ROLE = "77777777-7777-7777-7777-777777777777"
        val CODES = listOf("member_exit.approve")
    }
}
