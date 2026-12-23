package com.finaxis.platform.member

import java.time.LocalDate
import java.util.UUID

/** The tenant's business date, implemented where the business date lives. */
interface MemberBusinessDateLookup {
    /** The current business date of [organisationId], or null when it has none. */
    fun currentBusinessDate(organisationId: UUID): LocalDate?

    /**
     * The same date, holding it `FOR SHARE` until the caller's transaction ends, so a decision
     * taken on it cannot be passed by an advance. Requires a transaction; null when there is none.
     */
    fun lockCurrentBusinessDate(organisationId: UUID): LocalDate?
}
