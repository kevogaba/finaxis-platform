package com.finaxis.platform.regulatory.domain

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The statuses of a tenant's regulatory binding (ADR 0060 W2, Q5; ERD #512). */
enum class RegulatoryBindingStatus {
    /** Requested and waiting for its checker: a draft's pack, a change, or an initial binding. */
    PENDING_APPROVAL,

    /** The binding in force from its start, open-ended or ended later. */
    ACTIVE,

    /** A former binding, ended the day before its successor starts. */
    ENDED,

    /** Refused by its checker; kept as evidence. */
    REJECTED,

    /** Withdrawn by its requester on the draft path, without a checker; kept as evidence. */
    WITHDRAWN,
}

/**
 * One row of `organisation_regulatory_binding` (#512). Immutable: the store returns a fresh copy
 * on every read and every conditional update.
 *
 * [effectiveFrom] is null while a tenant-draft binding is pending, and for one rejected or
 * withdrawn with its draft. [effectiveTo] is inclusive and null while the binding is open-ended.
 * [approvedBy] is the checker that activated or rejected the row (an `ENDED` row keeps its
 * activator; a withdrawal has none); [decidedAt] is set once the row left `PENDING_APPROVAL`.
 */
data class OrganisationRegulatoryBinding(
    val id: UUID,
    val organisationId: UUID,
    val packId: UUID,
    val effectiveFrom: LocalDate?,
    val effectiveTo: LocalDate?,
    val status: RegulatoryBindingStatus,
    val requestedBy: UUID,
    val approvedBy: UUID?,
    val decidedAt: Instant?,
    val rowVersion: Long,
)
