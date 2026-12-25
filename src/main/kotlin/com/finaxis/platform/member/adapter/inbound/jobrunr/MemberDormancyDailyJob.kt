package com.finaxis.platform.member.adapter.inbound.jobrunr

import com.finaxis.platform.member.application.dormancy.MemberDormancyDaily
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of dormancy (#547), daily by default
 * (`finaxis.member.dormancy.schedule`). The job carries no argument.
 */
@Component
class MemberDormancyDailyJob(
    private val daily: MemberDormancyDaily,
) {
    /** Runs once. */
    @Job(name = "Make quiet members dormant", retries = 0)
    @Recurring(id = "member-dormancy-daily", cron = $$"""${finaxis.member.dormancy.schedule}""")
    fun run() {
        daily.run()
    }
}
