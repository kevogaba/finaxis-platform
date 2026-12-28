package com.finaxis.platform.deposits.adapter.inbound.jobrunr

import com.finaxis.platform.deposits.application.unclaimed.DormancyDaily
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the nightly look for unused savings (#599), daily by default
 * (`finaxis.deposits.dormancy.schedule`). The job carries no argument.
 */
@Component
class DormancyDailyJob(
    private val daily: DormancyDaily,
) {
    /** Runs once. */
    @Job(name = "Find savings accounts nobody uses", retries = 0)
    @Recurring(
        id = "deposit-dormancy-daily",
        cron = $$"""${finaxis.deposits.dormancy.schedule}""",
    )
    fun run() {
        daily.run()
    }
}
