package com.finaxis.platform.lifecycle

import java.time.LocalDate
import java.util.UUID

/**
 * A tenant's business days (#507, ADR 0060): not a weekend day, not an ACTIVE public holiday of the
 * tenant's market, not an APPROVED closure of the tenant, nor of the branch when one is given.
 *
 * Dates are calendar dates; nothing here reads a clock or converts a zone, and the business date is
 * not moved by it. The answers are for application code (the due dates and value dates later
 * epics compute). No web adapter may depend on this port, and it makes no permission check: the
 * caller is the application, not a person.
 *
 * Every method refuses a date outside years 1 to 9999 with [IllegalArgumentException]. The forward
 * and backward searches also refuse with it when their 370-day window would leave years 1 to 9999,
 * which is a date within 370 days of either end of that range. These are programming errors that no
 * request can reach.
 */
interface BusinessCalendar {
    /** Whether [date] is a business day for the tenant [organisationId] and branch [branchId]. */
    fun isBusinessDay(
        organisationId: UUID,
        branchId: UUID?,
        date: LocalDate,
    ): Boolean

    /**
     * The first business day strictly after [date]. Refused with
     * [com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarErrors.NO_BUSINESS_DAY]
     * (409) when no business day lies within 370 days after it.
     */
    fun nextBusinessDay(
        organisationId: UUID,
        branchId: UUID?,
        date: LocalDate,
    ): LocalDate

    /**
     * The last business day strictly before [date]. Refused with the same 409 as [nextBusinessDay]
     * when no business day lies within 370 days before it.
     */
    fun previousBusinessDay(
        organisationId: UUID,
        branchId: UUID?,
        date: LocalDate,
    ): LocalDate
}
