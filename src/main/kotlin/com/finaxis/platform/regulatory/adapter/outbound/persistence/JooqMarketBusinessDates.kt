package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.regulatory.application.packs.MarketBusinessDates
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * The `business_date` adapter behind [MarketBusinessDates] (#509, ADR 0060 Q2): the greatest
 * current business date over the tenants whose `country_code` is the market. The same reading as
 * the calendar's (`JooqCalendarProfileSource`), kept here so the regulatory module does not depend
 * on lifecycle.
 */
@Component
class JooqMarketBusinessDates(
    private val dsl: DSLContext,
) : MarketBusinessDates {
    override fun greatestBusinessDateIn(marketCode: String): LocalDate? =
        dsl
            .select(DSL.max(BUSINESS_DATE.CURRENT_BUSINESS_DATE))
            .from(BUSINESS_DATE)
            .join(ORGANISATION)
            .on(ORGANISATION.ID.eq(BUSINESS_DATE.ORGANISATION_ID))
            .where(ORGANISATION.COUNTRY_CODE.eq(marketCode))
            .fetchSingle()
            .value1()
}
