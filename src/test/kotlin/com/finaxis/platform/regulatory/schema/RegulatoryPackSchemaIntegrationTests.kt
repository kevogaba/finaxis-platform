package com.finaxis.platform.regulatory.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.CHECKER
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.DIGEST
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.MAKER
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.ParameterDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import kotlin.test.assertEquals

/**
 * `V59` (#503, ADR 0060) on the context's schema, through the application's own connection: every
 * shape check refuses its row, the exclusion constraint keeps approved and superseded versions of
 * one pack off each other's dates, at most one version per pack is in preparation, and the
 * application role holds exactly the grants the ERD names.
 *
 * Every refused row starts from a valid row and changes one column, so exactly one constraint can
 * fire. The database is shared between the context's test classes, so each pack has its own
 * licence class.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPackSchemaIntegrationTests(
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val ownerDsl: DSLContext = database.ownerDsl
    private val fixture = RegulatorySchemaFixture(dsl, ownerDsl)
    private val suffix = uuidV7().toString().takeLast(6).uppercase()

    /** Writes a pack as the owner, exactly as [draft] states it. */
    private fun ownerInsertPack(draft: PackDraft) {
        fixture.insertPackRow(draft)
    }

    @Test
    fun `a pack's code agrees with its parts and each shape check refuses its row`() {
        val pack = fixture.insertPack()
        assertViolates("chk_regulatory_pack_code") {
            ownerInsertPack(PackDraft(packCode = "TZ-TST-OTHER", licenceClass = "LX1$suffix"))
        }
        assertViolates("chk_regulatory_pack_market") {
            ownerInsertPack(PackDraft(marketCode = "tz", licenceClass = "LX2$suffix"))
        }
        assertViolates("chk_regulatory_pack_regulator") {
            ownerInsertPack(PackDraft(regulator = "T", licenceClass = "LX3$suffix"))
        }
        assertViolates("chk_regulatory_pack_licence_class") {
            ownerInsertPack(PackDraft(licenceClass = "1A$suffix"))
        }
        assertViolates("chk_regulatory_pack_name") {
            ownerInsertPack(PackDraft(licenceClass = "LX4$suffix", name = "   "))
        }
        assertViolates("chk_regulatory_pack_status") {
            ownerInsertPack(PackDraft(licenceClass = "LX5$suffix", status = "DRAFT"))
        }
        // Same parts means the same code, so uq_regulatory_pack_code and
        // uq_regulatory_pack_identity both refuse it; which index reports first is PostgreSQL's
        // choice, so match the shared prefix.
        assertViolates("uq_regulatory_pack_") {
            ownerInsertPack(PackDraft(licenceClass = pack.licenceClass, packCode = pack.packCode))
        }
    }

    @Test
    fun `each version status is accepted as recorded and the checks refuse the rest`() {
        RegulatoryPackVersionStatus.entries.forEach { status ->
            fixture.insertVersion(fixture.insertPack().id, VersionRow().asStatus(status))
        }
        val packId = fixture.insertPack().id

        fun refused(
            constraint: String,
            row: VersionRow,
        ) = assertViolates(constraint) { fixture.insertVersion(packId, row) }

        val approved = VersionRow().asStatus(RegulatoryPackVersionStatus.APPROVED)
        refused("chk_regulatory_pack_version_number", VersionRow(versionNumber = 0))
        refused("chk_regulatory_pack_version_status", VersionRow(status = "RETIRED"))
        refused(
            "chk_regulatory_pack_version_window",
            VersionRow(effectiveTo = LocalDate.of(2026, 12, 31)),
        )
        refused(
            "chk_regulatory_pack_version_closed_when_superseded",
            VersionRow().asStatus(RegulatoryPackVersionStatus.SUPERSEDED).copy(effectiveTo = null),
        )
        refused("chk_regulatory_pack_version_approval", approved.copy(approvedAt = null))
        refused("chk_regulatory_pack_version_second_actor", approved.copy(approvedBy = MAKER))
        refused(
            "chk_regulatory_pack_version_second_actor",
            approved.copy(proposedBy = CHECKER, submittedBy = MAKER, approvedBy = MAKER),
        )
        refused(
            "chk_regulatory_pack_version_submission",
            VersionRow()
                .asStatus(
                    RegulatoryPackVersionStatus.PENDING_APPROVAL,
                ).copy(contentDigest = null),
        )
        refused("chk_regulatory_pack_version_digest", VersionRow(contentDigest = "A".repeat(64)))
        refused(
            "chk_regulatory_pack_version_reason",
            VersionRow().asStatus(RegulatoryPackVersionStatus.REJECTED).copy(statusReason = null),
        )
        refused(
            "chk_regulatory_pack_version_reason",
            VersionRow(status = "CANCELLED", statusReason = "  "),
        )
        refused("chk_regulatory_pack_version_summary", VersionRow(changeSummary = " "))
        refused("chk_regulatory_pack_version_revision", VersionRow(parameterRevision = 0))
        // A returned DRAFT may keep the return's reason.
        fixture.insertVersion(packId, VersionRow(statusReason = "Returned: cite reg 46"))
    }

    @Test
    fun `approved versions of one pack never govern the same date`() {
        val packId = fixture.insertPack().id
        val first =
            VersionRow(
                versionNumber = 1,
                effectiveFrom = LocalDate.of(2027, 1, 1),
                effectiveTo = LocalDate.of(2027, 6, 30),
            ).asStatus(RegulatoryPackVersionStatus.APPROVED)
        fixture.insertVersion(packId, first)

        // The inclusive last day: a version from 30 June overlaps.
        assertViolates("ex_regulatory_pack_version_no_overlap") {
            fixture.insertVersion(
                packId,
                VersionRow(versionNumber = 2, effectiveFrom = LocalDate.of(2027, 6, 30))
                    .asStatus(RegulatoryPackVersionStatus.APPROVED),
            )
        }
        // SUPERSEDED is in force too.
        assertViolates("ex_regulatory_pack_version_no_overlap") {
            fixture.insertVersion(
                packId,
                VersionRow(
                    versionNumber = 3,
                    effectiveFrom = LocalDate.of(2027, 3, 1),
                    effectiveTo = LocalDate.of(2027, 3, 31),
                ).asStatus(RegulatoryPackVersionStatus.SUPERSEDED),
            )
        }
        // The next day does not overlap.
        fixture.insertVersion(
            packId,
            VersionRow(versionNumber = 4, effectiveFrom = LocalDate.of(2027, 7, 1))
                .asStatus(RegulatoryPackVersionStatus.APPROVED),
        )
        // A rejected version and a draft are not in force, so they overlap freely.
        fixture.insertVersion(
            packId,
            VersionRow(versionNumber = 5, effectiveFrom = LocalDate.of(2027, 2, 1))
                .asStatus(RegulatoryPackVersionStatus.REJECTED),
        )
        val draft =
            fixture.insertVersion(
                packId,
                VersionRow(versionNumber = 6, effectiveFrom = LocalDate.of(2027, 2, 1)),
            )
        // Once the DRAFT is withdrawn, a pending version is not in force, so it may overlap an
        // approved one.
        ownerDsl.execute(
            "UPDATE public.regulatory_pack_version SET status = 'CANCELLED', " +
                "status_reason = 'Withdrawn', updated_at = now() WHERE id = ?",
            draft,
        )
        fixture.insertVersion(
            packId,
            VersionRow(versionNumber = 7, effectiveFrom = LocalDate.of(2027, 2, 1))
                .asStatus(RegulatoryPackVersionStatus.PENDING_APPROVAL),
        )
        // Another pack may hold the same dates.
        fixture.insertVersion(fixture.insertPack().id, first)
    }

    @Test
    fun `at most one version in preparation per pack and version numbers do not repeat`() {
        val packId = fixture.insertPack().id
        val draft = fixture.insertVersion(packId, VersionRow(versionNumber = 1))
        assertViolates("uq_regulatory_pack_version_open") {
            fixture.insertVersion(
                packId,
                VersionRow(
                    versionNumber = 2,
                ).asStatus(RegulatoryPackVersionStatus.PENDING_APPROVAL),
            )
        }
        ownerDsl.execute(
            "UPDATE public.regulatory_pack_version SET status = 'CANCELLED', " +
                "status_reason = 'Withdrawn', updated_at = now() WHERE id = ?",
            draft,
        )
        fixture.insertVersion(packId, VersionRow(versionNumber = 2))
        assertViolates("uq_regulatory_pack_version_number") {
            fixture.insertVersion(
                packId,
                VersionRow(versionNumber = 2).asStatus(RegulatoryPackVersionStatus.REJECTED),
            )
        }
    }

    @Test
    fun `a parameter is cited, shaped and unique per version revision and key`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)
        fixture.insertParameter(versionId)
        fixture.insertParameter(versionId, ParameterDraft(revision = 2)) // same key, next revision
        assertViolates("uq_regulatory_parameter_key") { fixture.insertParameter(versionId) }
        assertViolates("chk_regulatory_parameter_key") {
            fixture.insertParameter(versionId, ParameterDraft(key = "Bad_key"))
        }
        assertViolates("chk_regulatory_parameter_value_type") {
            fixture.insertParameter(
                versionId,
                ParameterDraft(key = "other_key", valueType = "TEXT"),
            )
        }
        assertViolates("chk_regulatory_parameter_citation") {
            fixture.insertParameter(versionId, ParameterDraft(key = "blank_cited", citation = "  "))
        }
        assertViolates("chk_regulatory_parameter_citation") {
            fixture.insertParameter(
                versionId,
                ParameterDraft(key = "long_cited", citation = "x".repeat(501)),
            )
        }
        assertViolates("chk_regulatory_parameter_revision") {
            fixture.insertParameter(versionId, ParameterDraft(key = "zero_revision", revision = 0))
        }
        assertViolates("fk_regulatory_parameter_version") {
            fixture.insertParameter(uuidV7(), ParameterDraft(key = "orphan"))
        }
    }

    @Test
    fun `a transition-log row names an existing version and defaults its metadata`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)
        val id = fixture.insertLogRow(versionId)
        assertEquals(
            "{}",
            dsl.fetchValue(
                "SELECT metadata_jsonb::text FROM public.regulatory_pack_version_transition_log " +
                    "WHERE id = ?",
                id,
            ),
        )
        assertViolates("fk_regulatory_pack_version_transition_log_version") {
            fixture.insertLogRow(uuidV7())
        }
    }

    @Test
    fun `every enum matches its database check`() {
        fun literals(constraint: String): Set<String> =
            Regex("'([A-Z_]+)'::text")
                .findAll(constraintDefinition(constraint))
                .map { it.groupValues[1] }
                .toSet()

        assertEquals(
            RegulatoryPackStatus.entries.map { it.name }.toSet(),
            literals("chk_regulatory_pack_status"),
        )
        assertEquals(
            RegulatoryPackVersionStatus.entries.map { it.name }.toSet(),
            literals("chk_regulatory_pack_version_status"),
        )
        assertEquals(
            RegulatoryParameterValueType.entries.map { it.name }.toSet(),
            literals("chk_regulatory_parameter_value_type"),
        )
        // chk_regulatory_pack_version (the pack's row_version CHECK) is a prefix of every version
        // CHECK name, so it is asserted by lookup, not through assertViolates.
        assertEquals(
            "CHECK ((row_version >= 0))",
            dsl.fetchValue(
                "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint " +
                    "WHERE conname = 'chk_regulatory_pack_version' " +
                    "AND conrelid = 'public.regulatory_pack'::regclass",
            ),
        )
    }

    /** The definition PostgreSQL stores for the CHECK named [constraint]. */
    private fun constraintDefinition(constraint: String): String =
        dsl.fetchValue(
            "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint " +
                "WHERE conname = ?",
            constraint,
        ) as String

    @Test
    fun `the application role may not insert or delete a pack, and updates only its status`() {
        val pack = fixture.insertPack()
        assertPrivilegeRefused("inserting a pack") {
            dsl.execute(
                "INSERT INTO public.regulatory_pack (pack_code, market_code, regulator, " +
                    "licence_class, name, status, created_at, updated_at) VALUES " +
                    "('TZ-TST-APP1', 'TZ', 'TST', 'APP1', 'App pack', 'ACTIVE', now(), now())",
            )
        }
        listOf("name = 'Renamed'", "pack_code = 'TZ-TST-X'", "market_code = 'KE'").forEach {
            assertPrivilegeRefused("updating $it") {
                dsl.execute("UPDATE public.regulatory_pack SET $it WHERE id = ?", pack.id)
            }
        }
        assertPrivilegeRefused("deleting a pack") {
            dsl.execute("DELETE FROM public.regulatory_pack WHERE id = ?", pack.id)
        }
        assertEquals(
            1,
            dsl.execute(
                "UPDATE public.regulatory_pack SET status = 'RETIRED', " +
                    "updated_at = now(), row_version = row_version + 1 WHERE id = ?",
                pack.id,
            ),
        )
    }

    @Test
    fun `the application role updates a version's update stamps only (V68)`() {
        val id = fixture.insertVersion(fixture.insertPack().id)
        listOf(
            "pack_id = pack_id",
            "version_number = 9",
            "proposed_by = '$CHECKER'",
            "effective_from = DATE '2028-01-01'",
            "change_summary = 'Rewritten'",
            "status = 'CANCELLED', status_reason = 'x'",
            "status = 'PENDING_APPROVAL', submitted_by = '$MAKER', submitted_at = now()",
            "parameter_revision = 2",
            "content_digest = '$DIGEST'",
            "effective_to = DATE '2028-01-01'",
            "approved_by = '$CHECKER', approved_at = now()",
        ).forEach {
            assertPrivilegeRefused("updating $it") {
                dsl.execute("UPDATE public.regulatory_pack_version SET $it WHERE id = ?", id)
            }
        }
        assertPrivilegeRefused("deleting a version") {
            dsl.execute("DELETE FROM public.regulatory_pack_version WHERE id = ?", id)
        }
        assertEquals(
            1,
            dsl.execute(
                "UPDATE public.regulatory_pack_version SET updated_at = now(), " +
                    "updated_by = ?, row_version = row_version + 1 WHERE id = ?",
                MAKER,
                id,
            ),
        )
    }

    @Test
    fun `parameters and transition-log rows are insert-only for the application role`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)
        val parameter = fixture.insertParameter(versionId)
        val log = fixture.insertLogRow(versionId)
        assertPrivilegeRefused("updating a parameter") {
            dsl.execute(
                "UPDATE public.regulatory_parameter SET value = '\"sw\"' WHERE id = ?",
                parameter,
            )
        }
        assertPrivilegeRefused("deleting a parameter") {
            dsl.execute("DELETE FROM public.regulatory_parameter WHERE id = ?", parameter)
        }
        assertPrivilegeRefused("updating a log row") {
            dsl.execute(
                "UPDATE public.regulatory_pack_version_transition_log " +
                    "SET reason = 'x' WHERE id = ?",
                log,
            )
        }
        assertPrivilegeRefused("deleting a log row") {
            dsl.execute(
                "DELETE FROM public.regulatory_pack_version_transition_log WHERE id = ?",
                log,
            )
        }
    }
}
