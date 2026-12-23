package com.finaxis.platform.common.jobs

import com.finaxis.platform.common.integration.IntegrationException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.common.integration.failureKind
import org.jobrunr.JobRunrException
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap

/**
 * What a job handler throws so that [JobRetryFilter] decides whether and when the job runs again,
 * from the kind of [failure] (ADR 0063, decision 8).
 *
 * JobRunr stores and logs what it is given with its message and causes, so this carries only
 * [safeDetail], a closed code or a class name. The one cause it can have is a message-free
 * [InterruptedException] when the original chain held one, because JobRunr recognises a stopped
 * server or a deleted job by it. It is a do-not-retry [JobRunrException] only to make JobRunr's
 * own retry filters, whose delay has no upper limit, leave it to ours.
 */
open class JobFailureException(
    safeDetail: String,
    failure: Throwable,
) : JobRunrException(
        safeDetail,
        true,
        if (failure.holdsInterruption()) InterruptedException() else null,
    ) {
    /** The kind of the failure this stands for. */
    val kind: IntegrationFailureKind = failure.failureKind

    /** How long the external service asked to be left alone, when it said. */
    @Transient
    val retryAfter: Duration? = (failure as? IntegrationException)?.retryAfter
}

private fun Throwable.holdsInterruption(): Boolean =
    runCatching {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        generateSequence(this) { it.cause }
            .takeWhile { seen.add(it) }
            .any { it is InterruptedException }
    }.getOrDefault(false)
