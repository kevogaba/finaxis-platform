package com.finaxis.platform.shares.adapter.inbound.jobrunr

import com.finaxis.platform.shares.application.buildup.ShareBuildupDaily
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the nightly shares reminder (#560), daily by default
 * (`finaxis.shares.buildup.schedule`). The job carries no argument.
 */
@Component
class ShareBuildupDailyJob(
    private val daily: ShareBuildupDaily,
) {
    /** Runs once. */
    @Job(name = "Remind members who are behind with their shares", retries = 0)
    @Recurring(id = "share-buildup-daily", cron = $$"""${finaxis.shares.buildup.schedule}""")
    fun run() {
        daily.run()
    }
}
