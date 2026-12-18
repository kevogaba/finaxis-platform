package com.finaxis.platform.regulatory.application.policy

import java.time.LocalDate
import java.util.UUID

/**
 * The one read path for market rules (ADR 0060 W3, #510). A consumer asks for a snapshot of the
 * approved values in force, uses its accessors, and stores the snapshot's `packVersionId` with any
 * result it persists (ADR 0060 D4). Each call authorises nothing: the consuming module decides who
 * may act, since a read of a pack's rules is not a tenant's data (W3).
 */
interface RegulatoryPolicy {
    /**
     * The snapshot of the pack bound to [organisationId] on [businessDate] and the version of that
     * pack in force on the date. Refuses with `regulatory.binding_missing` when no binding is in
     * force, or `regulatory.pack_version_missing` when the pack has no version in force.
     */
    fun forTenant(
        organisationId: UUID,
        businessDate: LocalDate,
    ): PolicySnapshot

    /**
     * The snapshot of the version of the pack [packCode] in force on [date], for platform reads
     * that have no tenant (#513, #515). Refuses with `regulatory.pack_not_found` for an unknown
     * code and `regulatory.pack_version_missing` when no version is in force on the date.
     */
    fun forPack(
        packCode: String,
        date: LocalDate,
    ): PolicySnapshot
}
