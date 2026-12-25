package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.lifecycle.application.BranchLifecycleStore
import com.finaxis.platform.lifecycle.application.BranchPostingLock
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.application.OrganisationAccessStore
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.member.MemberBranch
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberCountryLookup
import com.finaxis.platform.member.MemberFunctionalCurrencyLookup
import org.jooq.DSLContext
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
    private val dsl: DSLContext,
    private val branchLock: BranchPostingLock,
) : MemberBranchLookup,
    MemberBusinessDateLookup,
    MemberFunctionalCurrencyLookup,
    MemberCountryLookup {
    override fun isActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean? =
        branches.branchState(organisationId, branchId)?.let { it == BranchLifecycleState.ACTIVE }

    override fun describe(
        organisationId: UUID,
        branchIds: Set<UUID>,
    ): Map<UUID, MemberBranch> =
        dsl
            .select(BRANCH.ID, BRANCH.BRANCH_CODE, BRANCH.BRANCH_NAME)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.ID.`in`(branchIds))
            .fetch()
            .associate {
                checkNotNull(it.value1()) to
                    MemberBranch(checkNotNull(it.value2()), checkNotNull(it.value3()))
            }

    override fun byCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, UUID> =
        dsl
            .select(BRANCH.BRANCH_CODE, BRANCH.ID)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.BRANCH_CODE.`in`(codes))
            .fetch()
            .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }

    override fun lockIsActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean? =
        branchLock.lockBranchState(organisationId, branchId)?.let {
            it == BranchLifecycleState.ACTIVE
        }

    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.current(organisationId)?.currentBusinessDate

    override fun lockCurrentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.lockCurrentForPosting(organisationId)?.currentBusinessDate

    override fun functionalCurrency(organisationId: UUID): String? =
        organisations.baseCurrencyCode(organisationId)

    override fun countryCode(organisationId: UUID): String = access.countryCode(organisationId)
}
