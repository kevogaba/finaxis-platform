package com.finaxis.platform.lifecycle.adapter.inbound.jobrunr

import com.finaxis.platform.accounting.AccountingProofSweep
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.stereotype.Component

/**
 * The recurring JobRunr trigger of accounting's proof sweep (#362): the ledger's detective
 * controls, on a schedule. JobRunr's master server alone schedules a recurring job, and it never
 * creates a new instance while one is still scheduled, enqueued or processing, so one sweep is in
 * flight across every replica. Lifecycle hosts the trigger because accounting may not use JobRunr
 * (`AccountingBoundaryRuleTests`); accounting's own service does the work and this class only
 * names the schedule.
 */
@Component
class AccountingProofSweepJob(
    private val sweep: AccountingProofSweep,
) {
    /**
     * Runs the sweep once. Not transactional: each control account is its own `REPEATABLE READ`
     * transaction inside it. No retries: the next run is the retry, and a failed account is
     * counted and logged by the sweep itself.
     */
    @Job(name = "Prove control accounts and the daily-balance projection", retries = 0)
    @Recurring(
        id = "accounting-proof-sweep",
        cron = $$"""${finaxis.accounting.proof-sweep.schedule}""",
    )
    fun run() {
        sweep.run()
    }
}
