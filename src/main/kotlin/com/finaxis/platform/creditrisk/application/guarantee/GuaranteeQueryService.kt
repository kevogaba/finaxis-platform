package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.creditrisk.CreditRiskBranchVisibility
import com.finaxis.platform.creditrisk.CreditRiskPermissionGuard
import com.finaxis.platform.creditrisk.application.CreditRiskPage
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import com.finaxis.platform.creditrisk.application.unseen
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
import com.finaxis.platform.lending.SecuredLoan
import com.finaxis.platform.lending.SecuredLoans
import com.finaxis.platform.member.AcknowledgementStatus
import org.springframework.stereotype.Service
import java.util.UUID

/** A guarantee and where its guarantor's consent is; null for one from the old books. */
data class GuaranteeView(
    val guarantee: Guarantee,
    val consent: AcknowledgementStatus?,
)

/** A guarantee with what it holds, how it changed and the loan the guarantor has to know of. */
data class GuaranteeDetail(
    val view: GuaranteeView,
    val loan: SecuredLoan,
    val liens: List<GuaranteeLien>,
    val movements: List<GuaranteeMovement>,
)

/** The gated reads of guarantees: `guarantee.view` tenant-wide or at the branch of the loan. */
@Service
class GuaranteeQueryService(
    private val guard: CreditRiskPermissionGuard,
    private val store: GuaranteeStore,
    private val money: GuaranteeMoneyStore,
    private val consents: GuaranteeConsents,
    private val loans: SecuredLoans,
) {
    /** A page of guarantees, the newest first. */
    @GatedRead
    fun list(
        actor: CreditRiskActor,
        filter: GuaranteeFilter,
        page: Int,
        size: Int,
    ): CreditRiskPage<GuaranteeView> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        val found =
            store.list(actor.organisationId, filter, visibility.restriction, page, size)
        return CreditRiskPage(found.items.map(::view), found.totalItems)
    }

    /** One guarantee of any status. */
    @GatedRead
    fun get(
        actor: CreditRiskActor,
        id: UUID,
    ): GuaranteeDetail {
        val visibility = visibility(actor)
        val guarantee =
            store
                .find(actor.organisationId, id)
                ?.takeIf { visibility.covers(it.terms.branchId) }
                ?: throw unseen(visibility)
        return GuaranteeDetail(
            view = view(guarantee),
            loan = checkNotNull(loans.find(guarantee.credit)),
            liens = money.liens(guarantee),
            movements = money.movements(guarantee),
        )
    }

    private fun view(guarantee: Guarantee) = GuaranteeView(guarantee, consents.statusOf(guarantee))

    private fun visibility(actor: CreditRiskActor): CreditRiskBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                CreditRiskPermissions.GUARANTEE_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(CreditRiskPermissions.GUARANTEE_VIEW)
        }
        return visibility
    }
}
