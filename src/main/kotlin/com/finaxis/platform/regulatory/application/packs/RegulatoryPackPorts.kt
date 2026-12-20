package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The port over `regulatory_pack` (#503, ADR 0060 D1). Packs are global reference data, so no
 * method takes a tenant. The application role may update a pack's status only; no port method
 * inserts one, because the role holds no `INSERT` on the table.
 */
interface RegulatoryPackStore {
    /** The pack by id, without locking; null when none. */
    fun findById(packId: UUID): RegulatoryPack?

    /** The pack by its code (`uq_regulatory_pack_code`), without locking; null when none. */
    fun findByCode(packCode: String): RegulatoryPack?

    /** Takes the row `FOR SHARE` (a proposal's and a binding's lock); needs a transaction. */
    fun lockForShare(packId: UUID): RegulatoryPack?

    /**
     * Takes the row `FOR NO KEY UPDATE`, the version approval's lock (#512, decision J's
     * upgrade). It conflicts with `FOR SHARE`, so an approval and a binding activation of this
     * pack exclude each other, while the foreign keys' `FOR KEY SHARE` does not conflict with it,
     * so a binding or a version that names the pack is still inserted. Needs a transaction.
     */
    fun lockForNoKeyUpdate(packId: UUID): RegulatoryPack?
}

/** The fields a proposal supplies for a new `DRAFT` version of [packId] (ADR 0060 D3). */
data class NewRegulatoryPackVersion(
    val packId: UUID,
    val versionNumber: Int,
    val effectiveFrom: LocalDate,
    val changeSummary: String,
    val proposedBy: UUID,
)

/**
 * Every column the application role may update on a version (ERD grant), as a whole state. A
 * caller starts from [from] and changes only what its transition sets.
 */
data class RegulatoryPackVersionLifecycleChange(
    val status: RegulatoryPackVersionStatus,
    val statusReason: String?,
    val effectiveTo: LocalDate?,
    val parameterRevision: Int,
    val contentDigest: String?,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val approvedBy: UUID?,
    val approvedAt: OffsetDateTime?,
    val updatedBy: UUID,
) {
    /** Builds the change that starts from a version's current lifecycle columns. */
    companion object {
        /**
         * [current]'s lifecycle columns unchanged, attributed to [updatedBy]; callers `copy` it to
         * set the columns their transition changes.
         */
        fun from(
            current: RegulatoryPackVersion,
            updatedBy: UUID,
        ): RegulatoryPackVersionLifecycleChange =
            RegulatoryPackVersionLifecycleChange(
                status = current.status,
                statusReason = current.statusReason,
                effectiveTo = current.effectiveTo,
                parameterRevision = current.parameterRevision,
                contentDigest = current.contentDigest,
                submittedBy = current.submittedBy,
                submittedAt = current.submittedAt,
                approvedBy = current.approvedBy,
                approvedAt = current.approvedAt,
                updatedBy = updatedBy,
            )
    }
}

/** The port over `regulatory_pack_version` (#503, ADR 0060 D3 and W1). */
interface RegulatoryPackVersionStore : RegulatoryPackVersionInForceReads {
    /** Inserts a `DRAFT` at `parameter_revision` 1; needs a transaction. */
    fun insert(version: NewRegulatoryPackVersion): RegulatoryPackVersion

    /** The version by id, without locking; null when none. */
    fun findById(versionId: UUID): RegulatoryPackVersion?

    /** Takes the row `FOR UPDATE`; needs a transaction. */
    fun lockForUpdate(versionId: UUID): RegulatoryPackVersion?

    /**
     * Writes a preparation act's [change] to [current] (amend, submit, withdraw, return, reject),
     * conditional on its id and [RegulatoryPackVersion.rowVersion]; stamps `updated_at` and
     * `row_version + 1`. Null when the condition no longer held.
     *
     * Through `regulatory_lifecycle.prepare_pack_version` (V68, ADR 0060 Q18): the application role
     * holds no UPDATE on the lifecycle columns, so the function refuses every other transition.
     * Needs a transaction. A change to `APPROVED` or `SUPERSEDED` is refused with
     * [IllegalStateException] before any write: those are [approve]'s. A constraint the write
     * breaks is thrown as [PackVersionConstraintViolation].
     */
    fun updateLifecycle(
        current: RegulatoryPackVersion,
        change: RegulatoryPackVersionLifecycleChange,
    ): RegulatoryPackVersion?

    /**
     * Approves [current] and, when [predecessor] is given, supersedes it the day before [current]
     * starts, in one call (`regulatory_lifecycle.approve_pack_version`, V68): the predecessor is
     * closed first, so the approved windows never overlap. Null when either row changed since it
     * was read. The approval stamps `approved_by` and `approved_at` from the arguments.
     *
     * Needs a transaction. [current] must be `PENDING_APPROVAL`, checked before any write.
     */
    fun approve(
        current: RegulatoryPackVersion,
        predecessor: RegulatoryPackVersion?,
        approvedBy: UUID,
        approvedAt: OffsetDateTime,
    ): RegulatoryPackVersion?

    /**
     * The next `version_number` of [packId]: one more than the highest of any status, or 1 for a
     * pack with no version. A read, so a concurrent proposal is refused by the unique key, not
     * here.
     */
    fun nextVersionNumber(packId: UUID): Int

    /** The version of [packId] still in preparation (`DRAFT` or `PENDING_APPROVAL`), or null. */
    fun findOpenVersion(packId: UUID): RegulatoryPackVersion?

    /**
     * Takes the `APPROVED` version of [packId] with the latest `effective_from` `FOR UPDATE`, or
     * null when the pack has none. Needs a transaction. Only an act that will change the
     * predecessor takes this lock; an early check reads [findLatestApproved].
     *
     * The `ORDER BY ... LIMIT 1 FOR UPDATE` may return no row after a wait: a concurrent approval
     * can have superseded the row this read chose. That is safe because a pack has one open version
     * at a time (`uq_regulatory_pack_version_open`), so two approvals of one pack never wait on
     * each other's predecessor in a state the other could change.
     */
    fun lockLatestApproved(packId: UUID): RegulatoryPackVersion?
}

/**
 * The reads over `regulatory_pack_version` that answer by date or page the versions in force
 * (#510). They sit on their own interface, which [RegulatoryPackVersionStore] extends, because the
 * store's own declarations already reach detekt's `TooManyFunctions` limit for an interface.
 */
interface RegulatoryPackVersionInForceReads {
    /**
     * The `APPROVED` or `SUPERSEDED` version of [packId] whose window holds [date]: its
     * `effective_from` is on or before it and its `effective_to` is null or on or after it, or
     * null. Read without a lock. The exclusion constraint leaves at most one such row; the order
     * and the limit keep the read on
     * `idx_regulatory_pack_version_in_force` (#510, W3).
     */
    fun findInForce(
        packId: UUID,
        date: LocalDate,
    ): RegulatoryPackVersion?

    /**
     * The `APPROVED` and `SUPERSEDED` versions of every pack, in id order, strictly after [afterId]
     * (from the start when null), at most [limit] of them. Read without a lock; [limit] must be
     * between 1 and 1000. The daily content check pages through it (#510, ADR 0060 Q1).
     */
    fun listInForce(
        afterId: UUID?,
        limit: Int,
    ): List<RegulatoryPackVersion>

    /**
     * The `APPROVED` version of [packId] with the latest `effective_from`, read without a lock, or
     * null when the pack has none. For an early refusal only; it takes no lock.
     */
    fun findLatestApproved(packId: UUID): RegulatoryPackVersion?
}
