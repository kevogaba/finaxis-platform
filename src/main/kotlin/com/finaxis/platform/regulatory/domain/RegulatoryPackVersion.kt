package com.finaxis.platform.regulatory.domain

import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * One effective-dated version of a [RegulatoryPack] (ADR 0060 D3 and W1). A version holds the
 * cited parameters of [parameterRevision] and governs the dates from [effectiveFrom] to
 * [effectiveTo]. Approved versions of one pack never govern the same date, which the database
 * enforces with an exclusion constraint. Mirrors `regulatory_pack_version` in
 * `docs/database/regulatory-erd.md`.
 *
 * The version-number and content digest rules, and the separation of duties between the author,
 * the submitter and the checker, belong to the lifecycle that #509 introduces, not to this type.
 */
data class RegulatoryPackVersion(
    val id: UUID,
    val packId: UUID,
    val versionNumber: Int,
    val status: RegulatoryPackVersionStatus,
    val statusReason: String?,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val changeSummary: String,
    val parameterRevision: Int,
    val contentDigest: String?,
    val proposedBy: UUID,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val approvedBy: UUID?,
    val approvedAt: OffsetDateTime?,
    val rowVersion: Long,
) {
    /** Constants shared by the version's persistence and its audit and transition records. */
    companion object {
        /** The aggregate type a version's transition-log rows are keyed by. */
        const val AGGREGATE_TYPE = "REGULATORY_PACK_VERSION"
    }
}

/**
 * The state of a [RegulatoryPackVersion] (ADR 0060 W1). `DRAFT` and `PENDING_APPROVAL` are the
 * versions in preparation; `APPROVED` and `SUPERSEDED` are in force. `REJECTED` and `CANCELLED`
 * are terminal. Mirrors `chk_regulatory_pack_version_status`.
 */
enum class RegulatoryPackVersionStatus {
    /** Being prepared; its author may still amend it. */
    DRAFT,

    /** Submitted for a second person's decision. */
    PENDING_APPROVAL,

    /** Approved and in force for its dates. */
    APPROVED,

    /** Refused by the checker, with a reason. */
    REJECTED,

    /** Withdrawn by its author, with a reason. */
    CANCELLED,

    /** Replaced by an approved successor; its `effectiveTo` is then set. */
    SUPERSEDED,
}
