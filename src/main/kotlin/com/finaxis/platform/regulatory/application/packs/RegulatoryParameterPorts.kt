package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.time.OffsetDateTime
import java.util.UUID

/**
 * One cited parameter to record against a version's revision (#503, ADR 0060 D5). [valueJson] is
 * the JSONB text of the value; the catalogue that validates it is #506's.
 */
data class NewRegulatoryParameter(
    val packVersionId: UUID,
    val parameterRevision: Int,
    val parameterKey: String,
    val valueType: RegulatoryParameterValueType,
    val valueJson: String,
    val sourceCitation: String,
    val createdBy: UUID,
)

/** The port over `regulatory_parameter` (#503, ADR 0060 D5, Q1). Insert-only, as the grant is. */
interface RegulatoryParameterStore {
    /**
     * Inserts every parameter in one statement and returns them sorted by key. An empty list
     * inserts nothing and returns nothing. Needs a transaction, so the revision is written whole
     * or not at all.
     */
    fun insertAll(parameters: List<NewRegulatoryParameter>): List<RegulatoryParameter>

    /** Every parameter of [packVersionId] at [parameterRevision], sorted by `parameter_key`. */
    fun findByRevision(
        packVersionId: UUID,
        parameterRevision: Int,
    ): List<RegulatoryParameter>
}

/**
 * One row of a version's transition log, as read back (#503,
 * `regulatory_pack_version_transition_log`).
 */
data class RegulatoryPackVersionTransitionLogEntry(
    val id: UUID,
    val packVersionId: UUID,
    val transitionName: String,
    val statusFrom: String,
    val statusTo: String,
    val reason: String?,
    val metadataJson: String,
    val createdAt: OffsetDateTime,
    val createdBy: UUID?,
)

/**
 * The read side of a version's transition log (#503). The write side is the shared executor's: the
 * `TransitionLogWriter` of this module persists each row, and #509's lifecycle drives it.
 */
interface RegulatoryPackVersionTransitionLog {
    /** Every row of [packVersionId], oldest first (`created_at`, then `id`). */
    fun listForVersion(packVersionId: UUID): List<RegulatoryPackVersionTransitionLogEntry>
}
