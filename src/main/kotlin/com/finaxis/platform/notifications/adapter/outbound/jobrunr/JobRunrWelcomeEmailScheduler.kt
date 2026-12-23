package com.finaxis.platform.notifications.adapter.outbound.jobrunr

import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.notifications.WelcomeEmails
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/** Queues each welcome email as one JobRunr job, whose id names the activation it is for. */
@Component
class JobRunrWelcomeEmailScheduler(
    private val jobRequestScheduler: JobRequestScheduler,
) : WelcomeEmails {
    override fun schedule(
        organisationId: UUID,
        membershipId: UUID,
        userId: UUID,
        activatedAt: Instant,
    ) {
        jobRequestScheduler.enqueue(
            deterministicJobId("$membershipId:ACTIVATE:$activatedAt"),
            SendWelcomeEmailJobRequest(
                membershipId = membershipId,
                userId = userId,
                organisationId = organisationId,
            ),
        )
    }
}
