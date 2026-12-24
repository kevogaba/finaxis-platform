package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.lifecycle.application.BranchLifecycleStore
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.application.OrganisationAccessStore
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberCountryLookup
import com.finaxis.platform.member.MemberFunctionalCurrencyLookup
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Answers the member register's questions about branches, the business date and the tenant. */
@Component
class LifecycleMemberLookupAdapter(
    private val branches: BranchLifecycleStore,
    private val businessDates: BusinessDateStore,
    private val organisations: OrganisationBootstrapStore,
    private val access: OrganisationAccessStore,
) : MemberBranchLookup,
    MemberBusinessDateLookup,
    MemberFunctionalCurrencyLookup,
    MemberCountryLookup {
    override fun isActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean? =
        branches.branchState(organisationId, branchId)?.let { it == BranchLifecycleState.ACTIVE }

    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.current(organisationId)?.currentBusinessDate

    override fun lockCurrentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.lockCurrentForPosting(organisationId)?.currentBusinessDate

    override fun functionalCurrency(organisationId: UUID): String? =
        organisations.baseCurrencyCode(organisationId)

    override fun countryCode(organisationId: UUID): String = access.countryCode(organisationId)
}
