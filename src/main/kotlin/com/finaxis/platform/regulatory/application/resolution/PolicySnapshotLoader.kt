package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import org.springframework.stereotype.Component

/**
 * Turns an approved version into its [PolicySnapshot] (ADR 0060 W3 step 4, #510). A cached
 * snapshot is returned as it is and counts nothing. Otherwise the version's content is checked
 * (decision H) and, when it verifies, decoded and cached; a mismatch is logged and counted, never
 * cached, and refused as `regulatory.pack_version_content_mismatch`.
 */
@Component
class PolicySnapshotLoader(
    private val cache: PolicySnapshotCache,
    private val contentCheck: PackVersionContentCheck,
    private val telemetry: RegulatoryPolicyTelemetry,
) {
    /**
     * The snapshot of [version] of [pack]: the cached one, else the verified and decoded content,
     * stored unless a racing load stored first. Refuses a content mismatch with a 409.
     */
    fun snapshotOf(
        version: RegulatoryPackVersion,
        pack: RegulatoryPack,
    ): PolicySnapshot {
        cache.get(version.id)?.let { return it }
        return when (val verdict = contentCheck.check(version, pack)) {
            is ContentVerdict.Mismatch -> {
                telemetry.mismatchDetected(version.id, verdict.reason, ContentCheckSource.LOAD)
                throw RegulatoryPolicyErrors.contentMismatch
            }

            is ContentVerdict.Verified -> {
                val snapshot = decodeCounted(version, verdict.parameters)
                telemetry.contentCheck(
                    ContentCheckSource.LOAD,
                    ContentCheckOutcome.VERIFIED,
                    null,
                )
                cache.putIfAbsent(snapshot)
            }
        }
    }

    /**
     * Decodes a verified revision. A decode failure (a stored value whose type the catalogue no
     * longer gives its key, for example) is counted as a load `error` and rethrown unchanged: the
     * refusal names the key only, and nothing is cached.
     */
    private fun decodeCounted(
        version: RegulatoryPackVersion,
        parameters: List<ValidatedParameter>,
    ): PolicySnapshot =
        try {
            PolicySnapshots.of(version, parameters)
        } catch (failure: IllegalStateException) {
            telemetry.contentCheck(ContentCheckSource.LOAD, ContentCheckOutcome.ERROR, null)
            throw failure
        }
}
