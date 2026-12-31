package com.finaxis.platform.lending.adapter.inbound.jobrunr

import com.finaxis.platform.lending.application.message.LoanReminderDaily
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the nightly messages about loans (#617), daily by default
 * (`finaxis.lending.reminders.schedule`). The job carries no argument.
 */
@Component
class LoanReminderDailyJob(
    private val daily: LoanReminderDaily,
) {
    /** Runs once. */
    @Job(name = "Remind members of their loans", retries = 0)
    @Recurring(
        id = "loan-reminder-daily",
        cron = $$"""${finaxis.lending.reminders.schedule}""",
    )
    fun run() {
        daily.run()
    }
}
