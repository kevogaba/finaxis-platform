package com.finaxis.platform.regulatory.seed

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionInForceReads
import com.finaxis.platform.regulatory.application.resolution.ContentVerdict
import com.finaxis.platform.regulatory.application.resolution.PackVersionContentCheck
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * What `V66` wrote (readiness follow-up 3, Task 3.3), read back as the owner and compared with
 * [RegulatoryPackSeedV2] in both directions. The test changes nothing committed: the writes it
 * needs to reach the preconditions run in a transaction that is rolled back.
 *
 * Proven here: version 1 is superseded on 31-12-2026 and version 2 is approved from 01-01-2027 with
 * open end, revision 1 and the definition's digest; the content check (the same one #510 runs on
 * load) verifies version 2 to exactly the definition's parameters; the parameters are version 1's
 * plus `weekend_days`, in both directions; the log and change rows are #509's shape; `V66` writes
 * no `audit_event` row; a re-run, a bound tenant that has reached 2027-01-01 and a proposed version
 * 2 each SKIP the migration with nothing changed (ADR 0060 Q16, the fail-safe review F1).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPackSeedV2MigrationIntegrationTests(
    database: IsolatedPostgresDatabase,
    private val check: PackVersionContentCheck,
    private val packs: RegulatoryPackStore,
    private val versions: RegulatoryPackVersionInForceReads,
) {
    private val owner: JdbcTemplate = database.ownerJdbcTemplate
    private val transactions = TransactionTemplate(database.ownerTransactionManager)
    private val mapper = ObjectMapper()

    private val author: String = RegulatoryPackSeedV1.AUTHOR_SENTINEL.toString()
    private val approver: String = RegulatoryPackSeedV1.APPROVER_SENTINEL.toString()

    @Test
    fun `V66 supersedes each version 1 on 31-12-2026 and approves version 2 from 01-01-2027`() {
        RegulatoryPackSeedV2.packs.forEach { seed ->
            val v1 = versionRow(seed.packCode, 1)
            assertEquals("SUPERSEDED", v1["status"], seed.packCode)
            assertEquals("2026-12-31", v1["effective_to"], seed.packCode)
            assertEquals(1L, v1["row_version"], seed.packCode)
            assertEquals(approver, v1["updated_by"], seed.packCode)

            val v2 = versionRow(seed.packCode, RegulatoryPackSeedV2.VERSION_NUMBER)
            assertEquals("2027-01-01", v2["effective_from"], seed.packCode)
            // V100 supersedes the Kenyan ones.
            if (seed.marketCode != "KE") {
                assertEquals("APPROVED", v2["status"], seed.packCode)
                assertNull(v2["effective_to"], "${seed.packCode}: version 2 is open-ended")
            }
            assertEquals(1, v2["parameter_revision"], seed.packCode)
            assertEquals(seed.expectedDigest, v2["content_digest"], seed.packCode)
            assertEquals(author, v2["proposed_by"], seed.packCode)
            assertEquals(author, v2["submitted_by"], seed.packCode)
            assertEquals(approver, v2["approved_by"], seed.packCode)
            assertEquals(seed.changeSummary, v2["change_summary"], seed.packCode)
            assertNotNull(v2["approved_at"], seed.packCode)
        }
    }

    @Test
    fun `each v2 digest equals the definition's, and the content check verifies it`() {
        RegulatoryPackSeedV2.packs.forEach { seed ->
            val pack: RegulatoryPack = checkNotNull(packs.findByCode(seed.packCode))
            val version: RegulatoryPackVersion =
                checkNotNull(
                    versions.findInForce(pack.id, RegulatoryPackSeedV2.EFFECTIVE_FROM),
                ) { "${seed.packCode} has version 2 in force on 2027-01-01" }

            assertEquals(RegulatoryPackSeedV2.VERSION_NUMBER, version.versionNumber, seed.packCode)
            assertEquals(seed.expectedDigest, version.contentDigest, seed.packCode)
            val verdict = check.check(version, pack)
            val verified = assertIs<ContentVerdict.Verified>(verdict, seed.packCode)
            assertEquals(
                seed.parameters.map { it.key }.sorted(),
                verified.parameters.map { it.parameterKey }.sorted(),
                "${seed.packCode}: the verified keys are the definition's",
            )
        }
    }

    @Test
    fun `version 2's stored parameters are version 1's plus weekend_days, in both directions`() {
        RegulatoryPackSeedV2.packs.forEach { seed ->
            val stored = storedParameters(versionRow(seed.packCode, 2)["id"] as String)
            val expected = seed.parameters.associateBy { it.key }
            assertEquals(
                expected.keys.sorted(),
                stored.map { it["parameter_key"] as String }.sorted(),
                "${seed.packCode}: the v2 keys are exactly the definition's",
            )
            stored.forEach { row ->
                val key = row["parameter_key"] as String
                val want = expected.getValue(key)
                val where = "${seed.packCode} v2 $key"
                assertEquals(1, row["parameter_revision"], "$where: revision 1")
                assertEquals(want.valueType.name, row["value_type"], "$where: type")
                assertEquals(
                    want.canonicalValueJson,
                    CanonicalJson.canonicalizeStored(row["value"] as String),
                    "$where: canonical value",
                )
                assertEquals(want.citation, row["source_citation"], "$where: citation")
            }
            val weekend = stored.single { it["parameter_key"] == "weekend_days" }
            assertEquals("ADR 0060 Q16", weekend["source_citation"], seed.packCode)
            assertEquals(
                "[\"SATURDAY\",\"SUNDAY\"]",
                CanonicalJson.canonicalizeStored(weekend["value"] as String),
                seed.packCode,
            )
        }
    }

    @Test
    fun `the log rows and the change rows of version 2 are #509's shape`() {
        RegulatoryPackSeedV2.packs.forEach { seed ->
            val v1Id = versionRow(seed.packCode, 1)["id"] as String
            val v2Id = versionRow(seed.packCode, 2)["id"] as String

            val log = transitionLog(v2Id)
            assertEquals(
                listOf("PROPOSE", "SUBMIT", "APPROVE"),
                log.map { it["transition_name"] } - "SUPERSEDE",
            )
            val approve = log.single { it["transition_name"] == "APPROVE" }
            assertEquals(
                mapper.readTree(
                    """{"contentDigest":"${seed.expectedDigest}","parameterRevision":1,""" +
                        """"supersededVersionId":"$v1Id"}""",
                ),
                mapper.readTree(approve["metadata"] as String),
                "${seed.packCode}: the APPROVE metadata names its predecessor",
            )
            val v1Log = transitionLog(v1Id)
            val supersede = v1Log.single { it["transition_name"] == "SUPERSEDE" }
            assertEquals(
                mapper.readTree("""{"supersededBy":"$v2Id"}"""),
                mapper.readTree(supersede["metadata"] as String),
                "${seed.packCode}: the SUPERSEDE metadata names its successor",
            )
            assertEquals(approver, supersede["created_by"], seed.packCode)

            val added = changeRows(v2Id).filter { it["change_kind"] == "ADD" }
            assertEquals(6 + seed.parameters.size, added.size, "${seed.packCode}: ADD rows")
            assertEquals(
                setOf(
                    "regulatory_pack_version|pack_id",
                    "regulatory_pack_version|version_number",
                    "regulatory_pack_version|effective_from",
                    "regulatory_pack_version|change_summary",
                    "regulatory_pack_version|status",
                    "regulatory_pack_version|parameter_revision",
                ) + seed.parameters.map { "regulatory_parameter|${it.key}" },
                added.map { "${it["table_affected"]}|${it["column_affected"]}" }.toSet(),
                "${seed.packCode}: the added columns",
            )
            val effective = added.single { it["column_affected"] == "effective_from" }
            assertEquals("\"01-01-2027\"", effective["new_value"], seed.packCode)
            added.forEach { row ->
                assertEquals(approver, row["approved_by"], seed.packCode)
                assertEquals("MIGRATION", row["actor_type"], seed.packCode)
                assertNull(row["actor_user_id"], seed.packCode)
            }
        }
    }

    @Test
    fun `V66 writes no audit_event row for a version 2`() {
        RegulatoryPackSeedV2.packs.forEach { seed ->
            val id = versionRow(seed.packCode, 2)["id"]
            val count =
                owner.queryForObject(
                    "SELECT count(*) FROM public.audit_event WHERE entity_id::text = ?",
                    Int::class.java,
                    id,
                )
            assertEquals(0, count, "${seed.packCode}: no audit row names version 2")
        }
    }

    @Test
    fun `a re-run of V66 skips with nothing changed, since a version 2 already exists`() {
        val before = seededCounts()

        transactions.execute { owner.execute(migrationSql()) }

        assertEquals(before, seededCounts(), "the skipped re-run left the seeded rows as they were")
    }

    @Test
    fun `V66 skips with no change when a bound tenant reached 01-01-2027`() {
        val before = bootstrapBusinessDate()
        rolledBack {
            rollBackToVersionOneOnly()
            resetOtherBoundBusinessDates()
            bindBootstrapTenantPastNewYear()

            owner.execute(migrationSql())

            assertOnlyVersionOneHeld()
            assertEquals("2027-01-05", bootstrapBusinessDate(), "the skip left the bootstrap date")
        }
        assertEquals(before, bootstrapBusinessDate(), "the rollback left the bootstrap date")
    }

    @Test
    fun `a TZ-bound tenant dated 2027-02-01 skips the whole migration, every pack unchanged`() {
        rolledBack {
            rollBackToVersionOneOnly()
            resetOtherBoundBusinessDates()
            insertTzBoundTenantDatedFebruary()

            owner.execute(migrationSql())

            assertOnlyVersionOneHeld()
        }
    }

    @Test
    fun `a proposed version 2 on one pack skips the whole migration, every pack unchanged`() {
        rolledBack {
            rollBackToVersionOneOnly()
            resetOtherBoundBusinessDates()
            owner.update(
                """
                INSERT INTO public.regulatory_pack_version (
                    pack_id, version_number, status, effective_from, change_summary,
                    parameter_revision, proposed_by, created_at, created_by, updated_at, updated_by)
                SELECT p.id, 2, 'DRAFT', DATE '2027-06-01', 'Proposed for the test', 1, ?::uuid,
                       now(), ?::uuid, now(), ?::uuid
                FROM public.regulatory_pack p
                WHERE p.pack_code = 'KE-SASRA-DT'
                """.trimIndent(),
                author,
                author,
                author,
            )

            owner.execute(migrationSql())

            assertEquals(2, versionCount("KE-SASRA-DT"), "the proposed version 2 is left alone")
            RegulatoryPackSeedV2.packs.filter { it.packCode != "KE-SASRA-DT" }.forEach {
                assertEquals(1, versionCount(it.packCode), "${it.packCode}: nothing written")
            }
            assertEquals(0, weekendRowCount(), "no weekend_days row was written")
        }
    }

    /** Runs [block] in a transaction that is always rolled back, whatever `V66` does. */
    private fun rolledBack(block: () -> Unit) {
        transactions.execute { status ->
            block()
            status.setRollbackOnly()
        }
    }

    /**
     * Sets the business date of every tenant bound to a seeded pack, except the bootstrap tenant,
     * to 2026-12-01, for the caller's rolled-back transaction. Other classes commit tenants dated
     * past 2027-01-01; `V66` reads them all, so this makes the precondition's answer independent
     * of the shared database.
     */
    private fun resetOtherBoundBusinessDates() {
        owner.update(
            """
            UPDATE public.business_date
               SET current_business_date = DATE '2026-12-01'
             WHERE organisation_id IN (
                     SELECT r.organisation_id
                     FROM public.organisation_regulatory_binding r
                     JOIN public.regulatory_pack p ON p.id = r.pack_id
                     WHERE p.pack_code IN (?, ?, ?, ?))
               AND organisation_id <> ?::uuid
            """.trimIndent(),
            *seededCodes().toTypedArray(),
            BOOTSTRAP_ID,
        )
    }

    /**
     * Writes a tenant of market `TZ`, bound to `TZ-TCDC-TIER3A` from 2026-01-01 and dated
     * 2027-02-01, for the caller's rolled-back transaction. Written as the owner's plain SQL: the
     * `ownerDsl` of the shared database runs each statement on its own connection, outside the
     * transaction, so it would commit.
     */
    private fun insertTzBoundTenantDatedFebruary() {
        val id = uuidV7().toString()
        owner.update(
            """
            INSERT INTO public.organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone, status,
                created_at, updated_at)
            VALUES (?::uuid, ?, 'V66 fixture tenant', 'TZ', 'TZS', 'Africa/Dar_es_Salaam', 'DRAFT',
                    now(), now())
            """.trimIndent(),
            id,
            "v66-$id",
        )
        owner.update(
            """
            INSERT INTO public.business_date (organisation_id, current_business_date, status)
            VALUES (?::uuid, DATE '2027-02-01', 'OPEN')
            """.trimIndent(),
            id,
        )
        owner.update(
            """
            INSERT INTO public.organisation_regulatory_binding (
                id, organisation_id, pack_id, status, effective_from, requested_by, requested_at,
                approved_by, decided_at, created_at, updated_at)
            SELECT ?::uuid, ?::uuid, p.id, 'ACTIVE', DATE '2026-01-01', ?::uuid, now(), ?::uuid,
                   now(), now(), now()
              FROM public.regulatory_pack p
             WHERE p.pack_code = 'TZ-TCDC-TIER3A'
            """.trimIndent(),
            uuidV7().toString(),
            id,
            uuidV7().toString(),
            uuidV7().toString(),
        )
    }

    /** The business date of the bootstrap tenant, as text, read as the owner. */
    private fun bootstrapBusinessDate(): String? =
        owner.queryForObject(
            "SELECT current_business_date::text FROM public.business_date " +
                "WHERE organisation_id = ?::uuid",
            String::class.java,
            BOOTSTRAP_ID,
        )

    /** The four seeded pack codes, in the order `V66` loops them. */
    private fun seededCodes(): List<String> = RegulatoryPackSeedV1.packs.map { it.packCode }

    /**
     * Deletes version 2 of each pack, and `V100`'s of the Kenyan ones, and reopens version 1, for
     * the caller's rolled-back transaction, so the preconditions of `V66` see the state `V64` left.
     */
    private fun rollBackToVersionOneOnly() {
        // Scoped to the four seeded packs: the shared database holds other classes' versions.
        val seededVersions =
            """
            SELECT v.id FROM public.regulatory_pack_version v
            JOIN public.regulatory_pack p ON p.id = v.pack_id
            WHERE p.pack_code IN ('TZ-TCDC-TIER3A', 'TZ-TCDC-TIER3B', 'KE-SASRA-DT', 'KE-SASRA-NWDT')
            """.trimIndent()
        owner.update(
            """
            DELETE FROM public.regulatory_pack_version_transition_log
            WHERE entity_id IN (SELECT v.id FROM ($seededVersions) v)
              AND (transition_name = 'SUPERSEDE' OR entity_id IN (
                    SELECT w.id FROM public.regulatory_pack_version w WHERE w.version_number > 1))
            """.trimIndent(),
        )
        owner.update(
            """
            DELETE FROM public.regulatory_parameter
            WHERE pack_version_id IN (
                SELECT w.id FROM public.regulatory_pack_version w WHERE w.version_number > 1
                  AND w.id IN (SELECT v.id FROM ($seededVersions) v))
            """.trimIndent(),
        )
        owner.update(
            """
            DELETE FROM public.regulatory_pack_version
            WHERE version_number > 1 AND id IN (SELECT v.id FROM ($seededVersions) v)
            """.trimIndent(),
        )
        owner.update(
            """
            UPDATE public.regulatory_pack_version
               SET status = 'APPROVED', effective_to = NULL
             WHERE version_number = 1 AND id IN (SELECT v.id FROM ($seededVersions) v)
            """.trimIndent(),
        )
    }

    /**
     * Moves the bootstrap tenant's (`FINAXIS-LOCAL`) business date to 2027-01-05, for the caller's
     * rolled-back transaction. `V67` has already bound that tenant to `KE-SASRA-NWDT` from
     * 2026-07-04 (ADR 0060 Q17), so the tenant is bound and its date alone reaches 2027-01-01. A
     * second binding would overlap the one `V67` wrote, which the exclusion constraint refuses.
     */
    private fun bindBootstrapTenantPastNewYear() {
        owner.update(
            """
            UPDATE public.business_date
               SET current_business_date = DATE '2027-01-05'
             WHERE organisation_id = '22222222-2222-2222-2222-222222222222'
            """.trimIndent(),
        )
    }

    /** The migration SQL, read from the classpath. */
    private fun migrationSql(): String =
        ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }

    /** The number of versions [packCode] holds, read as the owner. */
    private fun versionCount(packCode: String): Int =
        owner.queryForObject(
            """
            SELECT count(*) FROM public.regulatory_pack_version v
            JOIN public.regulatory_pack p ON p.id = v.pack_id
            WHERE p.pack_code = ?
            """.trimIndent(),
            Int::class.java,
            packCode,
        ) ?: 0

    /** The weekend_days parameter rows of the four seeded packs. */
    private fun weekendRowCount(): Int =
        owner.queryForObject(
            """
            SELECT count(*) FROM public.regulatory_parameter r
            JOIN public.regulatory_pack_version v ON v.id = r.pack_version_id
            JOIN public.regulatory_pack p ON p.id = v.pack_id
            WHERE r.parameter_key = 'weekend_days' AND p.pack_code IN (?, ?, ?, ?)
            """.trimIndent(),
            Int::class.java,
            *seededCodes().toTypedArray(),
        ) ?: 0

    /** Every seeded pack holds exactly version 1, approved, and no weekend_days row exists. */
    private fun assertOnlyVersionOneHeld() {
        seededCodes().forEach { code ->
            assertEquals(1, versionCount(code), "$code holds only version 1")
            assertEquals("APPROVED", versionRow(code, 1)["status"], "$code: version 1 approved")
        }
        assertEquals(0, weekendRowCount(), "no weekend_days parameter row was written")
    }

    /** The version [number] of [packCode] as text, with its actors and digest. */
    private fun versionRow(
        packCode: String,
        number: Int,
    ): Map<String, Any?> =
        owner
            .queryForList(
                """
                SELECT v.id::text AS id, v.version_number, v.status,
                       v.effective_from::text AS effective_from,
                       v.effective_to::text AS effective_to, v.change_summary,
                       v.parameter_revision, v.content_digest::text AS content_digest,
                       v.row_version, v.proposed_by::text AS proposed_by,
                       v.submitted_by::text AS submitted_by, v.approved_by::text AS approved_by,
                       v.approved_at, v.updated_by::text AS updated_by
                FROM public.regulatory_pack_version v
                JOIN public.regulatory_pack p ON p.id = v.pack_id
                WHERE p.pack_code = ? AND v.version_number = ?
                """.trimIndent(),
                packCode,
                number,
            ).single()

    private fun storedParameters(versionId: String): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT parameter_key, parameter_revision, value_type, value::text AS value,
                   source_citation
            FROM public.regulatory_parameter
            WHERE pack_version_id = ?::uuid
            """.trimIndent(),
            versionId,
        )

    private fun transitionLog(versionId: String): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT transition_name, status_from, status_to, created_by::text AS created_by,
                   metadata_jsonb::text AS metadata
            FROM public.regulatory_pack_version_transition_log
            WHERE entity_id = ?::uuid
            ORDER BY created_at, id
            """.trimIndent(),
            versionId,
        )

    private fun changeRows(versionId: String): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT actor_type, actor_user_id::text AS actor_user_id, approved_by::text AS approved_by,
                   table_affected, column_affected, change_kind, new_value::text AS new_value
            FROM public.configuration_change
            WHERE entity_type = 'REGULATORY_PACK_VERSION' AND entity_id = ?::uuid
            """.trimIndent(),
            versionId,
        )

    /** The row counts a refused re-run must leave as they were. */
    private fun seededCounts(): List<Int> {
        val codes = RegulatoryPackSeedV1.packs.map { it.packCode }
        val versions =
            owner.queryForObject(
                """
                SELECT count(*) FROM public.regulatory_pack_version v
                JOIN public.regulatory_pack p ON p.id = v.pack_id
                WHERE p.pack_code IN (?, ?, ?, ?)
                """.trimIndent(),
                Int::class.java,
                *codes.toTypedArray(),
            )
        val parameters =
            owner.queryForObject(
                """
                SELECT count(*) FROM public.regulatory_parameter r
                JOIN public.regulatory_pack_version v ON v.id = r.pack_version_id
                JOIN public.regulatory_pack p ON p.id = v.pack_id
                WHERE p.pack_code IN (?, ?, ?, ?)
                """.trimIndent(),
                Int::class.java,
                *codes.toTypedArray(),
            )
        val log =
            owner.queryForObject(
                """
                SELECT count(*) FROM public.regulatory_pack_version_transition_log l
                JOIN public.regulatory_pack_version v ON v.id = l.entity_id
                JOIN public.regulatory_pack p ON p.id = v.pack_id
                WHERE p.pack_code IN (?, ?, ?, ?)
                """.trimIndent(),
                Int::class.java,
                *codes.toTypedArray(),
            )
        val changes =
            owner.queryForObject(
                "SELECT count(*) FROM public.configuration_change WHERE approved_by = ?::uuid",
                Int::class.java,
                approver,
            )
        return listOf(versions, parameters, log, changes).map { requireNotNull(it) }
    }

    private companion object {
        const val MIGRATION = "db/migration/V66__regulatory_seed_weekend_days_v2.sql"

        /** The bootstrap tenant `V3` seeds in every database; `V67` binds it to KE-SASRA-NWDT. */
        const val BOOTSTRAP_ID = "22222222-2222-2222-2222-222222222222"
    }
}
