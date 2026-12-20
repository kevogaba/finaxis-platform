package com.finaxis.platform.regulatory.adapter.inbound.jobrunr

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.resolution.ContentSweep
import com.finaxis.platform.regulatory.application.resolution.ContentSweepResult
import org.jobrunr.jobs.annotations.Job
import org.jobrunr.jobs.annotations.Recurring
import org.springframework.scheduling.support.CronExpression
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The daily content check's job: it fails only when a check threw, never on a mismatch (#510). */
class PackVersionContentCheckJobTests {
    @Test
    fun `a run with mismatches completes`() {
        val job =
            PackVersionContentCheckJob(
                ContentSweep {
                    ContentSweepResult(
                        checked = 5,
                        verified = 3,
                        mismatched = listOf(uuidV7(), uuidV7()),
                        failed = 0,
                        failureClass = null,
                    )
                },
            )

        job.run()
    }

    @Test
    fun `a run with a failed check fails with the class name only`() {
        val job =
            PackVersionContentCheckJob(
                ContentSweep {
                    ContentSweepResult(
                        checked = 3,
                        verified = 2,
                        mismatched = emptyList(),
                        failed = 1,
                        failureClass = IllegalStateException::class.java.name,
                    )
                },
            )

        val error = assertFailsWith<PackVersionContentCheckFailedException> { job.run() }

        assertEquals("java.lang.IllegalStateException", error.message)
        assertNull(error.cause)
    }

    @Test
    fun `the job is the daily regulatory-content-check`() {
        val method = PackVersionContentCheckJob::class.java.getMethod("run")

        val recurring = checkNotNull(method.getAnnotation(Recurring::class.java))
        val job = checkNotNull(method.getAnnotation(Job::class.java))

        assertEquals("regulatory-content-check", recurring.id)
        assertEquals("\${finaxis.regulatory.content-check.schedule}", recurring.cron)
        assertEquals("UTC", recurring.zoneId)
        assertEquals(0, job.retries)
    }

    @Test
    fun `the shipped schedule is a valid cron expression`() {
        val yaml = File("src/main/resources/application.yaml").readText()
        val schedule =
            Regex("""FINAXIS_REGULATORY_CONTENT_CHECK_SCHEDULE:([^}]+)}""")
                .find(yaml)
                ?.groupValues
                ?.get(1)

        assertNotNull(schedule, "application.yaml must name the content check's schedule")
        assertTrue(CronExpression.isValidExpression(schedule), "not a cron expression: $schedule")
    }
}
