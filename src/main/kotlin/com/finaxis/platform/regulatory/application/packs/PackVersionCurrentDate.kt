package com.finaxis.platform.regulatory.application.packs

import java.time.LocalDate

/**
 * The date "today" means for a pack version's effective date (the #509 plan, decision I; ADR 0060
 * Q2, the current date of a global pack, narrowed by #512 decision P): the later of the UTC date
 * and the greatest business date of any tenant bound to the pack. A pack with no bound tenant yet
 * reads the UTC date alone.
 */
object PackVersionCurrentDate {
    /**
     * Returns the later of [utcToday] and [greatestBusinessDate], or [utcToday] when no tenant is
     * bound to the pack.
     */
    fun of(
        utcToday: LocalDate,
        greatestBusinessDate: LocalDate?,
    ): LocalDate = maxOf(utcToday, greatestBusinessDate ?: utcToday)
}
