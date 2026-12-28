package com.finaxis.platform.accounting

import java.time.LocalDate
import java.util.UUID

/** A fiscal year as another module needs it. */
data class FiscalYearState(
    val fiscalYearId: UUID,
    val startDate: LocalDate,
    val endDate: LocalDate,
    /** Whether nothing more can be posted into it: every day is in a closed period. */
    val closed: Boolean,
)

/**
 * Answers a module whose work belongs to a fiscal year, such as the yearly interest on deposits
 * (#593, ADR 0068 N6). It asks no permission: the caller authorises its own act.
 */
fun interface FiscalYears {
    /**
     * The year [fiscalYearId], or null, holding its last period to the end of the caller's
     * transaction, so the year does not close meanwhile. A close that has already begun cannot see
     * what the caller writes, so this also makes it start again and ask its
     * [PeriodCloseCheck]s once more.
     */
    fun claim(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalYearState?
}
