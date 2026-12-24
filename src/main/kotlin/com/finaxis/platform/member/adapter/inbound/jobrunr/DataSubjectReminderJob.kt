package com.finaxis.platform.member.adapter.inbound.jobrunr

import com.finaxis.platform.member.application.privacy.DataSubjectReminder
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the reminder of late data-subject requests (#542), daily by
 * default (`finaxis.member.data-subject-reminder.schedule`). The job carries no argument.
 */
@Component
class DataSubjectReminderJob(
    private val reminder: DataSubjectReminder,
) {
    /** Reminds once. */
    @Job(name = "Remind of overdue data-subject requests", retries = 0)
    @Recurring(
        id = "data-subject-reminder",
        cron = $$"""${finaxis.member.data-subject-reminder.schedule}""",
    )
    fun run() {
        reminder.remind()
    }
}
