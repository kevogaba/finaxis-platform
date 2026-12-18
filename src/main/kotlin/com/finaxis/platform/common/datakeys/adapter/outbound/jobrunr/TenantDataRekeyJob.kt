package com.finaxis.platform.common.datakeys.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataRekeyScheduler
import com.finaxis.platform.common.datakeys.TenantDataRekeyService
import com.finaxis.platform.common.jobs.deterministicJobId
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.jobrunr.scheduling.JobRequestScheduler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

/**
 * Serializable JobRunr request to re-key one tenant's ciphertext to its active version (#505, ADR
 * 0060 W6 step 5). The request names the tenant only: the handler re-keys to whatever version is
 * active when it runs, so a job that runs after a later rotation simply moves the data further.
 */
data class TenantDataRekeyJobRequest
    @JvmOverloads
    constructor(
        val organisationId: UUID = UUID(0, 0),
    ) : JobRequest {
        /** Identifies the Spring-managed handler that processes this background job. */
        override fun getJobRequestHandler(): Class<out JobRequestHandler<*>> =
            TenantDataRekeyJobRequestHandler::class.java
    }

/**
 * JobRunr-backed [TenantDataRekeyScheduler] (#505, ADR 0060 W6 step 5).
 *
 * Enqueued after the caller's transaction commits. JobRunr's storage takes its own connection, so
 * an enqueue inside the transaction would survive a rollback and re-key toward a version that was
 * never made active (the same rule as the daily-balance build scheduler). Outside a transaction
 * it enqueues directly. The job id is derived from the tenant and the version, so a repeated
 * request is the same job, and a lost enqueue is recovered by the maintenance job.
 */
@Component
class JobRunrTenantDataRekeyScheduler(
    private val jobRequestScheduler: JobRequestScheduler,
) : TenantDataRekeyScheduler {
    override fun scheduleRekey(
        organisationId: UUID,
        keyVersion: Int,
    ) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            enqueue(organisationId, keyVersion)
            return
        }
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() = enqueueAfterCommit(organisationId, keyVersion)
            },
        )
    }

    private fun enqueue(
        organisationId: UUID,
        keyVersion: Int,
    ) {
        jobRequestScheduler.enqueue(
            deterministicJobId("tenant-data-rekey:$organisationId:$keyVersion"),
            TenantDataRekeyJobRequest(organisationId),
        )
    }

    /**
     * The after-commit enqueue. The rotation is already committed, so a failure here must not fail
     * the caller: it is logged by class name and the maintenance job re-keys the tenant later.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun enqueueAfterCommit(
        organisationId: UUID,
        keyVersion: Int,
    ) {
        try {
            enqueue(organisationId, keyVersion)
        } catch (ex: RuntimeException) {
            log.warn(
                "Tenant data re-key could not be enqueued after commit: organisationId={} " +
                    "exceptionClass={}",
                organisationId,
                ex.javaClass.name,
            )
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(JobRunrTenantDataRekeyScheduler::class.java)
    }
}

/**
 * Runs the re-key through [TenantDataRekeyService], which opens the tenant's scope itself for each
 * batch, so the job needs no ambient request context.
 *
 * A failure never carries its message to JobRunr (the sanitised-failure convention of
 * `SanitisedJobFailureException`, #24 and ADR 0060): the handler logs the class names and
 * message-free frames, then rethrows a
 * [TenantDataRekeyFailedException] that names only the exception class. It stays retryable, and
 * the re-key is idempotent, so JobRunr's retries reach the same rows.
 */
@Component
class TenantDataRekeyJobRequestHandler(
    private val rekey: TenantDataRekeyService,
) : JobRequestHandler<TenantDataRekeyJobRequest> {
    // The handler must catch every failure: the re-key can raise any type, and each one is logged
    // message-free and replaced by a retryable exception that names only its class. The original
    // is not passed on as a cause, so no message reaches JobRunr.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    override fun run(jobRequest: TenantDataRekeyJobRequest) {
        try {
            rekey.rekey(jobRequest.organisationId)
        } catch (failure: Exception) {
            log.warn(
                "Tenant data re-key failed: organisationId={} exceptionClass={} " +
                    "rootCauseClass={}\n{}",
                jobRequest.organisationId,
                failure.javaClass.name,
                failure.rootCauseClassNameOrUnavailable(),
                failure.toMessageFreeStackTraceOrUnavailable(),
            )
            throw TenantDataRekeyFailedException(
                failure.javaClass.name,
                failure.holdsInterruption(),
            )
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(TenantDataRekeyJobRequestHandler::class.java)
    }
}

/**
 * Whether the cause chain of this throwable holds an [InterruptedException]. A cycle in the chain
 * ends the walk, as in `SanitisedJobFailureException`, and a failing `cause` getter is treated as
 * the end of the chain.
 */
private fun Throwable.holdsInterruption(): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (current is InterruptedException) return true
        current = runCatching { current.cause }.getOrNull()
    }
    return false
}

/**
 * What the re-key handler throws to JobRunr in place of the failure it has logged: a retryable
 * [RuntimeException] whose message is the failing exception's class name and no cause, except a
 * message-free [InterruptedException] when the original chain held one (JobRunr uses it to detect a
 * stopped server).
 */
class TenantDataRekeyFailedException(
    safeDetail: String,
    interrupted: Boolean,
) : RuntimeException(safeDetail, if (interrupted) InterruptedException() else null)
