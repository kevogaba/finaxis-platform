package com.finaxis.platform.payments.adapter.inbound.jobrunr

import com.finaxis.platform.payments.application.suspense.SuspenseDaily
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the nightly escalation of unidentified money (#577), daily by
 * default (`finaxis.payments.suspense.schedule`). The job carries no argument.
 */
@Component
class SuspenseDailyJob(
    private val daily: SuspenseDaily,
) {
    /** Runs once. */
    @Job(name = "Mark unidentified money that waited too long", retries = 0)
    @Recurring(id = "suspense-daily", cron = $$"""${finaxis.payments.suspense.schedule}""")
    fun run() {
        daily.run()
    }
}
