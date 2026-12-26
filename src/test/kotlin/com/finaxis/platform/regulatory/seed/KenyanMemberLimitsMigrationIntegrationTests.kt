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
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What `V100` writes (ADR 0060 Q19), read as the owner: the version its own run added, and
 * runs over the states a live installation may be in, each in a transaction that is rolled back.
 * Every version written is judged by the catalogue and its digest by [PackVersionDigest], so the
 * migration's SQL form of the canonical text cannot drift from the application's.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class KenyanMemberLimitsMigrationIntegrationTests(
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
    fun `each Kenyan pack takes the reviewed values, over version 2 unchanged`() {
        licences.forEach { (pack, dormancy) ->
            val (old, new) = versions(pack).filter { it.number in 2..3 }
            assertEquals("SUPERSEDED", old.status, pack)
            assertEquals(new.from.minusDays(1), old.to, pack)
            assertEquals("APPROVED", new.status, pack)
            assertTrue(new.from >= FIRST_START, pack)

            val added = parameters(new) - parameters(old).keys
            assertEquals(parameters(old), parameters(new) - added.keys, "$pack: version 2's values")
            assertEquals(
                mapOf(
                    NOTICE to "60",
                    DORMANCY to "$dormancy",
                    DOCUMENTS to """["ADMISSION_PERMISSION"]""",
                ),
                added.mapValues { it.value.valueJson },
                pack,
            )
            assertSound(pack, new)
            assertEquals(listOf("PROPOSE", "SUBMIT", "APPROVE"), transitions(new).take(3), pack)
            assertEquals("SUPERSEDE", transitions(old).last(), pack)
            assertEquals(6 + parameters(new).size, changes(new, "ADD"), pack)
            assertEquals(2, changes(old, "MODIFY"), pack)
        }
    }

    @Test
    fun `a second run changes nothing`() {
        rolledBack {
            val before = licences.keys.map { versions(it) }
            owner.execute(migrationSql())
            assertEquals(before, licences.keys.map { versions(it) })
        }
    }

    @Test
    fun `a live tenant takes the values from the day after its business date`() {
        rolledBack {
            reopenVersionTwo()
            setBusinessDates(LIVE_DATE)

            owner.execute(migrationSql())

            val (old, new) = versions(NWDT).filter { it.number in 2..3 }
            assertEquals(LIVE_DATE, old.to)
            assertEquals(LIVE_DATE.plusDays(1), new.from)
            assertSound(NWDT, new)
        }
    }

    @Test
    fun `values platform people published are kept, and only what is missing is added`() {
        rolledBack {
            reopenVersionTwo()
            setBusinessDates(LocalDate.of(2026, 7, 4))
            val current = versions(NWDT).last()
            addParameter(current, NOTICE, "INTEGER", "30", "LN 1 of 2027, reg 2")
            addParameter(current, DOCUMENTS, "ENUM", """["MANDATE"]""", OWNER_DECISION)
            owner.update(
                "UPDATE public.regulatory_pack_version SET content_digest = ? WHERE id = ?::uuid",
                digest(NWDT, current),
                current.id,
            )

            owner.execute(migrationSql())

            val new = versions(NWDT).last()
            val written = parameters(new)
            assertEquals("30", written.getValue(NOTICE).valueJson)
            assertEquals("LN 1 of 2027, reg 2", written.getValue(NOTICE).sourceCitation)
            assertEquals("12", written.getValue(DORMANCY).valueJson)
            assertEquals(
                """["MANDATE","ADMISSION_PERMISSION"]""",
                written.getValue(DOCUMENTS).valueJson,
            )
            assertTrue(written.getValue(DOCUMENTS).sourceCitation.startsWith(OWNER_DECISION))
            assertEquals(
                maxOf(FIRST_START, LocalDate.now(ZoneOffset.UTC).plusDays(1)),
                new.from,
            )
            assertSound(NWDT, new)
        }
    }

    @Test
    fun `a pack whose content does not match its digest is left as it is`() {
        rolledBack {
            reopenVersionTwo()
            val current = versions(NWDT).last()
            addParameter(current, NOTICE, "INTEGER", "30", "LN 1 of 2027, reg 2")

            owner.execute(migrationSql())

            assertEquals(current, versions(NWDT).last())
            assertEquals(3, versions(DT).last().number, "the other pack is not held back")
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
            if (pack == DT) RegulatoryLicenceClasses.DT else RegulatoryLicenceClasses.NWDT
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

    /** Takes `V100`'s version off both packs, so that they stand as `V66` left them. */
    private fun reopenVersionTwo() {
        licences.keys.forEach { pack ->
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

    private fun migrationSql(): String =
        ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }

    private companion object {
        const val MIGRATION = "db/migration/V100__regulatory_seed_kenyan_member_limits.sql"
        const val DT = "KE-SASRA-DT"
        const val NWDT = "KE-SASRA-NWDT"
        const val NOTICE = "max_exit_notice_days"
        const val DORMANCY = "min_dormancy_months"
        const val DOCUMENTS = "entity_required_documents"
        const val OWNER_DECISION = "owner decision 23-12-2026"
        val FIRST_START: LocalDate = LocalDate.of(2027, 1, 2)
        val LIVE_DATE: LocalDate = LocalDate.of(2041, 3, 10)

        /** Each pack and the fewest dormant months its market's law allows. */
        val licences = mapOf(DT to 6, NWDT to 12)
    }
}
