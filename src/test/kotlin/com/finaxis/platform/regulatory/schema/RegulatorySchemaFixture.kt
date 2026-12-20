package com.finaxis.platform.regulatory.schema

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import org.jooq.DSLContext
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Rows for the regulatory pack tables (`V59`, #503): a pack is written as the owner, because the
 * application role holds no `INSERT` on it; versions, parameters and log rows are written as the
 * application role, as the stores will write them. A lifecycle state the application may no longer
 * reach (an approved version planted in place, V68) is written as the owner.
 *
 * [dsl] is the application's connection and [ownerDsl] the owner's. Packs are global and the
 * context's database is shared between test classes, so every pack gets a licence class of its own.
 */
class RegulatorySchemaFixture(
    private val dsl: DSLContext,
    private val ownerDsl: DSLContext,
) {
    /** A pack written by [insertPack]: its id and the parts its code is made of. */
    data class InsertedPack(
        val id: UUID,
        val packCode: String,
        val licenceClass: String,
    )

    /**
     * A pack as the owner writes it. The code is made of the parts unless given, so a test that
     * changes one part changes only that CHECK's input.
     */
    data class PackDraft(
        val marketCode: String = "TZ",
        val regulator: String = "TST",
        val licenceClass: String,
        val packCode: String = "$marketCode-$regulator-$licenceClass",
        val name: String = "Refused pack",
        val status: String = "ACTIVE",
    )

    /**
     * A parameter as the application role writes it. The defaults are a valid `LANGUAGE` value
     * `"en"` for `default_language`, so a test changes one field to fire one constraint.
     */
    data class ParameterDraft(
        val revision: Int = 1,
        val key: String = "default_language",
        val valueType: String = "LANGUAGE",
        val valueJson: String = "\"en\"",
        val citation: String = "ADR 0060 D12",
    )

    /**
     * One version row as the application role writes it. Each field defaults to a valid DRAFT, so
     * a test changes one column and exactly one constraint can fire.
     */
    data class VersionRow(
        val versionNumber: Int = 1,
        val status: String = "DRAFT",
        val statusReason: String? = null,
        val effectiveFrom: LocalDate = LocalDate.of(2027, 1, 1),
        val effectiveTo: LocalDate? = null,
        val changeSummary: String = "Initial version",
        val parameterRevision: Int = 1,
        val contentDigest: String? = null,
        val proposedBy: UUID = MAKER,
        val submittedBy: UUID? = null,
        val submittedAt: OffsetDateTime? = null,
        val approvedBy: UUID? = null,
        val approvedAt: OffsetDateTime? = null,
    ) {
        /**
         * This row, completed with the columns a version in [status] must record. The `when` is
         * exhaustive over the domain enum, so a renamed or added status fails to compile here.
         */
        fun asStatus(status: RegulatoryPackVersionStatus): VersionRow {
            val now = OffsetDateTime.now()
            val pending =
                copy(
                    status = status.name,
                    submittedBy = MAKER,
                    submittedAt = now,
                    contentDigest = DIGEST,
                )
            val approved = pending.copy(approvedBy = CHECKER, approvedAt = now)
            return when (status) {
                RegulatoryPackVersionStatus.DRAFT -> {
                    copy(status = status.name)
                }

                RegulatoryPackVersionStatus.PENDING_APPROVAL -> {
                    pending
                }

                RegulatoryPackVersionStatus.APPROVED -> {
                    approved
                }

                RegulatoryPackVersionStatus.SUPERSEDED -> {
                    approved.copy(effectiveTo = effectiveTo ?: effectiveFrom.plusMonths(6))
                }

                RegulatoryPackVersionStatus.REJECTED -> {
                    pending.copy(statusReason = "Not cited")
                }

                RegulatoryPackVersionStatus.CANCELLED -> {
                    copy(status = status.name, statusReason = "Withdrawn")
                }
            }
        }
    }

    /**
     * Inserts a pack in [marketCode] (`TZ` unless told otherwise), regulator `TST`, with a fresh
     * licence class and the given [status] (`ACTIVE` unless told otherwise).
     */
    fun insertPack(
        status: String = "ACTIVE",
        marketCode: String = "TZ",
    ): InsertedPack {
        val licenceClass = "L" + uuidV7().toString().takeLast(12).uppercase()
        val draft =
            PackDraft(
                marketCode = marketCode,
                licenceClass = licenceClass,
                name = "Test pack $licenceClass",
                status = status,
            )
        return InsertedPack(insertPackRow(draft), draft.packCode, licenceClass)
    }

    /** Writes a pack row as the owner, with exactly the values [draft] states; returns its id. */
    fun insertPackRow(draft: PackDraft): UUID =
        ownerDsl
            .fetchOne(
                """
                INSERT INTO public.regulatory_pack (
                    pack_code, market_code, regulator, licence_class, name, status,
                    created_at, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, now(), now())
                RETURNING id
                """.trimIndent(),
                draft.packCode,
                draft.marketCode,
                draft.regulator,
                draft.licenceClass,
                draft.name,
                draft.status,
            )!!
            .get(0, UUID::class.java)

    /** Writes a version of [packId] as the application role; returns its id. */
    fun insertVersion(
        packId: UUID,
        row: VersionRow = VersionRow(),
    ): UUID =
        dsl
            .fetchOne(
                """
                INSERT INTO public.regulatory_pack_version (
                    pack_id, version_number, status, status_reason, effective_from, effective_to,
                    change_summary, parameter_revision, content_digest, proposed_by, submitted_by,
                    submitted_at, approved_by, approved_at, created_at, updated_at
                )
                VALUES (?, ?, ?, CAST(? AS TEXT), ?, CAST(? AS DATE), ?, ?,
                    CAST(? AS CHAR(64)), ?, CAST(? AS UUID), CAST(? AS TIMESTAMPTZ),
                    CAST(? AS UUID), CAST(? AS TIMESTAMPTZ), now(), now())
                RETURNING id
                """.trimIndent(),
                packId,
                row.versionNumber,
                row.status,
                row.statusReason,
                row.effectiveFrom,
                row.effectiveTo,
                row.changeSummary,
                row.parameterRevision,
                row.contentDigest,
                row.proposedBy,
                row.submittedBy,
                row.submittedAt,
                row.approvedBy,
                row.approvedAt,
            )!!
            .get(0, UUID::class.java)

    /** Writes a parameter of [versionId] as the application role; returns its id. */
    fun insertParameter(
        versionId: UUID,
        draft: ParameterDraft = ParameterDraft(),
    ): UUID =
        dsl
            .fetchOne(
                """
                INSERT INTO public.regulatory_parameter (
                    pack_version_id, parameter_revision, parameter_key, value_type, value,
                    source_citation, created_at
                )
                VALUES (?, ?, ?, ?, CAST(? AS JSONB), ?, now())
                RETURNING id
                """.trimIndent(),
                versionId,
                draft.revision,
                draft.key,
                draft.valueType,
                draft.valueJson,
                draft.citation,
            )!!
            .get(0, UUID::class.java)

    /** Writes a transition-log row of [versionId] as the application role; returns its id. */
    fun insertLogRow(
        versionId: UUID,
        transition: String = "PROPOSE",
    ): UUID =
        dsl
            .fetchOne(
                """
                INSERT INTO public.regulatory_pack_version_transition_log (
                    entity_id, transition_name, status_from, status_to, created_at, created_by,
                    updated_at
                )
                VALUES (?, ?, 'DRAFT', 'DRAFT', now(), ?, now())
                RETURNING id
                """.trimIndent(),
                versionId,
                transition,
                MAKER,
            )!!
            .get(0, UUID::class.java)

    /**
     * Writes an `APPROVE` transition-log row of [versionId] as the application role, recording
     * [digest] and [revision] the way the approval does; returns its id.
     */
    fun insertApproveRow(
        versionId: UUID,
        digest: String,
        revision: Int,
    ): UUID =
        dsl
            .fetchOne(
                """
                INSERT INTO public.regulatory_pack_version_transition_log (
                    entity_id, transition_name, status_from, status_to, created_at, created_by,
                    updated_at, metadata_jsonb
                )
                VALUES (?, ?, 'PENDING_APPROVAL', 'APPROVED', now(), ?, now(),
                    CAST(? AS JSONB))
                RETURNING id
                """.trimIndent(),
                versionId,
                APPROVE,
                CHECKER,
                """{"contentDigest":"$digest","parameterRevision":$revision}""",
            )!!
            .get(0, UUID::class.java)

    /**
     * Moves a pending version to `APPROVED` in place, without writing an `APPROVE` row. The owner
     * writes it: since V68 the application role may not change a version's `status`, so only the
     * owner can plant this state (the approval functions are the application's only route).
     */
    fun promoteInPlace(versionId: UUID) {
        ownerDsl.execute(
            "UPDATE public.regulatory_pack_version SET status = 'APPROVED', approved_by = ?, " +
                "approved_at = now() WHERE id = ?",
            CHECKER,
            versionId,
        )
    }

    companion object {
        /** The `APPROVE` transition name, as the log stores it. */
        const val APPROVE = "APPROVE"

        /** The proposer of a version written by this fixture. */
        val MAKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")

        /** The approver of a version written by this fixture, never [MAKER]. */
        val CHECKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b2")

        /** A well-formed lower-case SHA-256 digest. */
        val DIGEST: String = "a".repeat(64)
    }
}
