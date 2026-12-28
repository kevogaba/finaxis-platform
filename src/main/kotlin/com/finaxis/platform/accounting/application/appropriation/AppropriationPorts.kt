package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.domain.AppropriationLine
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.accounting.domain.SurplusSource
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A new appropriation in `DRAFT`, before the database names it (#524). */
data class NewAppropriation(
    val organisationId: UUID,
    val yearEndDate: LocalDate,
    val fiscalYearId: UUID?,
    val agmDate: LocalDate,
    val postingDate: LocalDate,
    val surplusSource: SurplusSource,
    val netSurplus: BigDecimal,
    val functionalCurrencyCode: String,
    val narrative: String?,
    val createdBy: UUID,
    val lines: List<AppropriationLine>,
)

/**
 * Persistence of surplus appropriations (#524). Every method is tenant-scoped by parameter. [lock]
 * is `FOR UPDATE`: the lock every act takes before it reads the status it decides on.
 *
 * Eight functions, at the ceiling Detekt allows for an interface.
 */
interface SurplusAppropriationStore {
    /** Inserts a draft with its lines. */
    fun create(appropriation: NewAppropriation): SurplusAppropriation

    /** The appropriation with its lines in [organisationId], or null. */
    fun find(
        organisationId: UUID,
        appropriationId: UUID,
    ): SurplusAppropriation?

    /** The appropriation under a `FOR UPDATE` lock of its header, or null. */
    fun lock(
        organisationId: UUID,
        appropriationId: UUID,
    ): SurplusAppropriation?

    /** A page of headers, newest first; their lines are not read and are empty. */
    fun list(
        organisationId: UUID,
        status: AppropriationStatus?,
        offset: Long,
        limit: Int,
    ): List<SurplusAppropriation>

    /** How many appropriations of the tenant have [status], or all when null. */
    fun count(
        organisationId: UUID,
        status: AppropriationStatus?,
    ): Long

    /**
     * Writes the header, as a compare-and-set on the row version; false when it lost. A second
     * `POSTED` row for the year is refused by the unique index.
     */
    fun update(
        appropriation: SurplusAppropriation,
        actorId: UUID,
    ): Boolean

    /** Replaces the lines of a draft. */
    fun replaceLines(
        organisationId: UUID,
        appropriationId: UUID,
        lines: List<AppropriationLine>,
        actorId: UUID,
    )

    /** The year ends from [from] to [to], both included, that have a `POSTED` appropriation. */
    fun postedYearEnds(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): List<LocalDate>
}

/** What the year-end close moved to retained earnings for a year (R2). */
fun interface ClosedYearSurplus {
    /**
     * The sum, credit positive, of the retained-earnings lines of the `CLOSING` journals dated
     * [yearEnd], over every branch, over every close and re-close of the year. Zero when the
     * journals move nothing to retained earnings; null when there is no `CLOSING` journal, because
     * the year was not closed here or had no income or expense to clear.
     */
    fun of(
        organisationId: UUID,
        yearEnd: LocalDate,
    ): BigDecimal?
}

/** The statutory minimum a pack version sets, and the version that set it. */
data class ReserveMinimum(
    val percent: BigDecimal,
    val packVersionId: UUID,
)

/**
 * What an appropriation is measured against before it is posted, as things stand now. A null
 * figure cannot be given yet.
 */
data class AppropriationLimits(
    val minimumPercent: BigDecimal?,
    val minimumReserve: BigDecimal?,
    val retainedEarnings: BigDecimal?,
)

/** The statutory minimum transfer to the reserve (R4). */
fun interface ReserveMinimumPolicy {
    /**
     * The minimum the tenant's bound pack sets on [date]. Every refusal of the policy propagates,
     * a missing binding and a missing value included: a legal value is never assumed.
     */
    fun on(
        organisationId: UUID,
        date: LocalDate,
    ): ReserveMinimum
}
