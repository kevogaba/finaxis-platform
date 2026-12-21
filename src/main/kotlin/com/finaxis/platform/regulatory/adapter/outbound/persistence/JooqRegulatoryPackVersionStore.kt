package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryPackVersion
import com.finaxis.platform.regulatory.application.packs.PackVersionConstraint
import com.finaxis.platform.regulatory.application.packs.PackVersionConstraintViolation
import com.finaxis.platform.regulatory.application.packs.PackVersionFunctionRefusal
import com.finaxis.platform.regulatory.application.packs.PackVersionFunctionRefused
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
 * The `regulatory_pack_version` adapter behind [RegulatoryPackVersionStore] (#503, `V59`; V68).
 *
 * The application role inserts versions and, since V68 (ADR 0060 Q18), writes a lifecycle column
 * only through the `SECURITY DEFINER` functions of schema `regulatory_lifecycle`: [updateLifecycle]
 * calls `prepare_pack_version` and [approve] calls `approve_pack_version`. Its direct UPDATE is the
 * update stamps alone, which the row locks need. `pack_id`, `version_number`, `proposed_by`,
 * `effective_from` and `change_summary` are never written after insert. Both writes are conditional
 * on the row version, so a state read before a concurrent write changes nothing.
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
        requirePreparation(current, change)
        return translatingConstraints {
            refusedByFunction {
                dsl
                    .resultQuery(
                        PREPARE_SQL,
                        current.id,
                        current.rowVersion,
                        current.status.name,
                        change.status.name,
                        change.statusReason,
                        change.parameterRevision,
                        change.contentDigest,
                        change.submittedBy,
                        change.submittedAt,
                        OffsetDateTime.now(clock),
                        change.updatedBy,
                    ).fetchOne()
                    ?.into(REGULATORY_PACK_VERSION)
                    ?.let(::toVersion)
            }
        }
    }

    override fun approve(
        current: RegulatoryPackVersion,
        predecessor: RegulatoryPackVersion?,
        approvedBy: UUID,
        approvedAt: OffsetDateTime,
    ): RegulatoryPackVersion? {
        requireActiveTransaction("Approving a regulatory pack version")
        check(current.status == RegulatoryPackVersionStatus.PENDING_APPROVAL) {
            "Only a pending regulatory pack version is approved."
        }
        return translatingConstraints {
            refusedByFunction {
                dsl
                    .resultQuery(
                        APPROVE_SQL,
                        current.id,
                        current.rowVersion,
                        predecessor?.id,
                        predecessor?.rowVersion,
                        approvedBy,
                        approvedAt,
                        OffsetDateTime.now(clock),
                        approvedBy,
                    ).fetchOne()
                    ?.into(REGULATORY_PACK_VERSION)
                    ?.let(::toVersion)
            }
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
     * Refuses a change that is not a preparation act (V68, ADR 0060 Q18): an approval or a
     * supersession is [approve]'s, and a version that is already approved, superseded, rejected or
     * withdrawn is not written by this path at all. The function refuses the same transitions; this
     * check keeps the error an [IllegalStateException] before any write (ADR 0060 D3).
     */
    private fun requirePreparation(
        current: RegulatoryPackVersion,
        change: RegulatoryPackVersionLifecycleChange,
    ) {
        check(
            current.status == RegulatoryPackVersionStatus.DRAFT ||
                current.status == RegulatoryPackVersionStatus.PENDING_APPROVAL,
        ) {
            "A regulatory pack version in ${current.status} is not written by a preparation act."
        }
        check(
            change.status != RegulatoryPackVersionStatus.APPROVED &&
                change.status != RegulatoryPackVersionStatus.SUPERSEDED,
        ) {
            "A regulatory pack version becomes approved or superseded only by its approval."
        }
        // The function does not take the window's end or the approval's columns (V68 revoked the
        // application's UPDATE on them): a future act that sets one must fail loudly here.
        check(
            change.effectiveTo == current.effectiveTo &&
                change.approvedBy == current.approvedBy &&
                change.approvedAt == current.approvedAt,
        ) {
            "A preparation act does not change the window's end or the approval."
        }
    }

    /**
     * Turns a lifecycle function's SQLSTATE `42501` refusal (V68) into a
     * [PackVersionFunctionRefused] naming what it meant (review F2). Only the function call is
     * wrapped; any other failure, and a 42501 from elsewhere, is rethrown unchanged.
     */
    private fun <T> refusedByFunction(call: () -> T): T =
        try {
            call()
        } catch (failure: DataAccessException) {
            val refusal = functionRefusalOf(failure) ?: throw failure
            throw PackVersionFunctionRefused(refusal, failure)
        }

    /** The refusal a SQLSTATE `42501` names by the function's message; null for any other state. */
    private fun functionRefusalOf(failure: Throwable): PackVersionFunctionRefusal? {
        val refusals =
            generateSequence(failure) { it.cause }
                .filterIsInstance<SQLException>()
                .filter { it.sqlState == INSUFFICIENT_PRIVILEGE }
                .mapNotNull { it.message }
                .toList()
        if (refusals.isEmpty()) return null
        return FUNCTION_REFUSALS.entries
            .firstOrNull { (text, _) -> refusals.any { it.contains(text) } }
            ?.value
            ?: PackVersionFunctionRefusal.REFUSED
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

        /**
         * The preparation acts' write (`regulatory_lifecycle.prepare_pack_version`, V68). The
         * casts type the nullable binds, so the function resolves a null the driver sends.
         */
        const val PREPARE_SQL =
            "SELECT * FROM regulatory_lifecycle.prepare_pack_version(" +
                "CAST(? AS uuid), CAST(? AS bigint), CAST(? AS text), CAST(? AS text), " +
                "CAST(? AS text), CAST(? AS integer), CAST(? AS text), CAST(? AS uuid), " +
                "CAST(? AS timestamptz), CAST(? AS timestamptz), CAST(? AS uuid))"

        /** The approval's write (`regulatory_lifecycle.approve_pack_version`, V68). */
        const val APPROVE_SQL =
            "SELECT * FROM regulatory_lifecycle.approve_pack_version(" +
                "CAST(? AS uuid), CAST(? AS bigint), CAST(? AS uuid), CAST(? AS bigint), " +
                "CAST(? AS uuid), CAST(? AS timestamptz), CAST(? AS timestamptz), CAST(? AS uuid))"

        /** SQLSTATE `insufficient_privilege`: what a lifecycle function raises when it refuses. */
        const val INSUFFICIENT_PRIVILEGE = "42501"

        /** The function's refusal text, mapped to what it means (V68's messages). */
        val FUNCTION_REFUSALS =
            linkedMapOf(
                "starts after the current date" to
                    PackVersionFunctionRefusal.EFFECTIVE_FROM_NOT_FUTURE,
                "does not start before the version" to
                    PackVersionFunctionRefusal.PREDECESSOR_STARTS_NOT_BEFORE,
                "is not the open approved version" to
                    PackVersionFunctionRefusal.PREDECESSOR_CHANGED,
                "named but the pack has none open" to
                    PackVersionFunctionRefusal.PREDECESSOR_CHANGED,
            )

        /** The constraint each translated violation is named by in the driver's message. */
        val CONSTRAINT_NAMES =
            linkedMapOf(
                "uq_regulatory_pack_version_number" to PackVersionConstraint.NUMBER_TAKEN,
                "uq_regulatory_pack_version_open" to PackVersionConstraint.OPEN_VERSION_EXISTS,
                "ex_regulatory_pack_version_no_overlap" to PackVersionConstraint.DATES_OVERLAP,
            )
    }
}
