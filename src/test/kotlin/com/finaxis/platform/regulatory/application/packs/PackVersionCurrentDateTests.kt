package com.finaxis.platform.regulatory.application.packs

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class PackVersionCurrentDateTests {
    private val utcToday = LocalDate.of(2041, 6, 15)

    @Test
    fun `no business date in the market means the UTC date`() {
        assertEquals(utcToday, PackVersionCurrentDate.of(utcToday, null))
    }

    @Test
    fun `a business date earlier than the UTC date is ignored`() {
        assertEquals(utcToday, PackVersionCurrentDate.of(utcToday, utcToday.minusDays(3)))
    }

    @Test
    fun `a later business date is the current date`() {
        assertEquals(
            utcToday.plusDays(4),
            PackVersionCurrentDate.of(utcToday, utcToday.plusDays(4)),
        )
    }
}
