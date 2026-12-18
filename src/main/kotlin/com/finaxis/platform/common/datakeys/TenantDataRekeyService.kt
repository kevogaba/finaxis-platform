package com.finaxis.platform.common.datakeys

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.persistence.SystemActor
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** The outcome of one re-key of a tenant (#505, ADR 0060 W6 step 5). */
data class RekeyResult(
    /** The active version the re-key ended on, or `0` when the tenant holds no active version. */
    val keyVersion: Int,
    /** The number of ciphertexts moved, by source name. Zero for a source with nothing to move. */
    val reencrypted: Map<String, Int>,
    /** The ciphertexts still under a version other than [keyVersion] after the re-key. */
    val remaining: Long,
)

/**
 * Moves a tenant's ciphertext onto its active key version, one bounded batch at a time (#505,
 * ADR 0060 W6 step 5). It is the work behind both a rotation's re-key job and the maintenance
 * job's safety net.
 *
 * Each batch is its own transaction, and it does three things under one `FOR SHARE` lock on the
 * tenant's active version: it reads that version, runs the tenant's own [TenantDataScope] around
 * the source, and pins the batch's target to the version it read. A rotation that commits during
 * the run therefore changes the target of the next batch only, never of a batch in flight, and a
 * writer waits for a batch exactly as it waits for any other encryption. The loop over sources and
 * batches is per tenant; no scope is ever open across a loop over several tenants.
 *
 * Idempotent and safe to retry: a source moves only what is not under its target, so a second
 * run after a completed one moves nothing, and a run that dies mid-way resumes from the rows still
 * under an older version. Each completed run writes one `SYSTEM` audit row of ids and counts; it
 * never carries a plaintext, an envelope or key material.
 */
@Service
class TenantDataRekeyService(
    private val store: TenantDataKeyStore,
    private val sources: List<TenantCiphertextSource>,
    private val properties: DataKeyProperties,
    transactionManager: PlatformTransactionManager,
    private val auditService: AuditService,
    private val meterRegistry: MeterRegistry,
) {
    private val batches = TransactionTemplate(transactionManager)

    /**
     * Re-keys every source of [organisationId] to its active version and reports what moved. A
     * tenant with no active version moves nothing and reports every ciphertext as remaining.
     */
    fun rekey(organisationId: UUID): RekeyResult {
        val reencrypted =
            sources.associate { source -> source.sourceName to moveAll(organisationId, source) }
        val active = store.findActive(organisationId)
        val activeVersion = active?.metadata?.keyVersion ?: NO_VERSION
        val remaining =
            sources.sumOf { source ->
                source
                    .countByKeyVersion(organisationId)
                    .filterKeys { it != activeVersion }
                    .values
                    .sum()
            }
        val total = reencrypted.values.sum()
        reencrypted.forEach { (source, moved) ->
            meterRegistry
                .counter(REENCRYPTED_METRIC, SOURCE_TAG, source)
                .increment(moved.toDouble())
        }
        meterRegistry.counter(OPERATIONS_METRIC, OPERATION_TAG, OPERATION_REKEY).increment()
        recordCompletion(organisationId, active?.metadata?.id, activeVersion, total, remaining)
        log.info(
            "Tenant data re-key finished: organisationId={} keyVersion={} reencrypted={} " +
                "remaining={}",
            organisationId,
            activeVersion,
            total,
            remaining,
        )
        return RekeyResult(activeVersion, reencrypted, remaining)
    }

    /** Runs batches of [source] until one moves nothing, and returns the total moved. */
    private fun moveAll(
        organisationId: UUID,
        source: TenantCiphertextSource,
    ): Int {
        var total = 0
        while (true) {
            val moved = batch(organisationId, source)
            if (moved == 0) return total
            total += moved
        }
    }

    /**
     * One batch in its own transaction: the tenant's active version is locked for share, its scope
     * is opened for the source, and the source moves at most `rekey-batch-size` ciphertexts to it.
     * A tenant with no active version moves nothing.
     */
    private fun batch(
        organisationId: UUID,
        source: TenantCiphertextSource,
    ): Int =
        requireNotNull(
            batches.execute {
                val active = store.findActiveForShare(organisationId)
                if (active == null) {
                    0
                } else {
                    TenantDataScope.within(organisationId) {
                        source.reencryptBatch(
                            organisationId,
                            active.metadata.keyVersion,
                            properties.rekeyBatchSize,
                        )
                    }
                }
            },
        )

    /**
     * Writes the run's one audit row, in its own transaction: ids and counts only. A tenant with no
     * active version has nothing to re-key to, so it writes no row.
     */
    private fun recordCompletion(
        organisationId: UUID,
        activeVersionId: UUID?,
        activeVersion: Int,
        total: Int,
        remaining: Long,
    ) {
        if (activeVersion == NO_VERSION) return
        batches.executeWithoutResult {
            auditService.record(
                AuditCommand(
                    actorType = SYSTEM_ACTOR_TYPE,
                    actorId = SystemActor.ID.toString(),
                    tenantId = organisationId.toString(),
                    action = TenantDataKeyAuditActions.REKEY,
                    resourceType = RESOURCE_TYPE,
                    resourceId = activeVersionId?.toString(),
                    outcome = AuditOutcome.SUCCESS,
                    // Null: the audit severity policy chooses it, as for every system audit row.
                    severity = null,
                    metadata =
                        mapOf(
                            "keyVersion" to activeVersion,
                            "reencrypted" to total,
                            "remaining" to remaining,
                        ),
                ),
            )
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(TenantDataRekeyService::class.java)
        const val NO_VERSION = 0
        const val SYSTEM_ACTOR_TYPE = "SYSTEM"
        const val RESOURCE_TYPE = "TENANT_DATA_KEY"
        const val REENCRYPTED_METRIC = "finaxis.data_keys.reencrypted"
        const val SOURCE_TAG = "source"
        const val OPERATIONS_METRIC = "finaxis.data_keys.operations"
        const val OPERATION_TAG = "operation"
        const val OPERATION_REKEY = "rekey"
    }
}
