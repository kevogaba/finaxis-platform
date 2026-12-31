package com.finaxis.platform.lending.application.message

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.member.MemberTenantDirectory
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/** How [LoanReminderDaily] walks the tenants and what it counts when one fails part way. */
class LoanReminderDailyTests {
    private val dateless = UUID.randomUUID()
    private val failing = UUID.randomUUID()
    private val working = UUID.randomUUID()
    private val today = LocalDate.of(2045, 1, 16)
    private val directory =
        mock<MemberTenantDirectory> {
            on { activeOrganisationIds() } doReturn listOf(dateless, failing, working)
        }
    private val tenants = mock<LendingTenantLookup>()
    private val reminders = mock<LoanReminders>()
    private val meters = SimpleMeterRegistry()

    @Test
    fun `a failure stops one tenant only and keeps the counts of committed batches`() {
        val next = UUID.randomUUID()
        listOf(failing, working).forEach {
            whenever(tenants.currentBusinessDate(it)).thenReturn(today)
        }
        batch(failing, LoanReminderKind.DUE_SOON, null, LoanReminderBatch(3, next))
        whenever(reminders.remind(failing, LoanReminderKind.DUE_SOON, today, next))
            .thenThrow(IllegalStateException())
        batch(working, LoanReminderKind.DUE_SOON, null, LoanReminderBatch(1, next))
        batch(working, LoanReminderKind.DUE_SOON, next, LoanReminderBatch(2, null))
        batch(working, LoanReminderKind.IN_ARREARS, null, LoanReminderBatch(4, null))

        val run = LoanReminderDaily(directory, tenants, reminders, meters).run()

        assertEquals(LoanReminderRun(reminded = 10, failedTenants = 1), run)
        assertEquals(10.0, meters.counter(LoanReminderDaily.REMINDED_METRIC).count())
        assertEquals(1.0, meters.counter(LoanReminderDaily.FAILED_METRIC).count())
    }

    private fun batch(
        tenant: UUID,
        kind: LoanReminderKind,
        after: UUID?,
        answer: LoanReminderBatch,
    ) {
        whenever(reminders.remind(tenant, kind, today, after)).thenReturn(answer)
    }
}
