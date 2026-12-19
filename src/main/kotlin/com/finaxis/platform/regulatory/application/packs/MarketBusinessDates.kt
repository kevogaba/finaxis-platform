package com.finaxis.platform.regulatory.application.packs

import java.time.LocalDate
import java.util.UUID

/**
 * The business dates that decide "today" for a pack's effective dates (#509 decision I, ADR 0060
 * Q2), narrowed by #512 decision P from "the tenants of the market" to "the tenants bound to the
 * pack". Unlocked: a reading of the dates as they stand.
 */
interface MarketBusinessDates {
    /**
     * The greatest current business date of any tenant bound to [packId] by an `ACTIVE` or `ENDED`
     * binding, whatever its window, or null when no tenant is. A `PENDING_APPROVAL` binding does
     * not count, and an ended one does, so a tenant that has left the pack can only make "today"
     * later, which refuses more and never rewrites a past date.
     */
    fun greatestBusinessDateOfBound(packId: UUID): LocalDate?
}
