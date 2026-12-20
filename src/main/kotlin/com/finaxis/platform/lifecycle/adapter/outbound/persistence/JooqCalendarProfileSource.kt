package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfile
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfileSource
import com.finaxis.platform.lifecycle.domain.BusinessCalendarDefaults
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The first [CalendarProfileSource] (#507 decision D): the market is the organisation's
 * country and the weekend is the stand-in [BusinessCalendarDefaults.WEEKEND_DAYS].
 *
 * The country is the market because a tenant's country does not change while it has a regulatory
 * binding, and #512's market guard makes the binding's pack market equal it. When #510's pack and
 * #512's binding exist, a new adapter reads the pack's market and weekend days behind the same
 * port, and no caller changes.
 */
@Component
class JooqCalendarProfileSource(
    private val dsl: DSLContext,
) : CalendarProfileSource {
    override fun profileOf(
        organisationId: UUID,
        branchId: UUID?,
    ): CalendarProfile {
        val country =
            dsl
                .select(ORGANISATION.COUNTRY_CODE)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId))
                .fetchOne(ORGANISATION.COUNTRY_CODE)
                ?: throw ResourceNotFoundException()
        if (branchId != null) {
            val inOrganisation =
                dsl.fetchExists(
                    dsl
                        .selectOne()
                        .from(BRANCH)
                        .where(BRANCH.ORGANISATION_ID.eq(organisationId))
                        .and(BRANCH.ID.eq(branchId)),
                )
            if (!inOrganisation) {
                throw ResourceNotFoundException()
            }
        }
        return CalendarProfile(country, BusinessCalendarDefaults.WEEKEND_DAYS)
    }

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
