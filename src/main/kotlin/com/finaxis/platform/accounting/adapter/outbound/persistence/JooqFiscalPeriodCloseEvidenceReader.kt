package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.accounting.application.FiscalPeriodCloseEvidence
import com.finaxis.platform.accounting.application.FiscalPeriodCloseEvidenceReader
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodTransition
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_TRANSITION_LOG
import org.jooq.DSLContext
import org.springframework.stereotype.Component

/**
 * Reads the evidence a period's latest `CLOSE` recorded from `fiscal_period_transition_log`
 * (#363). Tenant-scoped, one row, ordered the way the maker lookup is: `created_at` then `id`,
 * the latter a `uuidv7()` that breaks a same-timestamp tie in insertion order.
 */
@Component
class JooqFiscalPeriodCloseEvidenceReader(
    private val dsl: DSLContext,
    private val objectMapper: ObjectMapper,
) : FiscalPeriodCloseEvidenceReader {
    override fun latestCloseEvidence(key: FiscalPeriodKey): FiscalPeriodCloseEvidence? {
        val metadata =
            dsl
                .select(FISCAL_PERIOD_TRANSITION_LOG.METADATA_JSONB)
                .from(FISCAL_PERIOD_TRANSITION_LOG)
                .where(FISCAL_PERIOD_TRANSITION_LOG.ORGANISATION_ID.eq(key.organisationId))
                .and(FISCAL_PERIOD_TRANSITION_LOG.ENTITY_ID.eq(key.fiscalPeriodId))
                .and(
                    FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME.eq(
                        FiscalPeriodTransition.CLOSE.name,
                    ),
                ).orderBy(
                    FISCAL_PERIOD_TRANSITION_LOG.CREATED_AT.desc(),
                    FISCAL_PERIOD_TRANSITION_LOG.ID.desc(),
                ).limit(1)
                .fetchOne(FISCAL_PERIOD_TRANSITION_LOG.METADATA_JSONB)
                ?: return null
        val root: Map<String, Any?> =
            objectMapper.readValue(metadata.data(), object : TypeReference<Map<String, Any?>>() {})
        return FiscalPeriodCloseEvidence.fromMetadata(
            root[FiscalPeriodCloseEvidence.KEY] as? Map<*, *>,
        )
    }
}
