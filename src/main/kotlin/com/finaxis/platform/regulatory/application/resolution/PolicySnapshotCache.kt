package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The verified snapshots of this process, one per approved version id (ADR 0060 W3 step 5, #510
 * decision F). It is in memory and nothing else, so it is empty at every start by construction; a
 * snapshot is cached only after its version's content verified, so a mismatch is never held here
 * and every later call on that version verifies again. There is no TTL and no size bound: one
 * entry per approved version, a few hundred bytes each.
 */
@Component
class PolicySnapshotCache {
    private val snapshots = ConcurrentHashMap<UUID, PolicySnapshot>()

    /** The snapshot cached for [versionId], or null when none is held. */
    fun get(versionId: UUID): PolicySnapshot? = snapshots[versionId]

    /** Stores [snapshot] unless one is present; returns the one kept. */
    fun putIfAbsent(snapshot: PolicySnapshot): PolicySnapshot =
        snapshots.putIfAbsent(snapshot.packVersionId, snapshot) ?: snapshot

    /** Drops the snapshot of [versionId] from this process, so its next load verifies again. */
    fun evict(versionId: UUID) {
        snapshots.remove(versionId)
    }

    /** How many snapshots this process holds. */
    fun size(): Int = snapshots.size
}
