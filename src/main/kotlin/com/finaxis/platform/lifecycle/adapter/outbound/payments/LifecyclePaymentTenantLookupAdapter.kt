package com.finaxis.platform.lifecycle.adapter.outbound.payments

import com.finaxis.platform.lifecycle.application.BranchPostingLock
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.payments.PaymentTenantLookup
import org.springframework.stereotype.Component
import java.util.UUID

/** Answers the payments module's questions about the tenant's currency and branches. */
@Component
class LifecyclePaymentTenantLookupAdapter(
    private val organisations: OrganisationBootstrapStore,
    private val branches: BranchPostingLock,
) : PaymentTenantLookup {
    override fun functionalCurrency(organisationId: UUID): String? =
        organisations.baseCurrencyCode(organisationId)

    override fun lockBranchIsActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean? =
        branches.lockBranchState(organisationId, branchId)?.let {
            it == BranchLifecycleState.ACTIVE
        }
}
