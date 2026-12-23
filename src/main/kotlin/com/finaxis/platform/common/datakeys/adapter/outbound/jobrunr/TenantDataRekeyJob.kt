package com.finaxis.platform.common.datakeys.adapter.outbound.jobrunr

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.TenantDataRekeyService
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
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
