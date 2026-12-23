package com.finaxis.platform.accounting.application

import java.time.LocalDate
import java.time.MonthDay
import java.util.UUID

/** The statutory start of a tenant's fiscal year, day and month, or null when none is set. */
fun interface StatutoryFiscalYear {
    /** The start in force for [organisationId] on [date]; null when any layout is allowed. */
    fun startFor(
        organisationId: UUID,
        date: LocalDate,
    ): MonthDay?
}
