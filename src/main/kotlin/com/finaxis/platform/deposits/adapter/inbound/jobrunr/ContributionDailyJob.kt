package com.finaxis.platform.deposits.adapter.inbound.jobrunr

import com.finaxis.platform.deposits.application.contribution.ContributionDaily
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the nightly contribution reminder (#598), daily by default
 * (`finaxis.deposits.contributions.schedule`). The job carries no argument.
 */
@Component
class ContributionDailyJob(
    private val daily: ContributionDaily,
) {
    /** Runs once. */
    @Job(name = "Remind members who are behind with their deposits", retries = 0)
    @Recurring(
        id = "bosa-contribution-daily",
        cron = $$"""${finaxis.deposits.contributions.schedule}""",
    )
    fun run() {
        daily.run()
    }
}
