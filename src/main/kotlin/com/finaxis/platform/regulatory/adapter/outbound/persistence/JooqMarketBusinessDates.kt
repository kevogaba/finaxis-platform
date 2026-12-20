package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.regulatory.application.packs.MarketBusinessDates
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The `business_date` adapter behind [MarketBusinessDates] (#509, ADR 0060 Q2; narrowed by #512
 * decision P): the greatest current business date over the tenants that hold an `ACTIVE` or
 * `ENDED` binding to the pack. The binding table is the regulatory module's own (V65), so this
 * reads it directly and never a lifecycle type.
 */
@Component
class JooqMarketBusinessDates(
    private val dsl: DSLContext,
) : MarketBusinessDates {
    override fun greatestBusinessDateOfBound(packId: UUID): LocalDate? =
        dsl
            .select(DSL.max(BUSINESS_DATE.CURRENT_BUSINESS_DATE))
            .from(BUSINESS_DATE)
            .where(
                BUSINESS_DATE.ORGANISATION_ID.`in`(
                    DSL
                        .select(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID)
                        .from(ORGANISATION_REGULATORY_BINDING)
                        .where(ORGANISATION_REGULATORY_BINDING.PACK_ID.eq(packId))
                        .and(
                            ORGANISATION_REGULATORY_BINDING.STATUS.`in`(
                                RegulatoryBindingStatus.ACTIVE.name,
                                RegulatoryBindingStatus.ENDED.name,
                            ),
                        ),
                ),
            ).fetchSingle()
            .value1()
}
