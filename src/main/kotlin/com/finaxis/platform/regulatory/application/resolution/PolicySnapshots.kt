package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion

/**
 * The factory of [PolicySnapshot]s (ADR 0060 W3, #510). It is the only caller of the snapshot's
 * constructor, which a boundary rule proves (`RegulatoryPolicyBoundaryRuleTests`), so every
 * snapshot is a decoded, unmodifiable view of one approved version.
 */
object PolicySnapshots {
    private val decoder = PolicySnapshotDecoder()

    /**
     * The snapshot of [version] holding [parameters], the judged parameters of its stored revision.
     * Decodes them once; the result is immutable and carries the version's id, pack id, number
     * and start.
     */
    fun of(
        version: RegulatoryPackVersion,
        parameters: List<ValidatedParameter>,
    ): PolicySnapshot =
        PolicySnapshot(
            packVersionId = version.id,
            packId = version.packId,
            versionNumber = version.versionNumber,
            effectiveFrom = version.effectiveFrom,
            values = decoder.decode(parameters),
        )
}
