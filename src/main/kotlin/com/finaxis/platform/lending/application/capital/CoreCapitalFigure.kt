package com.finaxis.platform.lending.application.capital

import com.finaxis.platform.jooq.tables.references.CORE_CAPITAL_FIGURE
import com.finaxis.platform.lending.application.DecidedRecord
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a proposer states: the core capital on a date, and where the figure comes from. */
data class CoreCapitalTerms(
    val asOf: LocalDate,
    val amount: BigDecimal,
    val sourceNote: String,
)

/** The core capital of a tenant on a date (`core_capital_figure`). */
data class CoreCapitalFigure(
    override val id: UUID,
    override val organisationId: UUID,
    val terms: CoreCapitalTerms,
    val currencyCode: String,
    override val decision: Decision,
    val rowVersion: Long,
) : DecidedRecord {
    override val resourceType = "CORE_CAPITAL_FIGURE"

    override fun auditFacts(): Map<String, Any> = mapOf("asOf" to terms.asOf.toString())
}

/** `core_capital_figure` (`V138`), always within one tenant. */
interface CoreCapitalStore {
    /** Inserts a `PENDING` figure; a second one that waits fails with a duplicate key. */
    fun insert(
        organisationId: UUID,
        terms: CoreCapitalTerms,
        proposedBy: UUID,
    ): CoreCapitalFigure

    /** One figure of any status, locked `FOR UPDATE` when asked. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): CoreCapitalFigure?

    /** The approved figure of exactly [asOf], locked `FOR UPDATE`. */
    fun lockApproved(
        organisationId: UUID,
        asOf: LocalDate,
    ): CoreCapitalFigure?

    /** The approved figure with the latest date that is not after [on]. */
    fun latest(
        organisationId: UUID,
        on: LocalDate,
    ): CoreCapitalFigure?

    /** Moves a `PENDING` figure to [to]; false when it was not pending. */
    fun decide(
        figure: CoreCapitalFigure,
        to: DecisionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /** Marks an approved figure as replaced; false when it was not approved. */
    fun supersede(
        figure: CoreCapitalFigure,
        actorId: UUID,
    ): Boolean

    /** A page of figures, the latest date first, of [status] when one is named. */
    fun list(
        organisationId: UUID,
        status: DecisionStatus?,
        page: Int,
        size: Int,
    ): LendingPage<CoreCapitalFigure>
}
