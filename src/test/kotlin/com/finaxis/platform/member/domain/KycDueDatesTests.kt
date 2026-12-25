package com.finaxis.platform.member.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KycDueDatesTests {
    private val today: LocalDate = LocalDate.parse("2030-01-01")
    private val floor: LocalDate = today.plusDays(90)
    private val member = UUID.fromString("0190a5f0-0000-7000-8000-000000000001")

    @Test
    fun `the next review counts from the date given`() {
        assertEquals(
            LocalDate.parse("2031-02-28"),
            KycDueDates.next(LocalDate.parse("2030-02-28"), 12),
        )
    }

    @Test
    fun `a date at least 90 days away is kept`() {
        val since = floor.minusMonths(12)

        assertEquals(floor, KycDueDates.initial(member, since, 12, today))
    }

    @Test
    fun `an earlier date is pushed past the 90th day and spread over the interval`() {
        val since = floor.minusMonths(12).minusDays(1)
        val dates =
            (1..200).map { KycDueDates.initial(UUID(it.toLong(), 0), since, 12, today) }

        assertTrue(dates.all { !it.isBefore(floor) && it.isBefore(floor.plusMonths(12)) })
        assertTrue(dates.toSet().size > 100)
    }

    @Test
    fun `the spread is never longer than the interval or a year, and is the member's own`() {
        val since = LocalDate.parse("2000-01-01")
        val short = (1..200).map { KycDueDates.initial(UUID(0, it.toLong()), since, 3, today) }
        val long = (1..200).map { KycDueDates.initial(UUID(0, it.toLong()), since, 60, today) }

        assertTrue(short.all { it.isBefore(floor.plusMonths(3)) })
        assertTrue(long.all { it.isBefore(floor.plusMonths(12)) })
        assertEquals(
            KycDueDates.initial(member, since, 12, today),
            KycDueDates.initial(member, since, 12, today),
        )
    }
}
