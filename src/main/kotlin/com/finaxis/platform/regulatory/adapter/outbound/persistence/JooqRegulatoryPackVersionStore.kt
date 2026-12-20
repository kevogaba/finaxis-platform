package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.RegulatoryPackVersionRecord
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryPackVersion
import com.finaxis.platform.regulatory.application.packs.PackVersionConstraint
import com.finaxis.platform.regulatory.application.packs.PackVersionConstraintViolation
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionLifecycleChange
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.DSL.inline
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import java.sql.SQLException
import java.time.Clock
import java.time.LocalDate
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
 *
 * The constraints a write can break under a concurrent request are translated, by name, into
 * [PackVersionConstraintViolation] (#509 decision K); the store's guards on an approved or
 * terminal version are programming errors and throw [IllegalStateException] (decision L).
 */
@Component
class JooqRegulatoryPackVersionStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : RegulatoryPackVersionStore {
    override fun insert(version: NewRegulatoryPackVersion): RegulatoryPackVersion {
        requireActiveTransaction("Proposing a regulatory pack version")
        val now = OffsetDateTime.now(clock)
        return translatingConstraints {
            dsl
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
        requireMutable(current, change)
        return translatingConstraints {
            dsl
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
                .and(REGULATORY_PACK_VERSION.STATUS.eq(current.status.name))
                .returning()
                .fetchOne()
                ?.let(::toVersion)
        }
    }

    override fun nextVersionNumber(packId: UUID): Int {
        val highest =
            dsl
                .select(DSL.max(REGULATORY_PACK_VERSION.VERSION_NUMBER))
                .from(REGULATORY_PACK_VERSION)
                .where(REGULATORY_PACK_VERSION.PACK_ID.eq(packId))
                .fetchSingle()
                .value1()
        return (highest ?: 0) + 1
    }

    override fun findOpenVersion(packId: UUID): RegulatoryPackVersion? =
        dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.PACK_ID.eq(packId))
            .and(
                REGULATORY_PACK_VERSION.STATUS.`in`(
                    RegulatoryPackVersionStatus.DRAFT.name,
                    RegulatoryPackVersionStatus.PENDING_APPROVAL.name,
                ),
            ).fetchOne()
            ?.let(::toVersion)

    override fun lockLatestApproved(packId: UUID): RegulatoryPackVersion? {
        requireActiveTransaction("Locking a pack's latest approved version")
        return dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.PACK_ID.eq(packId))
            .and(REGULATORY_PACK_VERSION.STATUS.eq(RegulatoryPackVersionStatus.APPROVED.name))
            .orderBy(REGULATORY_PACK_VERSION.EFFECTIVE_FROM.desc())
            .limit(1)
            .forUpdate()
            .fetchOne()
            ?.let(::toVersion)
    }

    override fun findLatestApproved(packId: UUID): RegulatoryPackVersion? =
        dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.PACK_ID.eq(packId))
            .and(REGULATORY_PACK_VERSION.STATUS.eq(RegulatoryPackVersionStatus.APPROVED.name))
            .orderBy(REGULATORY_PACK_VERSION.EFFECTIVE_FROM.desc())
            .limit(1)
            .fetchOne()
            ?.let(::toVersion)

    override fun findInForce(
        packId: UUID,
        date: LocalDate,
    ): RegulatoryPackVersion? =
        dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.PACK_ID.eq(packId))
            .and(REGULATORY_PACK_VERSION.STATUS.`in`(IN_FORCE_STATUSES))
            .and(REGULATORY_PACK_VERSION.EFFECTIVE_FROM.le(date))
            .and(
                REGULATORY_PACK_VERSION.EFFECTIVE_TO
                    .isNull
                    .or(REGULATORY_PACK_VERSION.EFFECTIVE_TO.ge(date)),
            ).orderBy(REGULATORY_PACK_VERSION.EFFECTIVE_FROM.desc())
            .limit(1)
            .fetchOne()
            ?.let(::toVersion)

    override fun listInForce(
        afterId: UUID?,
        limit: Int,
    ): List<RegulatoryPackVersion> {
        require(limit in 1..MAX_PAGE) { "A page holds 1 to $MAX_PAGE versions." }
        val condition = REGULATORY_PACK_VERSION.STATUS.`in`(IN_FORCE_STATUSES)
        return dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(
                if (afterId == null) {
                    condition
                } else {
                    condition.and(REGULATORY_PACK_VERSION.ID.gt(afterId))
                },
            ).orderBy(REGULATORY_PACK_VERSION.ID)
            .limit(limit)
            .fetch()
            .map(::toVersion)
    }

    /**
     * Refuses a change the lifecycle never makes (decision L): a terminal version is not written at
     * all, and an approved one changes only to `SUPERSEDED` with its `effective_to`, every other
     * column as it was.
     */
    private fun requireMutable(
        current: RegulatoryPackVersion,
        change: RegulatoryPackVersionLifecycleChange,
    ) {
        when (current.status) {
            // In preparation: the lifecycle may change any column it names.
            RegulatoryPackVersionStatus.DRAFT, RegulatoryPackVersionStatus.PENDING_APPROVAL -> {
                return
            }

            RegulatoryPackVersionStatus.APPROVED -> {
                val supersession =
                    RegulatoryPackVersionLifecycleChange
                        .from(current, change.updatedBy)
                        .copy(
                            status = RegulatoryPackVersionStatus.SUPERSEDED,
                            effectiveTo = change.effectiveTo,
                        )
                val supersedes =
                    change.status == RegulatoryPackVersionStatus.SUPERSEDED &&
                        change == supersession
                check(supersedes) {
                    "An approved regulatory pack version changes only by its supersession."
                }
            }

            RegulatoryPackVersionStatus.SUPERSEDED,
            RegulatoryPackVersionStatus.REJECTED,
            RegulatoryPackVersionStatus.CANCELLED,
            -> {
                error("A ${current.status} regulatory pack version is not written.")
            }
        }
    }

    /**
     * Runs [write] and turns a driver failure that names one of the pack-version constraints into a
     * [PackVersionConstraintViolation]; any other failure is rethrown unchanged.
     */
    private fun <T> translatingConstraints(write: () -> T): T =
        try {
            write()
        } catch (failure: DataAccessException) {
            val constraint = constraintNamedBy(failure) ?: throw failure
            throw PackVersionConstraintViolation(constraint, failure)
        }

    /**
     * The constraint a driver failure names, matched by its quoted name (PostgreSQL quotes every
     * constraint it reports), so a longer name that begins with one of [CONSTRAINT_NAMES] is not
     * mistaken for it.
     */
    private fun constraintNamedBy(failure: Throwable): PackVersionConstraint? {
        val messages =
            generateSequence(failure) { it.cause }
                .filterIsInstance<SQLException>()
                .mapNotNull { it.message }
                .toList()
        return CONSTRAINT_NAMES.entries
            .firstOrNull { (name, _) -> messages.any { it.contains("\"$name\"") } }
            ?.value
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

        /** The largest page [listInForce] answers (#510). */
        const val MAX_PAGE = 1000

        /**
         * The statuses that govern a date (`idx_regulatory_pack_version_in_force`, #510). Inlined
         * literals, not bound parameters: a generic plan cannot prove a bound `IN` list implies
         * the index's partial predicate, so the planner would ignore the index (as
         * `JooqAuditEventQueries` does for its partial indexes, CLAUDE.md V25-V28).
         */
        val IN_FORCE_STATUSES: List<Field<String>> =
            listOf(
                RegulatoryPackVersionStatus.APPROVED.name,
                RegulatoryPackVersionStatus.SUPERSEDED.name,
            ).map { inline(it) }

        /** The constraint each translated violation is named by in the driver's message. */
        val CONSTRAINT_NAMES =
            linkedMapOf(
                "uq_regulatory_pack_version_number" to PackVersionConstraint.NUMBER_TAKEN,
                "uq_regulatory_pack_version_open" to PackVersionConstraint.OPEN_VERSION_EXISTS,
                "ex_regulatory_pack_version_no_overlap" to PackVersionConstraint.DATES_OVERLAP,
            )
    }
}
