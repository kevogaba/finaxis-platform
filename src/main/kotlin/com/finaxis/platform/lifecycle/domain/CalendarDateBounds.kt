package com.finaxis.platform.lifecycle.domain

import java.time.LocalDate

/**
 * The years a business-calendar date may fall in. PostgreSQL's `DATE`
 * reaches year 5874897, so a wider year from the API would reach the database and fail with
 * SQLSTATE 22008 (a 500). Every write and every window bound checks [isWithin] first, so the
 * refusal is a named 4xx instead.
 */
object CalendarDateBounds {
    /** The earliest year a calendar date may fall in. */
    const val MIN_YEAR = 1

    /** The latest year a calendar date may fall in. */
    const val MAX_YEAR = 9999

    /** Whether [date] lies in years [MIN_YEAR] to [MAX_YEAR] inclusive. */
    fun isWithin(date: LocalDate): Boolean = date.year in MIN_YEAR..MAX_YEAR
}
