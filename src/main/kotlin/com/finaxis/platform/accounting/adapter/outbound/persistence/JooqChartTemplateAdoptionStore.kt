package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.template.ChartTemplateAdoptionDecision
import com.finaxis.platform.accounting.application.template.ChartTemplateAdoptionStore
import com.finaxis.platform.accounting.application.template.NewChartTemplateAdoption
import com.finaxis.platform.accounting.domain.ChartTemplateAdoption
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionStatus
import com.finaxis.platform.jooq.tables.records.ChartTemplateAdoptionRecord
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE_ADOPTION
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/** The `chart_template_adoption` adapter (`V73`): every query is tenant-scoped. */
@Component
class JooqChartTemplateAdoptionStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : ChartTemplateAdoptionStore {
    override fun create(adoption: NewChartTemplateAdoption): ChartTemplateAdoption {
        requireActiveTransaction("Recording a chart template adoption")
        val now = OffsetDateTime.now(clock)
        val table = CHART_TEMPLATE_ADOPTION
        return dsl
            .insertInto(table)
            .set(table.ORGANISATION_ID, adoption.organisationId)
            .set(table.CHART_TEMPLATE_ID, adoption.chartTemplateId)
            .set(table.LANGUAGE_CODE, adoption.languageCode)
            .set(table.STATUS, ChartTemplateAdoptionStatus.PENDING_APPROVAL.name)
            .set(table.SUBMITTED_BY, adoption.actorId)
            .set(table.SUBMITTED_AT, now)
            .set(table.CREATED_AT, now)
            .set(table.CREATED_BY, adoption.actorId)
            .set(table.UPDATED_AT, now)
            .set(table.UPDATED_BY, adoption.actorId)
            .returning()
            .fetchSingle()
            .let(::toAdoption)
    }

    override fun find(
        organisationId: UUID,
        adoptionId: UUID,
    ): ChartTemplateAdoption? = select(organisationId, adoptionId).fetchOne()?.let(::toAdoption)

    override fun lock(
        organisationId: UUID,
        adoptionId: UUID,
    ): ChartTemplateAdoption? {
        requireActiveTransaction("Locking a chart template adoption")
        return select(organisationId, adoptionId).forUpdate().fetchOne()?.let(::toAdoption)
    }

    override fun list(
        organisationId: UUID,
        status: ChartTemplateAdoptionStatus?,
        offset: Long,
        limit: Int,
    ): List<ChartTemplateAdoption> =
        dsl
            .selectFrom(CHART_TEMPLATE_ADOPTION)
            .where(matching(organisationId, status))
            .orderBy(
                CHART_TEMPLATE_ADOPTION.CREATED_AT.desc(),
                CHART_TEMPLATE_ADOPTION.ID.desc(),
            ).limit(limit)
            .offset(offset)
            .fetch()
            .map(::toAdoption)

    override fun count(
        organisationId: UUID,
        status: ChartTemplateAdoptionStatus?,
    ): Long = dsl.fetchCount(CHART_TEMPLATE_ADOPTION, matching(organisationId, status)).toLong()

    override fun decide(
        adoption: ChartTemplateAdoption,
        decision: ChartTemplateAdoptionDecision,
    ): ChartTemplateAdoption? {
        requireActiveTransaction("Deciding a chart template adoption")
        val now = OffsetDateTime.now(clock)
        val table = CHART_TEMPLATE_ADOPTION
        return dsl
            .update(table)
            .set(table.STATUS, decision.status.name)
            .set(table.STATUS_REASON, decision.reason)
            .set(table.DECIDED_BY, decision.decidedBy)
            .set(table.DECIDED_AT, now)
            .set(table.ACCOUNT_COUNT, decision.accountCount)
            .set(table.UPDATED_AT, now)
            .set(table.UPDATED_BY, decision.decidedBy)
            .set(table.ROW_VERSION, adoption.rowVersion + 1)
            .where(table.ORGANISATION_ID.eq(adoption.organisationId))
            .and(table.ID.eq(adoption.id))
            .and(table.STATUS.eq(ChartTemplateAdoptionStatus.PENDING_APPROVAL.name))
            .and(table.ROW_VERSION.eq(adoption.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toAdoption)
    }

    private fun select(
        organisationId: UUID,
        adoptionId: UUID,
    ) = dsl
        .selectFrom(CHART_TEMPLATE_ADOPTION)
        .where(CHART_TEMPLATE_ADOPTION.ORGANISATION_ID.eq(organisationId))
        .and(CHART_TEMPLATE_ADOPTION.ID.eq(adoptionId))

    private fun matching(
        organisationId: UUID,
        status: ChartTemplateAdoptionStatus?,
    ): List<Condition> =
        listOfNotNull(
            CHART_TEMPLATE_ADOPTION.ORGANISATION_ID.eq(organisationId),
            status?.let { CHART_TEMPLATE_ADOPTION.STATUS.eq(it.name) },
        )

    private fun toAdoption(record: ChartTemplateAdoptionRecord) =
        ChartTemplateAdoption(
            id = record.id.requireValue(),
            organisationId = record.organisationId.requireValue(),
            chartTemplateId = record.chartTemplateId.requireValue(),
            languageCode = record.languageCode.requireValue(),
            accountCount = record.accountCount,
            status = ChartTemplateAdoptionStatus.valueOf(record.status.requireValue()),
            statusReason = record.statusReason,
            createdBy = record.createdBy.requireValue(),
            createdAt = record.createdAt.requireValue().toInstant(),
            decidedBy = record.decidedBy,
            decidedAt = record.decidedAt?.toInstant(),
            rowVersion = record.rowVersion.requireValue(),
        )
}
