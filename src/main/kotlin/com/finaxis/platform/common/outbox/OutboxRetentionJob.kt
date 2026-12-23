package com.finaxis.platform.common.outbox

import io.namastack.outbox.OutboxRecordRepository
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Clock

/**
 * Deletes outbox records completed longer ago than the retention (ADR 0063, decision 16).
 * Namastack can delete a record as it completes or never; keeping it for a few days lets an
 * operator see what was dispatched. A `FAILED` record is never deleted: it is work not done.
 */
@Component
class OutboxRetentionJob(
    private val records: OutboxRecordRepository,
    private val properties: OutboxMaintenanceProperties,
    private val clock: Clock,
) {
    /** Deletes in batches until none is left, so no statement holds many rows. */
    @Job(name = "Delete completed outbox records past their retention", retries = 0)
    @Recurring(id = "outbox-retention", cron = $$"""${finaxis.outbox.retention-schedule}""")
    fun run() {
        val before = clock.instant().minus(properties.completedRetention)
        var deleted = 0
        do {
            val batch = records.deleteCompletedRecords(before, BATCH_SIZE)
            deleted += batch
        } while (batch == BATCH_SIZE)
        log.info("Deleted {} completed outbox records.", deleted)
    }

    private companion object {
        private val log = LoggerFactory.getLogger(OutboxRetentionJob::class.java)
        const val BATCH_SIZE = 1000
    }
}
