package com.finaxis.platform.deposits.application.contribution

import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.member.MemberTenantDirectory
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/** How [ContributionDaily] walks the tenants and what it counts when one fails part way. */
class ContributionDailyTests {
    private val unreadable = UUID.randomUUID()
    private val dateless = UUID.randomUUID()
    private val failing = UUID.randomUUID()
    private val working = UUID.randomUUID()
    private val today = LocalDate.of(2045, 1, 16)

    private val directory =
        mock<MemberTenantDirectory> {
            on { activeOrganisationIds() } doReturn listOf(unreadable, dateless, failing, working)
        }
    private val tenants = mock<DepositTenantLookup>()
    private val reminders = mock<ContributionReminders>()
    private val meters = SimpleMeterRegistry()

    @Test
    fun `a failure stops one tenant only and keeps the counts of committed batches`() {
        val next = UUID.randomUUID()
        whenever(tenants.currentBusinessDate(unreadable)).thenThrow(IllegalStateException())
        listOf(failing, working).forEach {
            whenever(tenants.currentBusinessDate(it)).thenReturn(today)
        }
        whenever(
            reminders.remind(failing, today, null),
        ).thenReturn(ContributionReminderBatch(3, next))
        whenever(reminders.remind(failing, today, next)).thenThrow(IllegalStateException())
        whenever(
            reminders.remind(working, today, null),
        ).thenReturn(ContributionReminderBatch(0, next))
        whenever(
            reminders.remind(working, today, next),
        ).thenReturn(ContributionReminderBatch(2, null))

        val run = ContributionDaily(directory, tenants, reminders, meters).run()

        assertEquals(ContributionRun(reminded = 5, failedTenants = 2), run)
        assertEquals(5.0, meters.counter(ContributionDaily.REMINDED_METRIC).count())
        assertEquals(2.0, meters.counter(ContributionDaily.FAILED_METRIC).count())
    }
}
