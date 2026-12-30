package com.finaxis.platform.accounting

import java.time.LocalDate
import java.util.UUID

/**
 * A product module's own reason why a fiscal period may not close yet (#592, ADR 0068 N5): work
 * that must still post into it, such as the interest of its last day. Accounting asks every
 * implementation while it holds the period's exclusive lock, so nothing the module posts can land
 * in the period meanwhile.
 *
 * An implementation reads the current state on the transaction it is asked in, takes no lock, and
 * answers null for a tenant that does not use the module.
 */
fun interface PeriodCloseCheck {
    /**
     * What is left to post into the period from [startDate] to [endDate], in words a person can
     * act on and without an amount or a name, or null.
     */
    fun outstanding(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
    ): String?
}
