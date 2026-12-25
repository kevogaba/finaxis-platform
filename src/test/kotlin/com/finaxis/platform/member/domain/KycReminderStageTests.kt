package com.finaxis.platform.member.domain

import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The spans of the KYC reminders (#546). */
class KycReminderStageTests {
    private val today = LocalDate.of(2045, 1, 16)

    @Test
    fun `each day has at most one stage, and the spans leave no day out`() {
        fun stageIn(days: Long) = KycReminderStage.of(today.plusDays(days), today)

        assertNull(stageIn(31))
        assertEquals(KycReminderStage.DUE_30, stageIn(30))
        assertEquals(KycReminderStage.DUE_30, stageIn(8))
        assertEquals(KycReminderStage.DUE_7, stageIn(7))
        assertEquals(KycReminderStage.DUE_7, stageIn(0))
        assertEquals(KycReminderStage.EXPIRED, stageIn(-1))
        assertEquals(KycReminderStage.EXPIRED, stageIn(-400))
    }

    @Test
    fun `a stage says what is sent and only once for a record`() {
        val record = uuidV7()

        assertEquals("member.kyc.due", KycReminderStage.DUE_30.eventCode)
        assertEquals("member.kyc.due", KycReminderStage.DUE_7.eventCode)
        assertEquals("member.kyc.expired", KycReminderStage.EXPIRED.eventCode)
        assertEquals("kyc:$record:DUE_7", KycReminderStage.DUE_7.dedupeKey(record))
    }
}
