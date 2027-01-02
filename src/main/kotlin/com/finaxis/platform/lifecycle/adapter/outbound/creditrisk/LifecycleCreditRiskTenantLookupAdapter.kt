package com.finaxis.platform.lifecycle.adapter.outbound.creditrisk

import com.finaxis.platform.creditrisk.CreditRiskTenantLookup
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Answers the credit risk module's questions about the tenant. */
@Component
class LifecycleCreditRiskTenantLookupAdapter(
    private val businessDates: BusinessDateStore,
) : CreditRiskTenantLookup {
    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.current(organisationId)?.currentBusinessDate
}
