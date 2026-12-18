package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionInForceReads
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.util.UUID

/**
 * The implementation of the market-rules read path (ADR 0060 W3, #510 decision E). A tenant's
 * snapshot resolves its binding, then the pack's version in force on the date; a pack code
 * resolves the pack, then the same version. The binding and the version in force are read on every
 * call, so a version boundary, a supersession and a binding change are seen at once; only a
 * version's verified content is cached ([PolicySnapshotLoader]). It opens no transaction: it joins
 * the caller's, or runs autocommit reads.
 *
 * Each call records one resolution: its outcome when it succeeds or refuses with one of the four
 * named refusals. Any other failure (a database error, a binding naming a pack the table does not
 * hold) is not counted, because the outcome enum has no value for it.
 */
@Service
class RegulatoryPolicyService(
    private val bindings: TenantPackBindingLookup,
    private val packs: RegulatoryPackStore,
    private val versions: RegulatoryPackVersionInForceReads,
    private val loader: PolicySnapshotLoader,
    private val telemetry: RegulatoryPolicyTelemetry,
) : RegulatoryPolicy {
    /**
     * The snapshot of the pack bound to [organisationId] on [businessDate] and its version in
     * force that day. Refuses with `regulatory.binding_missing` or
     * `regulatory.pack_version_missing`.
     */
    override fun forTenant(
        organisationId: UUID,
        businessDate: LocalDate,
    ): PolicySnapshot =
        resolve(PolicyEntry.TENANT) {
            val packId =
                bindings.boundPackId(organisationId, businessDate)
                    ?: throw RegulatoryPolicyErrors.bindingMissing
            inForce(packById(packId), businessDate)
        }

    /**
     * The snapshot of the version of the pack [packCode] in force on [date]. Refuses with
     * `regulatory.pack_not_found` or `regulatory.pack_version_missing`.
     */
    override fun forPack(
        packCode: String,
        date: LocalDate,
    ): PolicySnapshot =
        resolve(PolicyEntry.PACK) {
            inForce(packs.findByCode(packCode) ?: throw RegulatoryPolicyErrors.packNotFound, date)
        }

    /** The pack's version in force on [date], loaded and verified; refuses when there is none. */
    private fun inForce(
        pack: RegulatoryPack,
        date: LocalDate,
    ): PolicySnapshot {
        val version =
            versions.findInForce(pack.id, date)
                ?: throw RegulatoryPolicyErrors.packVersionMissing
        return loader.snapshotOf(version, pack)
    }

    /** The pack a binding names. The binding's foreign key makes its absence a fault. */
    private fun packById(packId: UUID): RegulatoryPack =
        checkNotNull(packs.findById(packId)) { "A binding names a pack the table does not hold." }

    /** Runs one resolution and counts it by [entry] and its outcome, then rethrows a refusal. */
    private inline fun resolve(
        entry: PolicyEntry,
        block: () -> PolicySnapshot,
    ): PolicySnapshot {
        try {
            val snapshot = block()
            telemetry.resolution(entry, ResolutionOutcome.RESOLVED)
            return snapshot
        } catch (refusal: ApplicationException) {
            outcomeOf(refusal.code)?.let { telemetry.resolution(entry, it) }
            throw refusal
        }
    }

    /** The outcome tag of a named refusal, or null for a code this read path does not count. */
    private fun outcomeOf(code: String): ResolutionOutcome? =
        when (code) {
            RegulatoryPolicyErrors.BINDING_MISSING -> ResolutionOutcome.BINDING_MISSING
            RegulatoryPolicyErrors.PACK_NOT_FOUND -> ResolutionOutcome.PACK_NOT_FOUND
            RegulatoryPolicyErrors.PACK_VERSION_MISSING -> ResolutionOutcome.PACK_VERSION_MISSING
            RegulatoryPolicyErrors.CONTENT_MISMATCH -> ResolutionOutcome.CONTENT_MISMATCH
            else -> null
        }
}
