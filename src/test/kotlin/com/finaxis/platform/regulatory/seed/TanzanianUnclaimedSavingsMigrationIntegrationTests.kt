package com.finaxis.platform.regulatory.seed

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What `V135` publishes for Tanzania (#599, ADR 0068 O7), read as the owner: the version its own
 * run added, and runs of that section over the states a live installation may be in, each in a
 * transaction that is rolled back. The digest is judged by [PackVersionDigest], so the migration's
 * SQL form of the canonical text cannot drift from the application's.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TanzanianUnclaimedSavingsMigrationIntegrationTests(
    database: IsolatedPostgresDatabase,
) {
    private val owner: JdbcTemplate = database.ownerJdbcTemplate
    private val transactions = TransactionTemplate(database.ownerTransactionManager)

    private data class Version(
        val id: String,
        val number: Int,
        val status: String,
        val from: LocalDate,
        val to: LocalDate?,
        val digest: String,
    )

    @Test
    fun `each Tanzanian pack takes the values of regulation 62, over version 2 unchanged`() {
        packs.forEach { pack ->
            val (old, new) = versions(pack).filter { it.number in 2..3 }
            assertEquals("SUPERSEDED", old.status, pack)
            assertEquals(new.from.minusDays(1), old.to, pack)
            assertEquals("APPROVED", new.status, pack)
            assertTrue(new.from >= FIRST_START, pack)

            val added = parameters(new) - parameters(old).keys
            assertEquals(parameters(old), parameters(new) - added.keys, "$pack: version 2's values")
            assertEquals(published, added.mapValues { it.value.valueJson }, pack)
            assertTrue(added.values.all { it.sourceCitation.startsWith("GN 496 of 2014, reg 62(") })
            assertSound(pack, new)
            assertEquals(listOf("PROPOSE", "SUBMIT", "APPROVE"), transitions(new).take(3), pack)
            assertEquals("SUPERSEDE", transitions(old).last(), pack)
            assertEquals(6 + parameters(new).size, changes(new, "ADD"), pack)
            assertEquals(2, changes(old, "MODIFY"), pack)
        }
    }

    @Test
    fun `no Kenyan pack states when savings are unclaimed`() {
        listOf("KE-SASRA-DT", "KE-SASRA-NWDT").forEach { pack ->
            versions(pack).filter { it.number <= 3 }.forEach {
                assertTrue((parameters(it).keys intersect published.keys).isEmpty(), pack)
            }
        }
    }

    @Test
    fun `a second run changes nothing`() {
        rolledBack {
            val before = packs.map { versions(it) }
            owner.execute(packSection())
            assertEquals(before, packs.map { versions(it) })
        }
    }

    @Test
    fun `a live tenant takes the values from the day after its business date`() {
        rolledBack {
            reopenVersionTwo()
            bindATenant()
            setBusinessDates(LIVE_DATE)

            owner.execute(packSection())

            val (old, new) = versions(A).filter { it.number in 2..3 }
            assertEquals(LIVE_DATE, old.to)
            assertEquals(LIVE_DATE.plusDays(1), new.from)
            assertSound(A, new)
        }
    }

    @Test
    fun `a value platform people published is kept`() {
        rolledBack {
            reopenVersionTwo()
            val current = versions(A).last()
            addParameter(current, NOTICE, "INTEGER", "120", "GN 1 of 2027, reg 2")
            owner.update(
                "UPDATE public.regulatory_pack_version SET content_digest = ? WHERE id = ?::uuid",
                digest(A, current),
                current.id,
            )

            owner.execute(packSection())

            val new = versions(A).last()
            val written = parameters(new)
            assertEquals("120", written.getValue(NOTICE).valueJson)
            assertEquals("GN 1 of 2027, reg 2", written.getValue(NOTICE).sourceCitation)
            assertEquals("60", written.getValue("unclaimed_after_months").valueJson)
            assertSound(A, new)
        }
    }

    @Test
    fun `a pack whose content does not match its digest is left as it is`() {
        rolledBack {
            reopenVersionTwo()
            val current = versions(A).last()
            addParameter(current, NOTICE, "INTEGER", "120", "GN 1 of 2027, reg 2")

            owner.execute(packSection())

            assertEquals(current, versions(A).last())
            assertEquals(3, versions(B).last().number, "the other pack is not held back")
        }
    }

    /** The catalogue accepts [version] as it stands, and its digest is the application's own. */
    private fun assertSound(
        pack: String,
        version: Version,
    ) = assertEquals(digest(pack, version), version.digest, "$pack version ${version.number}")

    private fun digest(
        pack: String,
        version: Version,
    ): String {
        val licence =
            if (pack == A) RegulatoryLicenceClasses.TIER3A else RegulatoryLicenceClasses.TIER3B
        val checked =
            RegulatoryParameterCatalog.checkVersion(licence, parameters(version).values.toList())
        return PackVersionDigest.of(pack, version.number, version.from, checked.requireValid())
    }

    private fun rolledBack(block: () -> Unit) {
        transactions.execute { status ->
            block()
            status.setRollbackOnly()
        }
    }

    /** Takes `V135`'s version off both packs, so that they stand as `V66` left them. */
    private fun reopenVersionTwo() {
        packs.forEach { pack ->
            val (old, new) = versions(pack).filter { it.number in 2..3 }
            listOf(
                "DELETE FROM public.regulatory_pack_version_transition_log WHERE entity_id",
                "DELETE FROM public.regulatory_parameter WHERE pack_version_id",
                "DELETE FROM public.regulatory_pack_version WHERE id",
            ).forEach { owner.update("$it = ?::uuid", new.id) }
            owner.update(
                "UPDATE public.regulatory_pack_version " +
                    "SET status = 'APPROVED', effective_to = NULL WHERE id = ?::uuid",
                old.id,
            )
        }
    }

    /** Every tenant's business date: other classes commit bound tenants dated years ahead. */
    private fun setBusinessDates(date: LocalDate) {
        owner.update("UPDATE public.business_date SET current_business_date = ?", date)
    }

    private fun addParameter(
        version: Version,
        key: String,
        type: String,
        valueJson: String,
        citation: String,
    ) {
        owner.update(
            """
            INSERT INTO public.regulatory_parameter (pack_version_id, parameter_revision,
                parameter_key, value_type, value, source_citation, created_at)
            VALUES (?::uuid, 1, ?, ?, ?::jsonb, ?, now())
            """.trimIndent(),
            version.id,
            key,
            type,
            valueJson,
            citation,
        )
    }

    private fun versions(pack: String): List<Version> =
        owner.query(
            """
            SELECT v.id::text, v.version_number, v.status, v.effective_from, v.effective_to,
                   v.content_digest
            FROM public.regulatory_pack_version v
            JOIN public.regulatory_pack p ON p.id = v.pack_id
            WHERE p.pack_code = ?
            ORDER BY v.version_number
            """.trimIndent(),
            { row, _ ->
                Version(
                    row.getString("id"),
                    row.getInt("version_number"),
                    row.getString("status"),
                    row.getObject("effective_from", LocalDate::class.java),
                    row.getObject("effective_to", LocalDate::class.java),
                    row.getString("content_digest"),
                )
            },
            pack,
        )

    private fun parameters(version: Version): Map<String, ProposedParameter> =
        owner
            .query(
                """
                SELECT parameter_key, value_type, value::text, source_citation
                FROM public.regulatory_parameter
                WHERE pack_version_id = ?::uuid
                """.trimIndent(),
                { row, _ ->
                    ProposedParameter(
                        parameterKey = row.getString("parameter_key"),
                        valueType =
                            RegulatoryParameterValueType.valueOf(row.getString("value_type")),
                        valueJson = CanonicalJson.canonicalizeStored(row.getString("value")),
                        sourceCitation = row.getString("source_citation"),
                    )
                },
                version.id,
            ).associateBy { it.parameterKey }

    private fun transitions(version: Version): List<String> =
        owner.query(
            """
            SELECT transition_name FROM public.regulatory_pack_version_transition_log
            WHERE entity_id = ?::uuid ORDER BY created_at, id
            """.trimIndent(),
            { row, _ -> row.getString(1) },
            version.id,
        )

    private fun changes(
        version: Version,
        kind: String,
    ): Int? =
        owner.queryForObject(
            """
            SELECT count(*) FROM public.configuration_change
            WHERE entity_id = ?::uuid AND change_kind = ? AND actor_type = 'MIGRATION'
            """.trimIndent(),
            Int::class.java,
            version.id,
            kind,
        )

    /** Binds the bootstrap tenant to pack [A], in place of whatever binds it. */
    private fun bindATenant() {
        owner.update(
            """
            UPDATE public.organisation_regulatory_binding
            SET pack_id = (SELECT id FROM public.regulatory_pack WHERE pack_code = ?)
            WHERE organisation_id = '22222222-2222-2222-2222-222222222222'
            """.trimIndent(),
            A,
        )
    }

    /** Section 3 of the migration alone: the table before it exists already. */
    private fun packSection(): String =
        ClassPathResource(MIGRATION)
            .inputStream
            .use { it.readAllBytes().decodeToString() }
            .substringAfter("-- 3. The Tanzanian packs' next version")
            .substringAfter("\n")
            .substringBefore("-- 4. The permissions")

    private companion object {
        const val MIGRATION = "db/migration/V135__unclaimed_savings.sql"
        const val A = "TZ-TCDC-TIER3A"
        const val B = "TZ-TCDC-TIER3B"
        const val NOTICE = "unclaimed_notice_days"
        val FIRST_START: LocalDate = LocalDate.of(2027, 1, 2)
        val LIVE_DATE: LocalDate = LocalDate.of(2121, 3, 10)
        val packs = listOf(A, B)
        val published =
            mapOf(
                "savings_dormancy_months" to "12",
                "unclaimed_after_months" to "60",
                "unclaimed_after_months_renewing_term" to "60",
                "unclaimed_destination" to "\"SOCIETY_RESERVE\"",
                "unclaimed_needs_general_meeting" to "true",
                NOTICE to "90",
            )
    }
}
