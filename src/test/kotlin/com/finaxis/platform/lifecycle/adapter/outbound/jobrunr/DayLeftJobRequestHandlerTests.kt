package com.finaxis.platform.lifecycle.adapter.outbound.jobrunr

import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.JobFailureException
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The job runs the one task it names, and a failure leaves without its message (#592). */
class DayLeftJobRequestHandlerTests {
    private val done = mutableListOf<Pair<UUID, LocalDate>>()
    private val handler =
        DayLeftJobRequestHandler(
            listOf(
                task("count-the-day") { organisation, date -> done += organisation to date },
                task("break-the-day") { _, _ -> error("M-0001 holds 777.77") },
            ),
        )

    @Test
    fun `the named task alone gets the day`() {
        val organisation = uuidV7()

        handler.run(DayLeftJobRequest("count-the-day", organisation, DAY))

        assertEquals(listOf(organisation to DAY), done)
    }

    @Test
    fun `a failure is passed on by its class only`() {
        val failure =
            assertFailsWith<JobFailureException> {
                handler.run(DayLeftJobRequest("break-the-day", uuidV7(), DAY))
            }

        assertEquals(IllegalStateException::class.java.name, failure.message)
        assertNull(failure.cause)
    }

    private fun task(
        named: String,
        work: (UUID, LocalDate) -> Unit,
    ) = object : DayLeftTask {
        override val name = named

        override fun dayLeft(
            organisationId: UUID,
            businessDate: LocalDate,
        ) = work(organisationId, businessDate)
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2027, 2, 28)
    }
}
