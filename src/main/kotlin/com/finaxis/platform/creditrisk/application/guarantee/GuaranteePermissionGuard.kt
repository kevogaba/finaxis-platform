package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.creditrisk.CreditRiskPermissionGuard
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import com.finaxis.platform.creditrisk.application.unseen
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.SecuredLoan
import com.finaxis.platform.lending.SecuredLoans
import org.springframework.stereotype.Component
import java.util.UUID

/** How an act on a guarantee reaches it: its code at the branch of the loan. */
@Component
class GuaranteePermissionGuard(
    private val guard: CreditRiskPermissionGuard,
    private val loans: SecuredLoans,
    private val store: GuaranteeStore,
) {
    /** The application [applicationId], if [actor] may ask for guarantors at its branch. */
    fun application(
        actor: CreditRiskActor,
        applicationId: UUID,
    ): SecuredLoan {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                CreditRiskPermissions.GUARANTEE_CAPTURE,
            )
        return loans
            .find(SecuredCredit(actor.organisationId, applicationId, loanId = null))
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** The guarantee [id] as it was last written, if [actor] holds [permission] at its branch. */
    fun guarantee(
        actor: CreditRiskActor,
        id: UUID,
        permission: String,
    ): Guarantee {
        val visibility =
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        return store
            .find(actor.organisationId, id)
            ?.takeIf { visibility.covers(it.terms.branchId) }
            ?: throw unseen(visibility)
    }
}
