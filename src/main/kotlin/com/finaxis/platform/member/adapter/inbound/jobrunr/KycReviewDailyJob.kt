package com.finaxis.platform.member.adapter.inbound.jobrunr

import com.finaxis.platform.member.application.kyc.KycReviewDaily
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the daily KYC work (#546), daily by default
 * (`finaxis.member.kyc-review.schedule`). The job carries no argument.
 */
@Component
class KycReviewDailyJob(
    private val daily: KycReviewDaily,
) {
    /** Runs once. */
    @Job(name = "Open KYC reviews and remind members", retries = 0)
    @Recurring(id = "kyc-review-daily", cron = $$"""${finaxis.member.kyc-review.schedule}""")
    fun run() {
        daily.run()
    }
}
