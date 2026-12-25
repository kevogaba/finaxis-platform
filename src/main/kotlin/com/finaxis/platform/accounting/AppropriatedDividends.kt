package com.finaxis.platform.accounting

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a surplus appropriation set aside for the members' dividend (#559, ADR 0064 S6). */
data class AppropriatedDividend(
    val appropriationId: UUID,
    val yearEndDate: LocalDate,
    /** The general meeting that resolved it. */
    val agmDate: LocalDate,
    val currencyCode: String,
    /** The reserve that holds the money, which the dividend must draw on. */
    val glAccountId: UUID,
    /** The most the dividend may come to. */
    val amount: BigDecimal,
) {
    override fun toString(): String = "AppropriatedDividend(appropriationId=$appropriationId)"
}

/**
 * Answers a dividend module about a surplus appropriation, so that it never reads accounting's
 * tables. It asks no permission: the caller authorises its own act.
 */
interface AppropriatedDividends {
    /**
     * The dividend of each of [appropriationIds] that is posted and has one, by appropriation id.
     */
    fun find(
        organisationId: UUID,
        appropriationIds: Set<UUID>,
    ): Map<UUID, AppropriatedDividend>

    /**
     * The dividend of one, or null, holding the appropriation `FOR SHARE` to the end of the
     * caller's transaction, so it cannot be reversed meanwhile.
     */
    fun lock(
        organisationId: UUID,
        appropriationId: UUID,
    ): AppropriatedDividend?

    /**
     * As [lock], for the act that makes a dividend rest on the appropriation. A reversal that has
     * already begun cannot see the new dividend, so this also makes it start again and look.
     */
    fun claim(
        organisationId: UUID,
        appropriationId: UUID,
    ): AppropriatedDividend?
}

/**
 * What a dividend module answers before an appropriation is reversed (#559, ADR 0064 S6). It is
 * asked under the appropriation's lock.
 */
fun interface AppropriationDependants {
    /** Whether a dividend that is neither cancelled nor reversed rests on [appropriationId]. */
    fun restOn(
        organisationId: UUID,
        appropriationId: UUID,
    ): Boolean
}
