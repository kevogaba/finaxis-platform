package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.creditrisk.application.CreditRiskAuditCommands
import com.finaxis.platform.creditrisk.application.CreditRiskErrors
import com.finaxis.platform.creditrisk.application.conflict
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import com.finaxis.platform.creditrisk.domain.CreditRiskAuditActions
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.lending.SecuredLoan
import com.finaxis.platform.lending.SecuredLoanPhase
import com.finaxis.platform.lending.SecuredLoans
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.MemberAcknowledgements
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Who is asked to stand for a loan, and for how much. */
data class GuarantorAsk(
    val guarantorId: UUID,
    val amount: BigDecimal,
) {
    override fun toString(): String = "GuarantorAsk(guarantorId=$guarantorId)"
}

/**
 * The members who are asked to guarantee an application (#625, ADR 0070 N2). Asking holds no
 * money: [GuarantorSecurity] does that when the offer is accepted. It locks the guarantor, then
 * the application, then the guarantee (N12).
 */
@Service
@Suppress("LongParameterList") // Who may ask, the loan, the consent, the money and the record.
class GuaranteeService(
    private val access: GuaranteePermissionGuard,
    private val store: GuaranteeStore,
    private val requests: GuaranteeRequests,
    private val loans: SecuredLoans,
    private val acknowledgements: MemberAcknowledgements,
    private val holds: GuaranteeHolds,
    private val auditService: AuditService,
) {
    /** Asks a member to stand for the application [applicationId]. */
    @Transactional
    fun request(
        actor: CreditRiskActor,
        applicationId: UUID,
        ask: GuarantorAsk,
    ): Guarantee {
        val seen = access.application(actor, applicationId)
        requireOpen(seen)
        val terms =
            GuaranteeTerms(
                guarantorId = ask.guarantorId,
                borrowerId = seen.memberId,
                branchId = seen.branchId,
                currencyCode = seen.currencyCode,
                amount = ask.amount,
                releaseRule = seen.releaseRule,
            )
        val asked =
            requests.ask(actor, seen.credit, terms) {
                requireOpen(checkNotNull(loans.lock(seen.credit)))
            }
        auditService.record(
            CreditRiskAuditCommands.done(
                CreditRiskAuditActions.GUARANTEE_REQUEST,
                actor.actorId,
                asked,
            ),
        )
        return asked
    }

    /**
     * Takes back a guarantee that holds nothing yet, whether or not the member agreed, and so
     * also a proposed change of guarantor.
     */
    @Transactional
    fun cancel(
        actor: CreditRiskActor,
        guaranteeId: UUID,
    ): Guarantee {
        val seen = access.guarantee(actor, guaranteeId, CreditRiskPermissions.GUARANTEE_CAPTURE)
        requireRequested(seen)
        withdrawQuestion(seen, actor)
        loans.lock(seen.credit)
        val held = checkNotNull(store.find(seen.organisationId, seen.id, forUpdate = true))
        requireRequested(held)
        return holds.end(held, actor.actorId)
    }

    /** The member is no longer asked. This locks them, so it comes before every other lock. */
    private fun withdrawQuestion(
        guarantee: Guarantee,
        actor: CreditRiskActor,
    ) {
        val organisationId = guarantee.organisationId
        guarantee.acknowledgementId
            ?.let { acknowledgements.find(organisationId, it) }
            ?.takeIf { it.status == AcknowledgementStatus.PENDING }
            ?.let { acknowledgements.cancel(organisationId, it.id, actor.actorId) }
    }

    private fun requireRequested(guarantee: Guarantee) {
        if (guarantee.status != GuaranteeStatus.REQUESTED) {
            conflict(
                CreditRiskErrors.GUARANTEE_NOT_REQUESTED,
                "The guarantee holds money already, or it has ended.",
            )
        }
    }

    private fun requireOpen(loan: SecuredLoan) {
        if (loan.phase != SecuredLoanPhase.OPEN || loan.reschedules) {
            conflict(
                CreditRiskErrors.APPLICATION_NOT_OPEN,
                "Guarantors are asked for before the offer is accepted, and not for a new " +
                    "schedule of a running loan.",
            )
        }
    }
}
