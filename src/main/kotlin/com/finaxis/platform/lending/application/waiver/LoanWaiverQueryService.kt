package com.finaxis.platform.lending.application.waiver

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.LendingPermissions
import org.springframework.stereotype.Service
import java.util.UUID

/** The gated reads of waivers: `loan.view` tenant-wide or at the branch of the loan. */
@Service
class LoanWaiverQueryService(
    private val guard: LendingPermissionGuard,
    private val waivers: LoanWaiverStore,
) {
    /** A page of waivers, the newest first. */
    @GatedRead
    fun list(
        actor: LendingActor,
        filter: WaiverFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanWaiver> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        return waivers.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One waiver of any status. */
    @GatedRead
    fun get(
        actor: LendingActor,
        id: UUID,
    ): LoanWaiver {
        val visibility = visibility(actor)
        return waivers
            .find(actor.organisationId, id)
            ?.takeIf { visibility.covers(it.loan.branchId) }
            ?: throw unseen(visibility)
    }

    private fun visibility(actor: LendingActor): LendingBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                LendingPermissions.LOAN_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(LendingPermissions.LOAN_VIEW)
        }
        return visibility
    }
}
