package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.RegulatoryParameterRecord
import com.finaxis.platform.jooq.tables.references.REGULATORY_PARAMETER
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryParameter
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `regulatory_parameter` adapter behind [RegulatoryParameterStore] (#503, `V59`).
 *
 * The application role holds `SELECT, INSERT` on the table and nothing else: a parameter is
 * insert-only, and a correction is a new revision or a new version. A revision is written in one
 * statement, so a failing row (a key or value CHECK, the unique key) writes none of its siblings.
 */
@Component
class JooqRegulatoryParameterStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : RegulatoryParameterStore {
    override fun insertAll(parameters: List<NewRegulatoryParameter>): List<RegulatoryParameter> {
        requireActiveTransaction("Recording regulatory parameters")
        if (parameters.isEmpty()) return emptyList()
        val now = OffsetDateTime.now(clock)
        val rows =
            parameters.map { parameter ->
                DSL.row(
                    parameter.packVersionId,
                    parameter.parameterRevision,
                    parameter.parameterKey,
                    parameter.valueType.name,
                    JSONB.jsonb(parameter.valueJson),
                    parameter.sourceCitation,
                    now,
                    parameter.createdBy,
                )
            }
        return dsl
            .insertInto(
                REGULATORY_PARAMETER,
                REGULATORY_PARAMETER.PACK_VERSION_ID,
                REGULATORY_PARAMETER.PARAMETER_REVISION,
                REGULATORY_PARAMETER.PARAMETER_KEY,
                REGULATORY_PARAMETER.VALUE_TYPE,
                REGULATORY_PARAMETER.VALUE,
                REGULATORY_PARAMETER.SOURCE_CITATION,
                REGULATORY_PARAMETER.CREATED_AT,
                REGULATORY_PARAMETER.CREATED_BY,
            ).valuesOfRows(rows)
            .returning()
            .fetch()
            .map(::toParameter)
            .sortedBy { it.parameterKey }
    }

    override fun findByRevision(
        packVersionId: UUID,
        parameterRevision: Int,
    ): List<RegulatoryParameter> =
        dsl
            .selectFrom(REGULATORY_PARAMETER)
            .where(REGULATORY_PARAMETER.PACK_VERSION_ID.eq(packVersionId))
            .and(REGULATORY_PARAMETER.PARAMETER_REVISION.eq(parameterRevision))
            .orderBy(REGULATORY_PARAMETER.PARAMETER_KEY)
            .fetch()
            .map(::toParameter)

    private fun toParameter(row: RegulatoryParameterRecord) =
        RegulatoryParameter(
            id = checkNotNull(row.id),
            packVersionId = checkNotNull(row.packVersionId),
            parameterRevision = checkNotNull(row.parameterRevision),
            parameterKey = checkNotNull(row.parameterKey),
            valueType = RegulatoryParameterValueType.valueOf(checkNotNull(row.valueType)),
            valueJson = checkNotNull(row.value).data(),
            sourceCitation = checkNotNull(row.sourceCitation),
            createdAt = checkNotNull(row.createdAt),
            createdBy = row.createdBy,
        )
}
