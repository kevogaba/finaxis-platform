package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.lifecycle.application.BranchLifecycleStore
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBusinessDateLookup
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Answers the member register's questions about branches and the business date. */
@Component
class LifecycleMemberLookupAdapter(
    private val branches: BranchLifecycleStore,
    private val businessDates: BusinessDateStore,
) : MemberBranchLookup,
    MemberBusinessDateLookup {
    override fun isActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean? =
        branches.branchState(organisationId, branchId)?.let { it == BranchLifecycleState.ACTIVE }

    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.current(organisationId)?.currentBusinessDate
}
