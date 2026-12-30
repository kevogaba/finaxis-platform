package com.finaxis.platform.accounting

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a surplus appropriation may set money aside for, that another module then declares. */
enum class AppropriationPurpose {
    /** The members' dividend (#559, ADR 0064 S6). */
    DIVIDEND,

    /** The yearly interest on members' deposits (#593, ADR 0068 N6). */
    DEPOSIT_INTEREST,
}

/** What a surplus appropriation set aside for one [AppropriationPurpose]. */
data class AppropriatedFund(
    val appropriationId: UUID,
    val yearEndDate: LocalDate,
    /** The general meeting that resolved it. */
    val agmDate: LocalDate,
    val currencyCode: String,
    /** The reserve that holds the money, which the declaration must draw on. */
    val glAccountId: UUID,
    /** The most the declarations that rest on it may come to. */
    val amount: BigDecimal,
) {
    override fun toString(): String = "AppropriatedFund(appropriationId=$appropriationId)"
}

/**
 * Answers a module that declares a surplus to members about an appropriation, so that it never
 * reads accounting's tables. It asks no permission: the caller authorises its own act.
 */
interface AppropriatedFunds {
    /**
     * What each posted one of [appropriationIds] set aside for [purpose], by appropriation id.
     */
    fun find(
        organisationId: UUID,
        appropriationIds: Set<UUID>,
        purpose: AppropriationPurpose,
    ): Map<UUID, AppropriatedFund>

    /**
     * What one set aside for [purpose], or null, holding the appropriation `FOR SHARE` to the end
     * of the caller's transaction, so it cannot be reversed meanwhile.
     */
    fun lock(
        organisationId: UUID,
        appropriationId: UUID,
        purpose: AppropriationPurpose,
    ): AppropriatedFund?

    /**
     * As [lock], for the act that makes a declaration rest on the appropriation. A reversal that
     * has already begun cannot see the new declaration, so this also makes it start again and look.
     */
    fun claim(
        organisationId: UUID,
        appropriationId: UUID,
        purpose: AppropriationPurpose,
    ): AppropriatedFund?
}

/**
 * What a declaring module answers before an appropriation is reversed (#559, ADR 0064 S6). It is
 * asked under the appropriation's lock.
 */
fun interface AppropriationDependants {
    /** Whether a declaration that is neither given up nor reversed rests on [appropriationId]. */
    fun restOn(
        organisationId: UUID,
        appropriationId: UUID,
    ): Boolean
}
