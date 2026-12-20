package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionInForceReads
import com.finaxis.platform.regulatory.config.RegulatoryContentCheckProperties
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * One run of the daily content check (ADR 0060 Q1, #510 decision K). The recurring job is its only
 * caller; the job sees a failure only through [ContentSweepResult.failed], never a mismatch.
 */
fun interface ContentSweep {
    /** Checks every approved and superseded version once and reports what it found. */
    fun run(): ContentSweepResult
}

/**
 * What one run found. [checked] counts every version the run examined, failed ones included.
 * [mismatched] holds the ids of the versions whose content failed its check, a finding and not a
 * failure. [failed] counts the versions whose check itself threw, and [failureClass] is the first
 * such exception's class name, never its message.
 */
data class ContentSweepResult(
    val checked: Int,
    val verified: Int,
    val mismatched: List<UUID>,
    val failed: Int,
    val failureClass: String?,
) {
    /** The constants of [ContentSweepResult]. */
    companion object {
        /** The result of a run the switch turned off: nothing read and nothing published. */
        val DISABLED = ContentSweepResult(0, 0, emptyList(), 0, null)
    }
}

/**
 * The daily check of every approved and superseded pack version (ADR 0060 Q1, #510 decision K). It
 * checks each version directly with [PackVersionContentCheck] under source `SWEEP`, not through the
 * loader: a loader would count a load, skip the check on a cache hit, and cache what it verified.
 * A mismatch is evicted from this instance's [PolicySnapshotCache], counted and logged, and does
 * not fail the run. A check that throws is counted as failed, and the run goes on with the next
 * version. The check's parameters, its log rows and its pack are read in one snapshot per version
 * ([ContentSweepSupport]). The version row itself comes from the page query, which runs outside
 * that snapshot, so a re-point made between the page read and the check is checked against the
 * row the page held and is first reported by the next run (one day later, no false positive).
 *
 * Eviction is per instance: another replica keeps its cached snapshot until it restarts (ADR 0060
 * O1).
 */
@Component
class PackVersionContentSweep(
    private val versions: RegulatoryPackVersionInForceReads,
    private val packs: RegulatoryPackStore,
    private val contentCheck: PackVersionContentCheck,
    private val cache: PolicySnapshotCache,
    private val telemetry: RegulatoryPolicyTelemetry,
    private val support: ContentSweepSupport,
) : ContentSweep {
    private val log = LoggerFactory.getLogger(PackVersionContentSweep::class.java)

    /**
     * Checks every approved and superseded version, page by page in id order, and publishes the
     * run's mismatch count. Returns [ContentSweepResult.DISABLED] without reading when the switch
     * is off.
     */
    override fun run(): ContentSweepResult {
        if (!support.properties.enabled) return ContentSweepResult.DISABLED
        val tally = SweepTally()
        var after: UUID? = null
        do {
            val page = versions.listInForce(after, PAGE_SIZE)
            page.forEach { checkVersion(it, tally) }
            after = page.lastOrNull()?.id
        } while (page.size == PAGE_SIZE)
        telemetry.sweepCompleted(tally.mismatchCount())
        return tally.result()
    }

    /**
     * Checks one version in its own snapshot and records the outcome in [tally]. Any runtime
     * failure is caught on purpose: one version's failure is counted and the run goes on (decision
     * J), and [failed] logs only the class name, never the message.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun checkVersion(
        version: RegulatoryPackVersion,
        tally: SweepTally,
    ) {
        tally.examined()
        val verdict =
            try {
                support.inReadSnapshot {
                    contentCheck.check(version, checkNotNull(packs.findById(version.packId)))
                }
            } catch (failure: RuntimeException) {
                failed(version, failure, tally)
                return
            }
        when (verdict) {
            is ContentVerdict.Verified -> {
                telemetry.contentCheck(ContentCheckSource.SWEEP, ContentCheckOutcome.VERIFIED, null)
                tally.verified()
            }

            is ContentVerdict.Mismatch -> {
                cache.evict(version.id)
                telemetry.mismatchDetected(version.id, verdict.reason, ContentCheckSource.SWEEP)
                tally.mismatch(version.id)
            }
        }
    }

    /** Counts a check that threw and logs its version id and class name, never its message. */
    private fun failed(
        version: RegulatoryPackVersion,
        failure: RuntimeException,
        tally: SweepTally,
    ) {
        val className = failure.javaClass.name
        telemetry.contentCheck(ContentCheckSource.SWEEP, ContentCheckOutcome.ERROR, null)
        log.warn(
            "regulatory pack version content check failed versionId={} failure={}",
            version.id,
            className,
        )
        tally.failed(className)
    }

    /** One run's counts, built up version by version. */
    private class SweepTally {
        private var examinedCount = 0
        private var verifiedCount = 0
        private var failedCount = 0
        private var firstFailureClass: String? = null
        private val mismatches = mutableListOf<UUID>()

        /** How many versions mismatched so far. */
        fun mismatchCount(): Int = mismatches.size

        fun examined() {
            examinedCount++
        }

        fun verified() {
            verifiedCount++
        }

        fun mismatch(versionId: UUID) {
            mismatches.add(versionId)
        }

        /** Counts a failed check, keeping the first failure's class name. */
        fun failed(className: String) {
            failedCount++
            firstFailureClass = firstFailureClass ?: className
        }

        fun result(): ContentSweepResult =
            ContentSweepResult(
                checked = examinedCount,
                verified = verifiedCount,
                mismatched = mismatches.toList(),
                failed = failedCount,
                failureClass = firstFailureClass,
            )
    }

    private companion object {
        /** The page size of the id-keyset walk over the in-force versions. */
        const val PAGE_SIZE = 200
    }
}

/**
 * The sweep's switch and its per-version transaction, grouped to keep the sweep's constructor at
 * six parameters (#510 decision J). Each call of [inReadSnapshot] runs one read-only
 * `REPEATABLE READ` transaction, or joins the caller's when one is open, so a version's parameters,
 * its log rows and its pack are one snapshot. The version row is not part of it (see
 * [PackVersionContentSweep]). A throw rolls back the transaction it ran in.
 */
@Component
class ContentSweepSupport(
    val properties: RegulatoryContentCheckProperties,
    transactionManager: PlatformTransactionManager,
) {
    private val snapshots =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
            isReadOnly = true
        }

    /** Runs [block] in a read-only snapshot and returns its value. */
    fun <T : Any> inReadSnapshot(block: () -> T): T = checkNotNull(snapshots.execute { block() })
}
