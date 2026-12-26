package com.finaxis.platform.lifecycle.adapter.outbound.shares

import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import com.finaxis.platform.shares.ShareTenantLookup
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Answers the shares module's questions about the tenant's currency and business date. */
@Component
class LifecycleShareTenantLookupAdapter(
    private val organisations: OrganisationBootstrapStore,
    private val businessDates: BusinessDateStore,
) : ShareTenantLookup {
    override fun functionalCurrency(organisationId: UUID): String? =
        organisations.baseCurrencyCode(organisationId)

    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.current(organisationId)?.currentBusinessDate

    override fun lockCurrentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.lockCurrentForPosting(organisationId)?.currentBusinessDate
}
