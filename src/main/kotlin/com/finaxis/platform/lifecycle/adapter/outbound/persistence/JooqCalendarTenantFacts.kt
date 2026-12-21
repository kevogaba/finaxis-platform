package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.application.calendar.CalendarTenantFacts
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The jOOQ reads behind the calendar's profile (#507 decision D, ADR 0060 Q16): a tenant's country
 * and business date, and the greatest business date of a market. It is not a port adapter itself;
 * [com.finaxis.platform.lifecycle.adapter.outbound.regulatory.RegulatoryCalendarProfileSource]
 * decides the profile from these facts and the regulatory binding.
 */
@Component
class JooqCalendarTenantFacts(
    private val dsl: DSLContext,
) {
    /**
     * The country and current business date of [organisationId], and [branchId] checked to belong
     * to it. A `ResourceNotFoundException` for an unknown organisation or a branch outside it, so
     * the calendar answers 404 for both, as it did before the profile was pack-driven.
     */
    fun tenantOf(
        organisationId: UUID,
        branchId: UUID?,
    ): CalendarTenantFacts {
        val tenant = tenantRow(organisationId)
        if (branchId != null) {
            requireBranch(organisationId, branchId)
        }
        return tenant
    }

    /**
     * The organisation's country and current business date, from one row. A null country is refused
     * as an unknown tenant, as the profile read always did.
     */
    private fun tenantRow(organisationId: UUID): CalendarTenantFacts {
        val row =
            dsl
                .select(ORGANISATION.COUNTRY_CODE, BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(ORGANISATION)
                .leftJoin(BUSINESS_DATE)
                .on(BUSINESS_DATE.ORGANISATION_ID.eq(ORGANISATION.ID))
                .where(ORGANISATION.ID.eq(organisationId))
                .fetchOne()
                ?: throw ResourceNotFoundException()
        val country = row.value1() ?: throw ResourceNotFoundException()
        return CalendarTenantFacts(country, row.value2())
    }

    /** Refuses a branch that is not one of [organisationId]'s, so another tenant's reads as 404. */
    private fun requireBranch(
        organisationId: UUID,
        branchId: UUID,
    ) {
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

    /** The greatest current business date of any organisation whose country is [marketCode]. */
    fun greatestBusinessDateIn(marketCode: String): LocalDate? =
        dsl
            .select(DSL.max(BUSINESS_DATE.CURRENT_BUSINESS_DATE))
            .from(BUSINESS_DATE)
            .join(ORGANISATION)
            .on(ORGANISATION.ID.eq(BUSINESS_DATE.ORGANISATION_ID))
            .where(ORGANISATION.COUNTRY_CODE.eq(marketCode))
            .fetchSingle()
            .value1()
}
