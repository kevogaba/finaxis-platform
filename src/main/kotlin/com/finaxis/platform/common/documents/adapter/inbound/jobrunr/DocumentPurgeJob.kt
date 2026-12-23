package com.finaxis.platform.common.documents.adapter.inbound.jobrunr

import com.finaxis.platform.common.documents.DocumentPurge
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the document purge (#535), hourly by default
 * (`finaxis.documents.purge.schedule`). A run in which any row failed still purges the others, and
 * then fails with [DocumentPurgeFailedException], whose message is the first failure's class name.
 */
@Component
class DocumentPurgeJob(
    private val purge: DocumentPurge,
) {
    /** Runs the purge once. Each row is its own transaction. */
    @Job(name = "Delete purged and abandoned documents", retries = 0)
    @Recurring(id = "document-purge", cron = $$"""${finaxis.documents.purge.schedule}""")
    fun run() {
        val result = purge.run()
        if (result.failed > 0) {
            throw DocumentPurgeFailedException(checkNotNull(result.failureClass))
        }
    }
}

/** The purge run's failure: [detail] is a class name only, with no cause. */
class DocumentPurgeFailedException(
    detail: String,
) : RuntimeException(detail)
