package com.finaxis.platform.common.datakeys.adapter.inbound.jobrunr

import com.finaxis.platform.common.datakeys.TenantDataKeyMaintenance
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of the tenant data key maintenance (#505, ADR 0060 decision I),
 * hourly by default (`finaxis.security.data-keys.maintenance.schedule`). JobRunr's master never
 * overlaps one run with another, and each step is idempotent, so a missed or repeated run only
 * delays work. The application service does the work; this class only names the schedule.
 *
 * A run in which any tenant failed still completes for the other tenants, and then the job fails
 * with [TenantDataKeyMaintenanceFailedException]. That message is the first failure's class name
 * and nothing else, so the run shows as failed without any message text reaching JobRunr.
 */
@Component
class TenantDataKeyMaintenanceJob(
    private val maintenance: TenantDataKeyMaintenance,
) {
    /** Runs the maintenance once. Not transactional: each key operation is its own transaction. */
    @Job(name = "Create missing tenant data keys and resume re-keys", retries = 0)
    @Recurring(
        id = "tenant-data-key-maintenance",
        cron = $$"""${finaxis.security.data-keys.maintenance.schedule}""",
    )
    fun run() {
        val result = maintenance.run()
        if (result.failed > 0) {
            throw TenantDataKeyMaintenanceFailedException(
                checkNotNull(result.failureClass),
            )
        }
    }
}

/**
 * The maintenance run's failure: [detail] is the class name of the first tenant's failure. It has
 * no cause, so no message or stack of a tenant's failure reaches JobRunr.
 */
class TenantDataKeyMaintenanceFailedException(
    detail: String,
) : RuntimeException(detail)
