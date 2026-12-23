package com.finaxis.platform.notifications.adapter.outbound.jobrunr

import com.finaxis.platform.common.id.uuidV7
import org.jobrunr.scheduling.JobRequestScheduler
import org.mockito.Mockito.mock
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class JobRunrWelcomeEmailSchedulerTests {
    @Test
    fun `one activation is one job however often it is asked for`() {
        val jobRequestScheduler = mock(JobRequestScheduler::class.java)
        val scheduler = JobRunrWelcomeEmailScheduler(jobRequestScheduler)
        val membershipId = uuidV7()
        val userId = uuidV7()
        val organisationId = uuidV7()
        val activatedAt = Instant.parse("2026-07-13T10:15:30Z")

        scheduler.schedule(organisationId, membershipId, userId, activatedAt)
        scheduler.schedule(organisationId, membershipId, userId, activatedAt)
        scheduler.schedule(organisationId, membershipId, userId, activatedAt.plusSeconds(1))

        val jobIds =
            org.mockito.Mockito
                .mockingDetails(jobRequestScheduler)
                .invocations
                .filter { it.method.name == "enqueue" && it.arguments.size == 2 }
                .map { it.arguments[0] }
        assertEquals(3, jobIds.size)
        assertEquals(jobIds[0], jobIds[1])
        assertNotEquals(jobIds[1], jobIds[2], "a later activation is welcomed again")
    }
}
