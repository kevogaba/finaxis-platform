package com.finaxis.platform.regulatory.application.packs

import java.time.LocalDate

/**
 * The business dates of a market's tenants, read by the pack-version lifecycle to decide "today"
 * (#509 decision I, ADR 0060 Q2). Unlocked: a reading of the dates as they stand.
 */
interface MarketBusinessDates {
    /**
     * The greatest current business date of any tenant whose country is [marketCode], or null when
     * the market has no tenant.
     */
    fun greatestBusinessDateIn(marketCode: String): LocalDate?
}
