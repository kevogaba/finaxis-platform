package com.finaxis.platform.payments.adapter.inbound.jobrunr

import com.finaxis.platform.payments.application.reconciliation.ReconciliationDaily
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the nightly look at statements and their exceptions (#579),
 * daily by default (`finaxis.payments.reconciliation.schedule`). The job carries no argument.
 */
@Component
class ReconciliationDailyJob(
    private val daily: ReconciliationDaily,
) {
    /** Runs once. */
    @Job(name = "Compare statements with the books", retries = 0)
    @Recurring(
        id = "reconciliation-daily",
        cron = $$"""${finaxis.payments.reconciliation.schedule}""",
    )
    fun run() {
        daily.run()
    }
}
