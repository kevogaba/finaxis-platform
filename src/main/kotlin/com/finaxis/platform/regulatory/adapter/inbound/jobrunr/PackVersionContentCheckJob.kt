package com.finaxis.platform.regulatory.adapter.inbound.jobrunr

import com.finaxis.platform.regulatory.application.resolution.ContentSweep
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the daily content check (#510, ADR 0060 Q1), daily at 02:45 UTC
 * by default (`finaxis.regulatory.content-check.schedule`). The zone is pinned to UTC on the
 * annotation (`zoneId`), so the schedule does not follow the JVM's default zone. JobRunr's master
 * never overlaps one run with another, so one check is in flight across every replica. The sweep
 * does the work; this class only names the schedule and decides what a run's result means for
 * JobRunr.
 *
 * A mismatch is a finding (a meter and a log line) and does not fail the job. The job fails only
 * when a version's check itself threw, and then with [PackVersionContentCheckFailedException].
 */
@Component
class PackVersionContentCheckJob(
    private val sweep: ContentSweep,
) {
    /**
     * Runs the check once. No retries: the next run is the retry, and a version whose check threw
     * is counted and logged by the sweep itself.
     */
    @Job(name = "Verify approved regulatory pack versions against their approval", retries = 0)
    @Recurring(
        id = "regulatory-content-check",
        cron = $$"""${finaxis.regulatory.content-check.schedule}""",
        zoneId = "UTC",
    )
    fun run() {
        val result = sweep.run()
        if (result.failed > 0) {
            throw PackVersionContentCheckFailedException(checkNotNull(result.failureClass))
        }
    }
}

/**
 * The run's failure: [detail] is the class name of the first version's check that threw. It has no
 * cause, so no message or stack of a version's failure reaches JobRunr.
 */
class PackVersionContentCheckFailedException(
    detail: String,
) : RuntimeException(detail)
