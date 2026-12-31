package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.CoreCapitalFigureRecord
import com.finaxis.platform.jooq.tables.references.CORE_CAPITAL_FIGURE
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.capital.CoreCapitalFigure
import com.finaxis.platform.lending.application.capital.CoreCapitalStore
import com.finaxis.platform.lending.application.capital.CoreCapitalTerms
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `core_capital_figure` (`V138`), always within one tenant. */
@Component
class JooqCoreCapitalStore(
    private val dsl: DSLContext,
) : CoreCapitalStore {
    override fun insert(
        organisationId: UUID,
        terms: CoreCapitalTerms,
        proposedBy: UUID,
    ): CoreCapitalFigure {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(CORE_CAPITAL_FIGURE)
            .set(CORE_CAPITAL_FIGURE.ORGANISATION_ID, organisationId)
            .set(CORE_CAPITAL_FIGURE.AS_OF, terms.asOf)
            .set(CORE_CAPITAL_FIGURE.AMOUNT, terms.amount)
            .set(CORE_CAPITAL_FIGURE.SOURCE_NOTE, terms.sourceNote)
            .set(CORE_CAPITAL_FIGURE.STATUS, DecisionStatus.PENDING.name)
            .set(CORE_CAPITAL_FIGURE.PROPOSED_BY, proposedBy)
            .set(CORE_CAPITAL_FIGURE.PROPOSED_AT, now)
            .set(CORE_CAPITAL_FIGURE.CREATED_AT, now)
            .set(CORE_CAPITAL_FIGURE.CREATED_BY, proposedBy)
            .set(CORE_CAPITAL_FIGURE.UPDATED_AT, now)
            .set(CORE_CAPITAL_FIGURE.UPDATED_BY, proposedBy)
            .returning()
            .fetchSingle()
            .let(::one)
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): CoreCapitalFigure? {
        val select =
            dsl
                .selectFrom(CORE_CAPITAL_FIGURE)
                .where(CORE_CAPITAL_FIGURE.ORGANISATION_ID.eq(organisationId))
                .and(CORE_CAPITAL_FIGURE.ID.eq(id))
        return (if (forUpdate) select.forUpdate() else select).fetchOne()?.let(::one)
    }

    override fun lockApproved(
        organisationId: UUID,
        asOf: LocalDate,
    ): CoreCapitalFigure? =
        dsl
            .selectFrom(CORE_CAPITAL_FIGURE)
            .where(CORE_CAPITAL_FIGURE.ORGANISATION_ID.eq(organisationId))
            .and(CORE_CAPITAL_FIGURE.AS_OF.eq(asOf))
            .and(CORE_CAPITAL_FIGURE.STATUS.eq(DecisionStatus.APPROVED.name))
            .forUpdate()
            .fetchOne()
            ?.let(::one)

    override fun latest(
        organisationId: UUID,
        on: LocalDate,
    ): CoreCapitalFigure? =
        dsl
            .selectFrom(CORE_CAPITAL_FIGURE)
            .where(CORE_CAPITAL_FIGURE.ORGANISATION_ID.eq(organisationId))
            .and(CORE_CAPITAL_FIGURE.AS_OF.le(on))
            .and(CORE_CAPITAL_FIGURE.STATUS.eq(DecisionStatus.APPROVED.name))
            .orderBy(CORE_CAPITAL_FIGURE.AS_OF.desc())
            .limit(1)
            .fetchOne()
            ?.let(::one)

    override fun decide(
        figure: CoreCapitalFigure,
        to: DecisionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean =
        dsl
            .update(CORE_CAPITAL_FIGURE)
            .set(CORE_CAPITAL_FIGURE.STATUS, to.name)
            .set(CORE_CAPITAL_FIGURE.DECIDED_BY, actorId)
            .set(CORE_CAPITAL_FIGURE.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(CORE_CAPITAL_FIGURE.DECISION_REASON, reason)
            .set(
                CORE_CAPITAL_FIGURE.SELF_APPROVED,
                figure.decision.approvedByProposer(to, actorId),
            ).set(CORE_CAPITAL_FIGURE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(CORE_CAPITAL_FIGURE.UPDATED_BY, actorId)
            .set(CORE_CAPITAL_FIGURE.ROW_VERSION, CORE_CAPITAL_FIGURE.ROW_VERSION.plus(1))
            .where(CORE_CAPITAL_FIGURE.ORGANISATION_ID.eq(figure.organisationId))
            .and(CORE_CAPITAL_FIGURE.ID.eq(figure.id))
            .and(CORE_CAPITAL_FIGURE.STATUS.eq(DecisionStatus.PENDING.name))
            .execute() == 1

    override fun supersede(
        figure: CoreCapitalFigure,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(CORE_CAPITAL_FIGURE)
            .set(CORE_CAPITAL_FIGURE.STATUS, DecisionStatus.SUPERSEDED.name)
            .set(CORE_CAPITAL_FIGURE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(CORE_CAPITAL_FIGURE.UPDATED_BY, actorId)
            .set(CORE_CAPITAL_FIGURE.ROW_VERSION, CORE_CAPITAL_FIGURE.ROW_VERSION.plus(1))
            .where(CORE_CAPITAL_FIGURE.ORGANISATION_ID.eq(figure.organisationId))
            .and(CORE_CAPITAL_FIGURE.ID.eq(figure.id))
            .and(CORE_CAPITAL_FIGURE.STATUS.eq(DecisionStatus.APPROVED.name))
            .execute() == 1

    override fun list(
        organisationId: UUID,
        status: DecisionStatus?,
        page: Int,
        size: Int,
    ): LendingPage<CoreCapitalFigure> {
        val shown =
            DSL.and(
                listOfNotNull(
                    CORE_CAPITAL_FIGURE.ORGANISATION_ID.eq(organisationId),
                    status?.let { CORE_CAPITAL_FIGURE.STATUS.eq(it.name) },
                ),
            )
        val currency = dsl.currencyOf(organisationId)
        return LendingPage(
            items =
                dsl
                    .selectFrom(CORE_CAPITAL_FIGURE)
                    .where(shown)
                    .orderBy(CORE_CAPITAL_FIGURE.AS_OF.desc(), CORE_CAPITAL_FIGURE.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { toFigure(it, currency) },
            totalItems = dsl.fetchCount(CORE_CAPITAL_FIGURE, shown).toLong(),
        )
    }

    private fun one(row: CoreCapitalFigureRecord) =
        toFigure(row, dsl.currencyOf(checkNotNull(row.organisationId)))

    private fun toFigure(
        row: CoreCapitalFigureRecord,
        currencyCode: String,
    ) = CoreCapitalFigure(
        id = checkNotNull(row.id),
        organisationId = checkNotNull(row.organisationId),
        terms =
            CoreCapitalTerms(
                asOf = checkNotNull(row.asOf),
                amount = checkNotNull(row.amount),
                sourceNote = checkNotNull(row.sourceNote),
            ),
        currencyCode = currencyCode,
        decision =
            Decision(
                status = DecisionStatus.valueOf(checkNotNull(row.status)),
                proposedBy = checkNotNull(row.proposedBy),
                proposedAt = checkNotNull(row.proposedAt).toInstant(),
                decidedBy = row.decidedBy,
                decidedAt = row.decidedAt?.toInstant(),
                reason = row.decisionReason,
                selfApproved = checkNotNull(row.selfApproved),
            ),
        rowVersion = checkNotNull(row.rowVersion),
    )
}
