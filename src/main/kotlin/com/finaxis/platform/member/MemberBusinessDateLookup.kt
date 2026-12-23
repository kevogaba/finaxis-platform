package com.finaxis.platform.member

import java.time.LocalDate
import java.util.UUID

/** The tenant's business date, implemented where the business date lives. */
fun interface MemberBusinessDateLookup {
    /** The current business date of [organisationId], or null when it has none. */
    fun currentBusinessDate(organisationId: UUID): LocalDate?
}
