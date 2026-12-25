package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberTenantDirectory
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/** How [KycReviewDaily] counts what it did when something fails part way. */
class KycReviewDailyTests {
    private val unreadable = UUID.randomUUID()
    private val dateless = UUID.randomUUID()
    private val working = UUID.randomUUID()

    private val tenants =
        mock<MemberTenantDirectory> {
            on { activeOrganisationIds() } doReturn listOf(unreadable, dateless, working)
        }
    private val businessDates = mock<MemberBusinessDateLookup>()
    private val schedule = mock<KycReviewSchedule>()
    private val reminders = mock<KycReminders>()
    private val meters = SimpleMeterRegistry()

    @Test
    fun `a failure stops one tenant only and keeps the counts of committed batches`() {
        whenever(businessDates.currentBusinessDate(unreadable))
            .thenThrow(IllegalStateException())
        whenever(businessDates.currentBusinessDate(working))
            .thenReturn(LocalDate.of(2045, 1, 16))
        whenever(schedule.openMissing(any(), any()))
            .thenReturn(KYC_OPEN_BATCH)
            .thenThrow(IllegalStateException())
        whenever(reminders.remindReviews(any(), any(), any()))
            .thenReturn(KYC_REMINDER_BATCH)
            .thenThrow(IllegalStateException())

        val run = KycReviewDaily(tenants, businessDates, schedule, reminders, meters).run()

        assertEquals(KycDailyRun(KYC_OPEN_BATCH, KYC_REMINDER_BATCH, 2), run)
        assertEquals(
            KYC_OPEN_BATCH.toDouble(),
            meters.counter(KycReviewDaily.OPENED_METRIC).count(),
        )
        assertEquals(
            KYC_REMINDER_BATCH.toDouble(),
            meters.counter(KycReviewDaily.REMINDED_METRIC).count(),
        )
    }
}
