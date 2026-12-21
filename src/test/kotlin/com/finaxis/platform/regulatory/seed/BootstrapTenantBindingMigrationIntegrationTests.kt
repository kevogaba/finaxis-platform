package com.finaxis.platform.regulatory.seed

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.query.RegulatoryActor
import com.finaxis.platform.regulatory.application.query.RegulatoryProfileQueryService
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Date
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What `V67` wrote (readiness follow-up 4, ADR 0060 Q17), read back as the owner. The bootstrap
 * tenant `FINAXIS-LOCAL` is bound to `KE-SASRA-NWDT` from its business date of `V3`, by the two
 * migration sentinels, with the change rows of an initial binding. The migration is re-run only
 * inside rolled-back transactions, so nothing committed changes.
 *
 * Proven here: one `ACTIVE` binding from 04-07-2026 with open end; its actors and its three `ADD`
 * change rows; no `audit_event` row; the policy resolves version 1 on that date; the regulatory
 * profile of the bootstrap tenant answers the pack (200, not `binding_missing`); a re-run leaves a
 * bound tenant alone; and a pending initial request is rejected and replaced.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BootstrapTenantBindingMigrationIntegrationTests(
    database: IsolatedPostgresDatabase,
    private val policy: RegulatoryPolicy,
    private val queries: RegulatoryProfileQueryService,
) {
    private val owner: JdbcTemplate = database.ownerJdbcTemplate
    private val transactions = TransactionTemplate(database.ownerTransactionManager)

    private val requester: String = RegulatoryPackSeedV1.AUTHOR_SENTINEL.toString()
    private val approver: String = RegulatoryPackSeedV1.APPROVER_SENTINEL.toString()

    @Test
    fun `V67 binds FINAXIS-LOCAL to KE-SASRA-NWDT from its business date`() {
        val binding = activeBinding()

        assertEquals("KE-SASRA-NWDT", binding["pack_code"])
        assertEquals(
            LocalDate.of(2026, 7, 4),
            (binding["effective_from"] as Date).toLocalDate(),
        )
        assertNull(binding["effective_to"])
    }

    @Test
    fun `the binding's actors are the two migration sentinels, its change rows are three ADDs`() {
        val binding = activeBinding()
        val bindingId = binding["id"].toString()

        assertEquals(requester, binding["requested_by"].toString())
        assertEquals(approver, binding["approved_by"].toString())

        val rows =
            owner.queryForList(
                """
                SELECT c.column_affected, c.change_kind, c.actor_type, c.approved_by, c.module,
                       c.entity_type, c.table_affected, c.new_value #>> '{}' AS new_text
                  FROM public.configuration_change c
                 WHERE c.entity_id::text = ? AND c.organisation_id = '$BOOTSTRAP_ID'::uuid
                """.trimIndent(),
                bindingId,
            )
        assertEquals(3, rows.size, "pack_id, status and effective_from: $rows")
        assertEquals(
            setOf("pack_id", "status", "effective_from"),
            rows.map { it["column_affected"] }.toSet(),
        )
        rows.forEach { row ->
            assertEquals("ADD", row["change_kind"])
            assertEquals("MIGRATION", row["actor_type"])
            assertEquals(approver, row["approved_by"].toString())
            assertEquals("regulatory", row["module"])
            assertEquals("ORGANISATION_REGULATORY_BINDING", row["entity_type"])
            assertEquals("organisation_regulatory_binding", row["table_affected"])
        }
        val byColumn = rows.associate { it["column_affected"] to it["new_text"] }
        assertEquals("ACTIVE", byColumn["status"])
        assertEquals("04-07-2026", byColumn["effective_from"])
        assertEquals(binding["pack_id"].toString(), byColumn["pack_id"])
    }

    @Test
    fun `V67 writes no audit_event row`() {
        val bindingId = activeBinding()["id"].toString()

        val count =
            owner.queryForObject(
                "SELECT count(*) FROM public.audit_event WHERE entity_id::text = ?",
                Int::class.java,
                bindingId,
            )

        assertEquals(0, count, "no audit row names the migrated binding")
    }

    @Test
    fun `the policy resolves the bootstrap tenant's version 1 of KE-SASRA-NWDT on 2026-07-04`() {
        val snapshot = policy.forTenant(BOOTSTRAP_ORGANISATION, LocalDate.of(2026, 7, 4))

        val version1 =
            owner.queryForObject(
                """
                SELECT v.id::text FROM public.regulatory_pack_version v
                  JOIN public.regulatory_pack p ON p.id = v.pack_id
                 WHERE p.pack_code = 'KE-SASRA-NWDT' AND v.version_number = 1
                """.trimIndent(),
                String::class.java,
            )
        assertEquals(1, snapshot.versionNumber)
        assertEquals(version1, snapshot.packVersionId.toString())
    }

    @Test
    fun `the regulatory profile of the bootstrap tenant answers the pack, not binding_missing`() {
        val profile =
            withRequestContext {
                queries.profile(RegulatoryActor(LOCAL_ADMINISTRATOR), BOOTSTRAP_ORGANISATION)
            }

        assertEquals("KE-SASRA-NWDT", profile.pack.packCode)
        assertEquals("KE", profile.pack.marketCode)
        assertEquals(listOf("en"), profile.supportedLanguages)
    }

    @Test
    fun `a re-run leaves a bound tenant alone`() {
        val before = bindingRows()
        val changesBefore = changeRowCount()

        rolledBack { owner.execute(migrationSql()) }

        assertEquals(before, bindingRows(), "the bound tenant's binding rows are unchanged")
        assertEquals(changesBefore, changeRowCount(), "no change row is written on a re-run")
    }

    @Test
    fun `a pending initial request is rejected and replaced`() {
        rolledBack {
            owner.update(
                """
                DELETE FROM public.organisation_regulatory_binding
                 WHERE organisation_id = '$BOOTSTRAP_ID'::uuid
                """.trimIndent(),
            )
            val pendingId =
                owner.queryForObject(
                    """
                    INSERT INTO public.organisation_regulatory_binding (
                        organisation_id, pack_id, effective_from, status, requested_by,
                        requested_at, created_at, updated_at
                    )
                    SELECT '$BOOTSTRAP_ID'::uuid, p.id, NULL, 'PENDING_APPROVAL', ?::uuid, now(),
                           now(), now()
                      FROM public.regulatory_pack p
                     WHERE p.pack_code = 'KE-SASRA-NWDT'
                    RETURNING id::text
                    """.trimIndent(),
                    String::class.java,
                    "00000000-0000-0000-0000-00000000abcd",
                )
            assertNotNull(pendingId)

            owner.execute(migrationSql())

            val pending =
                owner.queryForMap(
                    """
                    SELECT status, approved_by::text AS approved_by, decision_reason
                      FROM public.organisation_regulatory_binding WHERE id::text = ?
                    """.trimIndent(),
                    pendingId,
                )
            assertEquals("REJECTED", pending["status"])
            assertEquals(approver, pending["approved_by"])
            assertTrue(pending["decision_reason"].toString().contains("Superseded by V67"))

            val replacement = activeBinding()
            assertEquals(
                LocalDate.of(2026, 7, 4),
                (replacement["effective_from"] as Date).toLocalDate(),
            )

            val modify =
                owner.queryForList(
                    """
                    SELECT change_kind, old_value #>> '{}' AS old_text,
                           new_value #>> '{}' AS new_text
                      FROM public.configuration_change
                     WHERE entity_id::text = ? AND column_affected = 'status'
                    """.trimIndent(),
                    pendingId,
                )
            assertEquals(1, modify.size)
            assertEquals("MODIFY", modify.single()["change_kind"])
            assertEquals("PENDING_APPROVAL", modify.single()["old_text"])
            assertEquals("REJECTED", modify.single()["new_text"])
        }
    }

    /** The bootstrap tenant's one ACTIVE binding, read as the owner, with its pack's code. */
    private fun activeBinding(): Map<String, Any?> =
        checkNotNull(
            owner
                .queryForList(
                    """
                    SELECT r.id::text AS id, r.pack_id::text AS pack_id, p.pack_code,
                           r.effective_from, r.effective_to, r.requested_by::text AS requested_by,
                           r.approved_by::text AS approved_by
                      FROM public.organisation_regulatory_binding r
                      JOIN public.regulatory_pack p ON p.id = r.pack_id
                     WHERE r.organisation_id = '$BOOTSTRAP_ID'::uuid AND r.status = 'ACTIVE'
                    """.trimIndent(),
                ).singleOrNull(),
        ) { "the bootstrap tenant has no ACTIVE binding" }

    private fun bindingRows(): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT id::text AS id, status, pack_id::text AS pack_id, effective_from, effective_to,
                   row_version
              FROM public.organisation_regulatory_binding
             WHERE organisation_id = '$BOOTSTRAP_ID'::uuid
             ORDER BY id
            """.trimIndent(),
        )

    private fun changeRowCount(): Int =
        owner.queryForObject(
            """
            SELECT count(*) FROM public.configuration_change
             WHERE organisation_id = '$BOOTSTRAP_ID'::uuid
            """.trimIndent(),
            Int::class.java,
        ) ?: 0

    /** Runs [block] in a transaction that is always rolled back, so nothing it writes persists. */
    private fun rolledBack(block: () -> Unit) {
        transactions.execute { status ->
            block()
            status.setRollbackOnly()
        }
    }

    /** The migration SQL, read from the classpath. */
    private fun migrationSql(): String =
        ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }

    private companion object {
        const val MIGRATION = "db/migration/V67__bind_bootstrap_tenant_to_nwdt.sql"

        /** The bootstrap tenant `V3` seeds in every database. */
        const val BOOTSTRAP_ID = "22222222-2222-2222-2222-222222222222"
        val BOOTSTRAP_ORGANISATION: UUID = UUID.fromString(BOOTSTRAP_ID)

        /** The bootstrap tenant's `local.admin`, a full tenant administrator (V3, V23). */
        val LOCAL_ADMINISTRATOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
    }
}
