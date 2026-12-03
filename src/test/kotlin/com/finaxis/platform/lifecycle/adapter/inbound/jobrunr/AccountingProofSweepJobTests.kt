package com.finaxis.platform.lifecycle.adapter.inbound.jobrunr

import com.finaxis.platform.accounting.AccountingProofSweep
import com.finaxis.platform.accounting.ProofSweepRun
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.junit.jupiter.api.Test
import org.springframework.scheduling.support.CronExpression
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The recurring trigger of accounting's proof sweep (#362): it names a schedule and delegates, and
 * the schedule it names is one the application ships and can parse.
 */
class AccountingProofSweepJobTests {
    @Test
    fun `a run delegates to the sweep once`() {
        var runs = 0
        val job =
            AccountingProofSweepJob(
                AccountingProofSweep {
                    runs++
                    ProofSweepRun.NONE
                },
            )

        job.run()

        assertEquals(1, runs)
    }

    @Test
    fun `it is a recurring job with one stable id, no retries, and a configured schedule`() {
        val method = AccountingProofSweepJob::class.java.getMethod("run")

        val recurring = assertNotNull(method.getAnnotation(Recurring::class.java))
        assertEquals("accounting-proof-sweep", recurring.id)
        assertEquals("\${finaxis.accounting.proof-sweep.schedule}", recurring.cron)
        // The next run is the retry, as for the other scheduled jobs: a re-run of a failed one
        // would only repeat its evidence rows.
        assertEquals(0, assertNotNull(method.getAnnotation(Job::class.java)).retries)
    }

    @Test
    fun `the shipped schedule is a valid cron expression`() {
        val yaml = File("src/main/resources/application.yaml").readText()
        val schedule =
            Regex("""FINAXIS_ACCOUNTING_PROOF_SWEEP_SCHEDULE:([^}]+)}""")
                .find(yaml)
                ?.groupValues
                ?.get(1)

        assertNotNull(schedule, "application.yaml must name the sweep's schedule")
        assertTrue(CronExpression.isValidExpression(schedule), "not a cron expression: $schedule")
    }
}
