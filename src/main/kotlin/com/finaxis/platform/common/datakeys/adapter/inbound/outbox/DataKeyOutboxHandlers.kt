package com.finaxis.platform.common.datakeys.adapter.inbound.outbox

import com.finaxis.platform.common.datakeys.TenantDataKeyRotated
import com.finaxis.platform.common.datakeys.adapter.outbound.jobrunr.TenantDataRekeyJobRequest
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxHandlerHints
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.context.annotation.ImportRuntimeHints
import org.springframework.stereotype.Component

/** What happens after a data-key rotation commits. */
@Component
@ImportRuntimeHints(DataKeyOutboxHints::class)
class DataKeyOutboxHandlers(
    private val jobs: JobRequestScheduler,
) {
    /** Moves the tenant's ciphertext to the new version: one job for each version. */
    @OutboxHandler(id = "data-keys.rekey-tenant")
    fun rekeyTenant(event: TenantDataKeyRotated) {
        jobs.enqueue(
            deterministicJobId("tenant-data-rekey:${event.organisationId}:${event.keyVersion}"),
            TenantDataRekeyJobRequest(event.organisationId),
        )
    }
}

/** The native image's metadata for [DataKeyOutboxHandlers] and the event they take. */
class DataKeyOutboxHints : OutboxHandlerHints(DataKeyOutboxHandlers::class.java)
