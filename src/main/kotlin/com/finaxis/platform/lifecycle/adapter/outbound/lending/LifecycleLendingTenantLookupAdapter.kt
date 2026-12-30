package com.finaxis.platform.lifecycle.adapter.outbound.lending

import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Answers the lending module's questions about the tenant and its staff. */
@Component
class LifecycleLendingTenantLookupAdapter(
    private val organisations: OrganisationBootstrapStore,
    private val businessDates: BusinessDateStore,
    private val dsl: DSLContext,
) : LendingTenantLookup {
    override fun functionalCurrency(organisationId: UUID): String? =
        organisations.baseCurrencyCode(organisationId)

    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.current(organisationId)?.currentBusinessDate

    override fun lockCurrentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.lockCurrentForPosting(organisationId)?.currentBusinessDate

    override fun lockStaffLogin(
        organisationId: UUID,
        userId: UUID,
    ): Boolean =
        dsl
            .select(USER_ORGANISATION_MEMBERSHIP.ID)
            .from(USER_ORGANISATION_MEMBERSHIP)
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(organisationId))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(userId))
            .forUpdate()
            .fetch()
            .isNotEmpty
}
