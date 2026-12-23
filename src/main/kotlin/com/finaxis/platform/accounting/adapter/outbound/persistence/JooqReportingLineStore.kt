package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.accounting.application.classification.ReportingLineFilter
import com.finaxis.platform.accounting.application.classification.ReportingLineStore
import com.finaxis.platform.accounting.domain.CashFlowSection
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.ReportingLine
import com.finaxis.platform.jooq.tables.records.ReportingLineRecord
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** The `reporting_line` adapter (`V72`): reads only, as the application role may do no more. */
@Component
class JooqReportingLineStore(
    private val dsl: DSLContext,
    private val objectMapper: ObjectMapper,
) : ReportingLineStore {
    override fun findByIds(ids: Set<UUID>): Map<UUID, ReportingLine> =
        if (ids.isEmpty()) {
            emptyMap()
        } else {
            dsl
                .selectFrom(REPORTING_LINE)
                .where(REPORTING_LINE.ID.`in`(ids))
                .fetch()
                .map(::toLine)
                .associateBy { it.id }
        }

    override fun inForceOn(
        ids: Set<UUID>,
        date: LocalDate,
    ): Map<UUID, ReportingLine> {
        if (ids.isEmpty()) return emptyMap()
        val named = REPORTING_LINE.`as`("named")
        val namedId = named.ID.`as`("named_id")
        return dsl
            .select(namedId, REPORTING_LINE.asterisk())
            .from(named)
            .join(REPORTING_LINE)
            .on(REPORTING_LINE.PACK_ID.eq(named.PACK_ID))
            .and(REPORTING_LINE.SCHEME.eq(named.SCHEME))
            .and(REPORTING_LINE.STATEMENT_CODE.eq(named.STATEMENT_CODE))
            .and(REPORTING_LINE.LINE_CODE.eq(named.LINE_CODE))
            .where(named.ID.`in`(ids))
            .and(inForce(date))
            .fetch()
            .associate { it.get(namedId).requireValue() to toLine(it.into(REPORTING_LINE)) }
    }

    override fun list(
        filter: ReportingLineFilter,
        offset: Long,
        limit: Int,
    ): List<ReportingLine> =
        dsl
            .selectFrom(REPORTING_LINE)
            .where(matching(filter))
            .orderBy(
                REPORTING_LINE.SCHEME,
                REPORTING_LINE.STATEMENT_CODE,
                REPORTING_LINE.SORT_ORDER,
                REPORTING_LINE.LINE_CODE,
                REPORTING_LINE.ID,
            ).limit(limit)
            .offset(offset)
            .fetch()
            .map(::toLine)

    override fun count(filter: ReportingLineFilter): Long =
        dsl.fetchCount(REPORTING_LINE, matching(filter)).toLong()

    private fun matching(filter: ReportingLineFilter): List<Condition> =
        listOfNotNull(
            REPORTING_LINE.PACK_ID.eq(filter.packId),
            inForce(filter.asOf),
            filter.scheme?.let { REPORTING_LINE.SCHEME.eq(it.name) },
            filter.statementCode?.let { REPORTING_LINE.STATEMENT_CODE.eq(it) },
        )

    private fun inForce(date: LocalDate): Condition =
        REPORTING_LINE.EFFECTIVE_FROM
            .le(date)
            .and(REPORTING_LINE.EFFECTIVE_TO.isNull.or(REPORTING_LINE.EFFECTIVE_TO.ge(date)))

    private fun toLine(record: ReportingLineRecord) =
        ReportingLine(
            id = record.id.requireValue(),
            packId = record.packId.requireValue(),
            scheme = ClassificationScheme.valueOf(record.scheme.requireValue()),
            statementCode = record.statementCode.requireValue(),
            section = record.section?.let(CashFlowSection::valueOf),
            lineCode = record.lineCode.requireValue(),
            parentLineId = record.parentLineId,
            sign = record.sign.requireValue().toInt(),
            sortOrder = record.sortOrder.requireValue(),
            labels = objectMapper.readValue(record.labels.requireValue().data(), LABELS),
            effectiveFrom = record.effectiveFrom.requireValue(),
            effectiveTo = record.effectiveTo,
        )

    private companion object {
        val LABELS = object : TypeReference<Map<String, String>>() {}
    }
}
