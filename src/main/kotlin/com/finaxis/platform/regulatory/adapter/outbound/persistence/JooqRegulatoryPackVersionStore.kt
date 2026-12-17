package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.RegulatoryPackVersionRecord
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryPackVersion
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionLifecycleChange
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `regulatory_pack_version` adapter behind [RegulatoryPackVersionStore] (#503, `V59`).
 *
 * The application role inserts versions and updates only the lifecycle columns the ERD grants
 * (`status`, `status_reason`, `effective_to`, `parameter_revision`, `content_digest`, the submitter
 * and approver columns, and the update stamps). `pack_id`, `version_number`, `proposed_by`,
 * `effective_from` and `change_summary` are never written after insert. [updateLifecycle] is
 * conditional on the row version, so a state read before a concurrent write changes nothing.
 */
@Component
class JooqRegulatoryPackVersionStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : RegulatoryPackVersionStore {
    override fun insert(version: NewRegulatoryPackVersion): RegulatoryPackVersion {
        requireActiveTransaction("Proposing a regulatory pack version")
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(REGULATORY_PACK_VERSION)
            .set(REGULATORY_PACK_VERSION.PACK_ID, version.packId)
            .set(REGULATORY_PACK_VERSION.VERSION_NUMBER, version.versionNumber)
            .set(REGULATORY_PACK_VERSION.STATUS, RegulatoryPackVersionStatus.DRAFT.name)
            .set(REGULATORY_PACK_VERSION.EFFECTIVE_FROM, version.effectiveFrom)
            .set(REGULATORY_PACK_VERSION.CHANGE_SUMMARY, version.changeSummary)
            .set(REGULATORY_PACK_VERSION.PARAMETER_REVISION, INITIAL_REVISION)
            .set(REGULATORY_PACK_VERSION.PROPOSED_BY, version.proposedBy)
            .set(REGULATORY_PACK_VERSION.CREATED_AT, now)
            .set(REGULATORY_PACK_VERSION.CREATED_BY, version.proposedBy)
            .set(REGULATORY_PACK_VERSION.UPDATED_AT, now)
            .set(REGULATORY_PACK_VERSION.UPDATED_BY, version.proposedBy)
            .returning()
            .fetchSingle()
            .let(::toVersion)
    }

    override fun findById(versionId: UUID): RegulatoryPackVersion? =
        dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.ID.eq(versionId))
            .fetchOne()
            ?.let(::toVersion)

    override fun lockForUpdate(versionId: UUID): RegulatoryPackVersion? {
        requireActiveTransaction("Locking a regulatory pack version for update")
        return dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.ID.eq(versionId))
            .forUpdate()
            .fetchOne()
            ?.let(::toVersion)
    }

    override fun updateLifecycle(
        current: RegulatoryPackVersion,
        change: RegulatoryPackVersionLifecycleChange,
    ): RegulatoryPackVersion? {
        requireActiveTransaction("Writing a regulatory pack version's lifecycle")
        return dsl
            .update(REGULATORY_PACK_VERSION)
            .set(REGULATORY_PACK_VERSION.STATUS, change.status.name)
            .set(REGULATORY_PACK_VERSION.STATUS_REASON, change.statusReason)
            .set(REGULATORY_PACK_VERSION.EFFECTIVE_TO, change.effectiveTo)
            .set(REGULATORY_PACK_VERSION.PARAMETER_REVISION, change.parameterRevision)
            .set(REGULATORY_PACK_VERSION.CONTENT_DIGEST, change.contentDigest)
            .set(REGULATORY_PACK_VERSION.SUBMITTED_BY, change.submittedBy)
            .set(REGULATORY_PACK_VERSION.SUBMITTED_AT, change.submittedAt)
            .set(REGULATORY_PACK_VERSION.APPROVED_BY, change.approvedBy)
            .set(REGULATORY_PACK_VERSION.APPROVED_AT, change.approvedAt)
            .set(REGULATORY_PACK_VERSION.UPDATED_AT, OffsetDateTime.now(clock))
            .set(REGULATORY_PACK_VERSION.UPDATED_BY, change.updatedBy)
            .set(REGULATORY_PACK_VERSION.ROW_VERSION, current.rowVersion + 1)
            .where(REGULATORY_PACK_VERSION.ID.eq(current.id))
            .and(REGULATORY_PACK_VERSION.ROW_VERSION.eq(current.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toVersion)
    }

    private fun toVersion(row: RegulatoryPackVersionRecord) =
        RegulatoryPackVersion(
            id = checkNotNull(row.id),
            packId = checkNotNull(row.packId),
            versionNumber = checkNotNull(row.versionNumber),
            status = RegulatoryPackVersionStatus.valueOf(checkNotNull(row.status)),
            statusReason = row.statusReason,
            effectiveFrom = checkNotNull(row.effectiveFrom),
            effectiveTo = row.effectiveTo,
            changeSummary = checkNotNull(row.changeSummary),
            parameterRevision = checkNotNull(row.parameterRevision),
            contentDigest = row.contentDigest,
            proposedBy = checkNotNull(row.proposedBy),
            submittedBy = row.submittedBy,
            submittedAt = row.submittedAt,
            approvedBy = row.approvedBy,
            approvedAt = row.approvedAt,
            rowVersion = checkNotNull(row.rowVersion),
        )

    private companion object {
        /** A version's first parameter revision; an amendment raises it, never a new row. */
        const val INITIAL_REVISION = 1
    }
}
