package com.finaxis.platform.regulatory.seed

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.packs.JsonValues
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What `V64` wrote, read back as the owner and compared with [RegulatoryPackSeedV1] in both
 * directions (#511, Task 3). The test reads only the four seeded pack codes and changes nothing:
 * the one act that writes, a second run of `V64`, runs in a transaction that is rolled back.
 * Since `V66` (readiness follow-up 3) each pack also holds version 2; version 1 is superseded by
 * it, which the tests here read as the state after both migrations. Version 2 is read by
 * `RegulatoryPackSeedV2MigrationIntegrationTests`.
 *
 * Proven here: the packs, each version 1's columns (`row_version` is `1`, stamped once by `V66`'s
 * supersession, not `2` as a service-written version has), the stored parameters
 * (`parameter_revision` 1, canonical value, type and citation), the digests, the three
 * transition-log rows (`PROPOSE`, `SUBMIT`, `APPROVE`, with #509's metadata; the rows are read
 * ordered by `created_at, id`), the
 * actors (the two sentinels, never a user and never `SystemActor`), the `ADD` change rows (six
 * version columns and one row per parameter, the `effective_from` literal `01-01-2026`), that no
 * `audit_event` row names a seeded id, and that a re-run is refused before it writes.
 *
 * Not proven here, and documented: the change rows and the `PROPOSE` and `SUBMIT` rows carry no
 * `content_digest` change row, because a seeded version is approved in one migration and no
 * service wrote its digest as a `MODIFY`. The verifier reads the stored rows, not this change log.
 *
 * The re-run refusal (Task 3, `a re-run of V64 ...`) asserts the `V64:` prefix, the pack-exists
 * message and the unchanged counts. V64 refuses a bound tenant only when the binding table holds a
 * row (ADR 0060 Q2), so an empty table, or none, reaches the pack check. The two binding tests roll
 * back their own table and row, and prove the row refusal and the empty pass.
 *
 * Known inconsistency, a follow-up on #509 and not changed by #511: the `effective_from` change row
 * is `dd-MM-yyyy` (#504's `ConfigurationValues` contract, which V64 follows), but #509's `PROPOSE`
 * writes `LocalDate.toString()` (ISO). So `proposalColumns` of #509 is not reused here; this test
 * asserts the literal `01-01-2026` the migration writes.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPackSeedMigrationIntegrationTests(
    database: IsolatedPostgresDatabase,
) {
    private val owner: JdbcTemplate = database.ownerJdbcTemplate
    private val transactions = TransactionTemplate(database.ownerTransactionManager)
    private val mapper = ObjectMapper()

    private val author: String = RegulatoryPackSeedV1.AUTHOR_SENTINEL.toString()
    private val approver: String = RegulatoryPackSeedV1.APPROVER_SENTINEL.toString()

    @Test
    fun `V64 seeds exactly the four packs, active, with their names`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val rows = packRows(seed.packCode)
            assertEquals(1, rows.size, "${seed.packCode} is seeded once")
            val row = rows.single()
            assertEquals(seed.marketCode, row["market_code"], seed.packCode)
            assertEquals(seed.regulator, row["regulator"], seed.packCode)
            assertEquals(seed.licenceClass, row["licence_class"], seed.packCode)
            assertEquals(seed.name, row["name"], seed.packCode)
            assertEquals("ACTIVE", row["status"], seed.packCode)
            assertEquals(author, row["created_by"], "${seed.packCode} created by the author")
            assertEquals(author, row["updated_by"], "${seed.packCode} updated by the author")
        }
    }

    @Test
    fun `each pack's version 1 is approved from 2026-01-01 and superseded by V66 on 31-12-2026`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            // V66's version 2 everywhere, and V100's version 3 of the Kenyan packs.
            val expected = if (seed.marketCode == "KE") 3 else 2
            assertEquals(expected, versionsOf(seed).size, seed.packCode)
            val version = versionOf(seed)
            assertEquals(1, version["version_number"], seed.packCode)
            assertEquals("SUPERSEDED", version["status"], seed.packCode)
            assertEquals(1, version["parameter_revision"], seed.packCode)
            assertEquals(
                RegulatoryPackSeedV1.EFFECTIVE_FROM.toString(),
                version["effective_from"],
                seed.packCode,
            )
            assertEquals(
                RegulatoryPackSeedV2.V1_EFFECTIVE_TO.toString(),
                version["effective_to"],
                "${seed.packCode} closes the day before version 2",
            )
            assertEquals(seed.changeSummary, version["change_summary"], seed.packCode)
            assertEquals(1L, version["row_version"], "${seed.packCode}: V66 stamps it once")
            assertEquals(author, version["proposed_by"], seed.packCode)
            assertEquals(author, version["submitted_by"], seed.packCode)
            assertEquals(approver, version["approved_by"], seed.packCode)
            assertEquals(author, version["created_by"], seed.packCode)
            assertEquals(approver, version["updated_by"], seed.packCode)
            assertNotNull(version["submitted_at"], seed.packCode)
            assertNotNull(version["approved_at"], seed.packCode)
        }
    }

    @Test
    fun `each pack's version 1 digest is the definition's, unchanged by V66`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            assertEquals(seed.expectedDigest, versionOf(seed)["content_digest"], seed.packCode)
        }
    }

    @Test
    fun `the stored parameters equal the definition in both directions`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val stored = storedParameters(versionOf(seed)["id"] as String)
            val expected = seed.parameters.associateBy { it.key }
            assertEquals(
                expected.keys.sorted(),
                stored.map { it["parameter_key"] as String }.sorted(),
                "${seed.packCode}: the seeded keys are exactly the definition's",
            )
            assertEquals(expected.size, stored.size, "${seed.packCode}: no key twice")
            stored.forEach { row ->
                val key = row["parameter_key"] as String
                val want = expected.getValue(key)
                val where = "${seed.packCode} $key"
                assertEquals(1, row["parameter_revision"], "$where: revision 1")
                assertEquals(want.valueType.name, row["value_type"], "$where: type")
                assertEquals(
                    want.canonicalValueJson,
                    CanonicalJson.canonicalizeStored(row["value"] as String),
                    "$where: canonical value",
                )
                assertEquals(want.citation, row["source_citation"], "$where: citation")
                assertEquals(author, row["created_by"], "$where: created by the author")
            }
        }
    }

    @Test
    fun `version 1's log is PROPOSE, SUBMIT, APPROVE, then SUPERSEDE from V66, per #509`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val log = transitionLog(versionOf(seed)["id"] as String)
            assertEquals(
                listOf("PROPOSE", "SUBMIT", "APPROVE", "SUPERSEDE"),
                log.map { it["transition_name"] },
                "${seed.packCode}: four rows, in order",
            )
            val successor = checkNotNull(versionOf(seed, number = 2)["id"]) as String
            val digest = seed.expectedDigest
            val expectedRows =
                listOf(
                    ExpectedLog(
                        "PROPOSE",
                        "DRAFT",
                        "DRAFT",
                        author,
                        mapOf("versionNumber" to 1, "parameterRevision" to 1) +
                            ("parameterCount" to seed.parameters.size),
                    ),
                    ExpectedLog(
                        "SUBMIT",
                        "DRAFT",
                        "PENDING_APPROVAL",
                        author,
                        mapOf("contentDigest" to digest, "parameterRevision" to 1),
                    ),
                    ExpectedLog(
                        "APPROVE",
                        "PENDING_APPROVAL",
                        "APPROVED",
                        approver,
                        mapOf("contentDigest" to digest, "parameterRevision" to 1),
                    ),
                    ExpectedLog(
                        "SUPERSEDE",
                        "APPROVED",
                        "SUPERSEDED",
                        approver,
                        mapOf("supersededBy" to successor),
                    ),
                )
            log.zip(expectedRows).forEach { (actual, expected) ->
                val where = "${seed.packCode} ${expected.name}"
                assertEquals(expected.from, actual["status_from"], "$where: from")
                assertEquals(expected.to, actual["status_to"], "$where: to")
                assertEquals(expected.actor, actual["created_by"], "$where: actor")
                assertEquals(expected.actor, actual["updated_by"], "$where: updated by")
                assertNull(actual["reason"], "$where: no reason")
                assertEquals(
                    mapper.valueToTree<JsonNode>(expected.metadata),
                    mapper.readTree(actual["metadata"] as String),
                    "$where: metadata (integers are JSON integers)",
                )
            }
        }
    }

    @Test
    fun `the actors are the two sentinels, and neither is a user, SystemActor or nil`() {
        val sentinels = listOf(author, approver)
        listOf(RegulatoryPackSeedV1.AUTHOR_SENTINEL, RegulatoryPackSeedV1.APPROVER_SENTINEL)
            .forEach { sentinel ->
                assertNotEquals(SystemActor.ID, sentinel, "a sentinel is not SystemActor")
                assertNotEquals(PLATFORM_NIL, sentinel, "a sentinel is not the nil UUID")
            }
        val userRows =
            owner.queryForObject(
                "SELECT count(*) FROM public.user_account WHERE id::text IN (?, ?)",
                Int::class.java,
                author,
                approver,
            )
        assertEquals(0, userRows, "a sentinel is never a user account")
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val version = versionOf(seed)
            assertEquals(author, version["created_by"], "${seed.packCode} version created by")
            assertEquals(approver, version["updated_by"], "${seed.packCode} version updated by")
            storedParameters(version["id"] as String).forEach { row ->
                assertEquals(author, row["created_by"], "${seed.packCode} parameter created by")
            }
            transitionLog(version["id"] as String).forEach { row ->
                assertTrue(row["created_by"] in sentinels, "${seed.packCode} log actor")
            }
        }
    }

    @Test
    fun `the change rows are the approval's ADD rows under the platform organisation`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val versionId = versionOf(seed)["id"] as String
            val packId = packRows(seed.packCode).single()["id"] as String
            val all = changeRows(versionId)
            val supersession = all.filter { it["change_kind"] == "MODIFY" }
            val rows = all.filter { it["change_kind"] == "ADD" }
            assertEquals(6 + seed.parameters.size, rows.size, "${seed.packCode}: ADD change rows")
            assertEquals(
                listOf("effective_to", "status"),
                supersession.map { it["column_affected"] }.sortedBy { it as String },
                "${seed.packCode}: V66's two supersession rows",
            )
            supersession.forEach { row ->
                val where = "${seed.packCode} ${row["column_affected"]} (supersession)"
                assertEquals("regulatory_pack_version", row["table_affected"], where)
                assertEquals(approver, row["approved_by"], where)
                assertEquals("MIGRATION", row["actor_type"], where)
            }
            val statusRow = supersession.single { it["column_affected"] == "status" }
            assertEquals("\"APPROVED\"", statusRow["old_value"], "${seed.packCode} status old")
            assertEquals("\"SUPERSEDED\"", statusRow["new_value"], "${seed.packCode} status new")
            val endRow = supersession.single { it["column_affected"] == "effective_to" }
            assertEquals("null", endRow["old_value"], "${seed.packCode} end was JSON null")
            assertEquals("\"31-12-2026\"", endRow["new_value"], "${seed.packCode} end new")
            rows.forEach { row ->
                val where = "${seed.packCode} ${row["column_affected"]}"
                assertEquals(PLATFORM, row["organisation_id"], where)
                assertEquals("MIGRATION", row["actor_type"], where)
                assertNull(row["actor_user_id"], "$where: no user")
                assertEquals(approver, row["approved_by"], where)
                assertEquals("regulatory", row["module"], where)
                assertEquals("REGULATORY_PACK_VERSION", row["entity_type"], where)
                assertEquals("ADD", row["change_kind"], where)
                assertNull(row["old_value"], "$where: no old value")
                assertEquals(false, row["value_masked"], where)
                assertNull(row["request_id"], where)
            }
            val actual =
                rows.associate { row ->
                    val key = "${row["table_affected"]}|${row["column_affected"]}"
                    key to mapper.readTree(row["new_value"] as String)
                }
            val expected = expectedChangeValues(seed, packId)
            assertEquals(expected.keys, actual.keys, "${seed.packCode}: the changed columns")
            expected.forEach { (key, value) ->
                assertEquals(value, actual.getValue(key), "${seed.packCode} $key: new value")
            }
            assertTrue(
                rows.none { it["column_affected"] == "content_digest" },
                "${seed.packCode}: no content_digest change row (documented above)",
            )
        }
    }

    @Test
    fun `V64 writes no audit_event row for a seeded pack or version`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val ids = listOf(packRows(seed.packCode).single()["id"], versionOf(seed)["id"])
            ids.forEach { id ->
                val count =
                    owner.queryForObject(
                        "SELECT count(*) FROM public.audit_event WHERE entity_id::text = ?",
                        Int::class.java,
                        id,
                    )
                assertEquals(0, count, "${seed.packCode}: no audit row names $id")
            }
        }
    }

    @Test
    fun `a re-run of V64 is refused before it writes anything`() {
        val before = seededCounts()

        // The binding guard must pass, so the rolled-back transaction empties the table first;
        // then the pack-exists precondition is the one a re-run trips.
        val refused =
            assertFailsWith<DataAccessException> {
                transactions.execute {
                    owner.execute(BINDINGS_CLEARED_DML)
                    owner.execute(migrationSql())
                }
            }
        val message = messageOf(refused)
        assertTrue(message.contains("V64:"), "the refusal is V64's: $message")
        assertTrue(message.contains("already exists"), "the pack-exists precondition: $message")
        assertEquals(before, seededCounts(), "the refused re-run left the seeded rows as they were")
    }

    @Test
    fun `V64 refuses to run while organisation_regulatory_binding holds a row`() {
        val refused =
            assertFailsWith<DataAccessException> {
                transactions.execute {
                    owner.execute(BINDINGS_CLEARED_DML)
                    insertBoundTenantRow()
                    owner.execute(migrationSql())
                }
            }
        val message = messageOf(refused)
        assertTrue(message.contains("V64:"), "the refusal is V64's: $message")
        assertTrue(message.contains("holds a row"), "the binding-row refusal: $message")
        assertTrue(message.contains("merge #511 before #512"), "the merge-order hint: $message")
        assertFalse(message.contains("already exists"), "the binding guard fires first: $message")
    }

    @Test
    fun `an empty organisation_regulatory_binding passes V64's binding guard`() {
        val refused =
            assertFailsWith<DataAccessException> {
                transactions.execute {
                    owner.execute(BINDINGS_CLEARED_DML)
                    owner.execute(migrationSql())
                }
            }
        val message = messageOf(refused)
        assertTrue(message.contains("V64:"), "the refusal is V64's: $message")
        assertFalse(
            message.contains("holds a row"),
            "an empty table is not a bound tenant: $message",
        )
        assertTrue(
            message.contains("already exists"),
            "the pack-exists precondition refuses the re-run after the binding guard: $message",
        )
    }

    /**
     * Inserts one `ACTIVE` binding of the PLATFORM organisation to a seeded pack, as the owner, for
     * the caller's rolled-back transaction. Its requester and approver are the two sentinels, so
     * the row satisfies the table's CHECKs.
     */
    private fun insertBoundTenantRow() {
        owner.update(
            """
            INSERT INTO public.organisation_regulatory_binding (
                organisation_id, pack_id, effective_from, status, requested_by, requested_at,
                approved_by, decided_at, created_at, updated_at
            )
            SELECT '00000000-0000-0000-0000-000000000000', p.id, DATE '2053-01-01', 'ACTIVE',
                   ?::uuid, now(), ?::uuid, now(), now(), now()
            FROM public.regulatory_pack p
            WHERE p.pack_code = 'KE-SASRA-NWDT'
            """.trimIndent(),
            author,
            approver,
        )
    }

    /** The text of `V64`, read from the classpath. */
    private fun migrationSql(): String =
        ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }

    /**
     * The PostgreSQL error text of a refusal: the messages of its `SQLException` causes only. The
     * Spring wrapper's own message carries the whole script, whose comments and messages repeat
     * the words a test looks for, so it is not read.
     */
    private fun messageOf(refused: Throwable): String =
        generateSequence<Throwable>(refused) { it.cause }
            .filterIsInstance<SQLException>()
            .joinToString(" | ") { it.message.orEmpty() }

    /** The regulatory pack rows for [packCode] (zero or one). */
    private fun packRows(packCode: String): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT id::text AS id, market_code, regulator, licence_class, name, status,
                   created_by::text AS created_by, updated_by::text AS updated_by
            FROM public.regulatory_pack
            WHERE pack_code = ?
            """.trimIndent(),
            packCode,
        )

    /** The version [number] of [seed]'s pack (1 by default), with its actors and digest as text. */
    private fun versionOf(
        seed: SeedPack,
        number: Int = 1,
    ): Map<String, Any?> = versionsOf(seed).single { it["version_number"] == number }

    /** Every version of [seed]'s pack, ordered by version number, as text. */
    private fun versionsOf(seed: SeedPack): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT v.id::text AS id, v.version_number, v.status,
                   v.effective_from::text AS effective_from,
                   v.effective_to::text AS effective_to, v.change_summary,
                   v.parameter_revision, v.content_digest::text AS content_digest,
                   v.row_version,
                   v.proposed_by::text AS proposed_by, v.submitted_by::text AS submitted_by,
                   v.submitted_at, v.approved_by::text AS approved_by,
                   v.approved_at, v.created_by::text AS created_by,
                   v.updated_by::text AS updated_by
            FROM public.regulatory_pack_version v
            JOIN public.regulatory_pack p ON p.id = v.pack_id
            WHERE p.pack_code = ?
            ORDER BY v.version_number
            """.trimIndent(),
            seed.packCode,
        )

    private fun storedParameters(versionId: String): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT parameter_key, parameter_revision, value_type, value::text AS value,
                   source_citation, created_by::text AS created_by
            FROM public.regulatory_parameter
            WHERE pack_version_id = ?::uuid
            """.trimIndent(),
            versionId,
        )

    /** The version's transition rows, ordered by `created_at` and then `id`. */
    private fun transitionLog(versionId: String): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT transition_name, status_from, status_to, created_by::text AS created_by,
                   updated_by::text AS updated_by, metadata_jsonb::text AS metadata, reason
            FROM public.regulatory_pack_version_transition_log
            WHERE entity_id = ?::uuid
            ORDER BY created_at, id
            """.trimIndent(),
            versionId,
        )

    private fun changeRows(versionId: String): List<Map<String, Any?>> =
        owner.queryForList(
            """
            SELECT organisation_id::text AS organisation_id, actor_type,
                   actor_user_id::text AS actor_user_id, approved_by::text AS approved_by,
                   module, entity_type, table_affected, column_affected, change_kind,
                   old_value::text AS old_value, new_value::text AS new_value,
                   value_masked, request_id
            FROM public.configuration_change
            WHERE entity_type = 'REGULATORY_PACK_VERSION' AND entity_id = ?::uuid
            """.trimIndent(),
            versionId,
        )

    /**
     * What the approval would have written for [seed] (decision G): the six version columns, then
     * each parameter as `JsonValues.citedValue` shapes it, keyed by `table|column`.
     */
    private fun expectedChangeValues(
        seed: SeedPack,
        packId: String,
    ): Map<String, JsonNode> {
        val columns =
            linkedMapOf(
                "pack_id" to packId,
                "version_number" to 1,
                "effective_from" to "01-01-2026",
                "change_summary" to seed.changeSummary,
                "status" to "APPROVED",
                "parameter_revision" to 1,
            ).mapKeys { "regulatory_pack_version|${it.key}" }
        val parameters =
            seed.parameters.associate { parameter ->
                "regulatory_parameter|${parameter.key}" to
                    JsonValues.citedValue(
                        parameter.valueType,
                        parameter.canonicalValueJson,
                        parameter.citation,
                    )
            }
        return (columns + parameters).mapValues { mapper.valueToTree(it.value) }
    }

    /**
     * The row counts a refused re-run must leave as they were: packs, versions, parameters, the
     * transition log, and the approval's change rows.
     */
    private fun seededCounts(): List<Int> {
        val codes = RegulatoryPackSeedV1.packs.map { it.packCode }
        val packs =
            owner.queryForObject(
                "SELECT count(*) FROM public.regulatory_pack WHERE pack_code IN (?, ?, ?, ?)",
                Int::class.java,
                *codes.toTypedArray(),
            )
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
        return listOf(packs, versions, parameters, log, changes).map { requireNotNull(it) }
    }

    /** One transition row the migration must write, in the order the log reads it. */
    private data class ExpectedLog(
        val name: String,
        val from: String,
        val to: String,
        val actor: String,
        val metadata: Map<String, Any>,
    )

    private companion object {
        const val MIGRATION = "db/migration/V64__regulatory_seed_packs_v1.sql"

        /**
         * Empties `organisation_regulatory_binding` (`V65`, #512) for the rest of the caller's
         * rolled-back transaction, so no other test class's committed binding is seen.
         */
        const val BINDINGS_CLEARED_DML = "DELETE FROM public.organisation_regulatory_binding"

        val PLATFORM: String = UUID(0L, 0L).toString()
        val PLATFORM_NIL: UUID = UUID(0L, 0L)
    }
}
