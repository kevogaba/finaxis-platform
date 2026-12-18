package com.finaxis.platform.common.datakeys

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.scheduling.BoundedRotation
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.util.UUID

/**
 * What one maintenance run did (#505, ADR 0060 decision I). Every count is real work, never an
 * attempt:
 *
 * - [created]: tenants that this run gave their first version (a key the run inserted).
 * - [rekeyed]: tenants whose stranded ciphertext this run re-keyed and that moved at least one
 *   ciphertext to the active version.
 * - [reencrypted]: the ciphertexts moved, summed over [rekeyed] tenants and every source.
 * - [failed]: tenants whose backfill or re-key threw. Each is logged by its class name only, and
 *   the run continues with the next tenant. [failureClass] is the class name of the first such
 *   failure, or `null` when none failed.
 */
data class MaintenanceResult(
    val created: Int,
    val rekeyed: Int,
    val reencrypted: Int,
    val failed: Int,
    val failureClass: String? = null,
)

/**
 * The work of the recurring tenant-data-key maintenance job (#505, ADR 0060 decision I). It does
 * two things, each bounded by `maintenance.max-organisations-per-run`:
 *
 * - **Backfill.** A tenant that predates the key, or whose approval ran before the key existed,
 *   gets its version 1 as the `SYSTEM` actor. A tenant that already holds a version is skipped.
 * - **Safety net.** A tenant with a retired version that still has ciphertext under a version other
 *   than its active one is re-keyed directly, by [TenantDataRekeyService.rekey], in this run. It
 *   does not enqueue a job: JobRunr does not enqueue an id that already exists, in any state, so an
 *   enqueue cannot recover a lost or failed re-key. Calling the service directly does.
 *
 * Each tenant is isolated: a runtime failure in one tenant's backfill or re-key is logged by the
 * exception's class name and the run moves on to the next tenant. The failed tenants are counted in
 * [MaintenanceResult.failed], and the job reports the run as failed when there were any.
 *
 * Each step examines one window of at most `maintenance.max-organisations-per-run` tenants, in id
 * order. The window is chosen by the run's hour ([BoundedRotation], ADR 0041), so each hourly run
 * takes the next window: a tenant that fails, or that stays first in the order, cannot hold back
 * the tenants behind it, and every tenant is examined within `ceil(total / limit)` runs. A failed
 * tenant still uses up its slot; it is not retried within the run. The default schedule is hourly
 * (`0 20 * * * *`), so the hour advances once per run.
 *
 * Runs are idempotent: a second run over a settled tenant creates and re-keys nothing and writes
 * no audit row for it. A fresh rotation already schedules its own re-key job; the safety net is the
 * backstop for a re-key that never finished.
 */
@Service
class TenantDataKeyMaintenance(
    private val store: TenantDataKeyStore,
    private val keys: TenantDataKeyService,
    private val rekey: TenantDataRekeyService,
    private val properties: DataKeyProperties,
    private val clock: Clock,
) {
    /** Runs both steps once, each over this hour's window, and reports what it did. */
    fun run(): MaintenanceResult {
        val limit = properties.maintenance.maxOrganisationsPerRun
        val hour = clock.instant().epochSecond / SECONDS_PER_HOUR
        val outcome = RunOutcome()
        val awaiting = store.countOrganisationsAwaitingKey()
        store
            .organisationsAwaitingKey(limit, BoundedRotation.windowOffset(awaiting, limit, hour))
            .forEach { organisationId ->
                outcome.isolated(organisationId) {
                    if (keys.createInitialKey(organisationId, SystemActor.ID)) outcome.created++
                }
            }
        val retired = store.countOrganisationsWithRetiredKeys()
        store
            .organisationsWithRetiredKeys(limit, BoundedRotation.windowOffset(retired, limit, hour))
            .forEach { organisationId ->
                outcome.isolated(organisationId) { reKeyIfStranded(organisationId, outcome) }
            }
        return outcome.result()
    }

    /**
     * Re-keys [organisationId] only when ciphertext sits under a version other than active.
     */
    private fun reKeyIfStranded(
        organisationId: UUID,
        outcome: RunOutcome,
    ) {
        val active = store.findActive(organisationId)?.metadata?.keyVersion ?: return
        val stranded =
            keys.ciphertextCounts(organisationId).any { (version, count) ->
                version != active && count > 0L
            }
        if (!stranded) return
        val moved =
            rekey
                .rekey(organisationId)
                .reencrypted.values
                .sum()
        if (moved > 0) {
            outcome.rekeyed++
            outcome.reencrypted += moved
        }
    }

    /** The counts of one run, and the isolation of each tenant's work within it. */
    private class RunOutcome {
        var created = 0
        var rekeyed = 0
        var reencrypted = 0
        private var failed = 0
        private var failureClass: String? = null

        /**
         * Runs [work] for one tenant. A runtime failure is counted and logged by its class name
         * only: the message can carry SQL or data, and the throwable is never passed to the logger.
         */
        @Suppress("TooGenericExceptionCaught")
        fun isolated(
            organisationId: UUID,
            work: () -> Unit,
        ) {
            try {
                work()
            } catch (ex: RuntimeException) {
                failed++
                if (failureClass == null) failureClass = ex.javaClass.name
                log.warn(
                    "Tenant data key maintenance failed for organisation {}: {}",
                    organisationId,
                    ex.javaClass.name,
                )
            }
        }

        fun result() = MaintenanceResult(created, rekeyed, reencrypted, failed, failureClass)
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(TenantDataKeyMaintenance::class.java)
        const val SECONDS_PER_HOUR = 3_600L
    }
}
