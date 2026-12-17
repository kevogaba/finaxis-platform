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
interface RegulatoryPackVersionStore {
    /** Inserts a `DRAFT` at `parameter_revision` 1; needs a transaction. */
    fun insert(version: NewRegulatoryPackVersion): RegulatoryPackVersion

    /** The version by id, without locking; null when none. */
    fun findById(versionId: UUID): RegulatoryPackVersion?

    /** Takes the row `FOR UPDATE`; needs a transaction. */
    fun lockForUpdate(versionId: UUID): RegulatoryPackVersion?

    /**
     * Writes [change] to [current], conditional on its id and [RegulatoryPackVersion.rowVersion];
     * stamps `updated_at` and `row_version + 1`. Null when the condition no longer held.
     */
    fun updateLifecycle(
        current: RegulatoryPackVersion,
        change: RegulatoryPackVersionLifecycleChange,
    ): RegulatoryPackVersion?
}
