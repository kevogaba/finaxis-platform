package com.finaxis.platform.deposits.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals

/** When a standing instruction is due (#597). */
class StandingInstructionTypesTests {
    @Test
    fun `an instruction of the 31st falls on the last day of a shorter month and returns`() {
        val start = LocalDate.of(2093, 1, 31)
        val due =
            generateSequence(start) { InstructionFrequency.MONTHLY.nextAfter(start, it) }
                .take(5)
                .toList()

        assertEquals(
            listOf("2093-01-31", "2093-02-28", "2093-03-31", "2093-04-30", "2093-05-31"),
            due.map { "$it" },
        )
    }

    @Test
    fun `each frequency goes on from the start, and starts when it has not started`() {
        val start = LocalDate.of(2093, 6, 1)

        assertEquals(
            listOf("2093-06-08", "2093-07-01", "2093-09-01", "2094-06-01"),
            InstructionFrequency.entries.map { "${it.nextAfter(start, start)}" },
        )
        InstructionFrequency.entries.forEach {
            assertEquals(start, it.nextAfter(start, start.minusDays(1)))
        }
    }
}
