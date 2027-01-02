package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.creditrisk.application.CreditRiskAuditCommands
import com.finaxis.platform.creditrisk.application.CreditRiskDecisions
import com.finaxis.platform.creditrisk.application.CreditRiskErrors
import com.finaxis.platform.creditrisk.application.GuaranteeSubstitutionSwitch
import com.finaxis.platform.creditrisk.application.ProposedAct
import com.finaxis.platform.creditrisk.application.conflict
import com.finaxis.platform.creditrisk.application.invalid
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import com.finaxis.platform.creditrisk.domain.CreditRiskAuditActions
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.lending.SecuredLoan
import com.finaxis.platform.lending.SecuredLoanPhase
import com.finaxis.platform.lending.SecuredLoans
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.util.UUID

/**
 * One guarantor in the place of another (#625, ADR 0070 N2). The new one is asked as any
 * guarantor is; an approval then holds their money and frees the old one's together. A proposal
 * is taken back with [GuaranteeService.cancel].
 */
@Service
@Suppress("LongParameterList") // Both guarantors, the loan, the second person and the record.
class GuaranteeSubstitutionService(
    private val access: GuaranteePermissionGuard,
    private val store: GuaranteeStore,
    private val requests: GuaranteeRequests,
    private val consents: GuaranteeConsents,
    private val holds: GuaranteeHolds,
    private val loans: SecuredLoans,
    private val standings: MemberStandings,
    private val decisions: CreditRiskDecisions,
    private val switch: GuaranteeSubstitutionSwitch,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /** Proposes that another member takes the place of the guarantee [replacedId]. */
    @Transactional
    fun propose(
        actor: CreditRiskActor,
        replacedId: UUID,
        ask: GuarantorAsk,
    ): Guarantee {
        val seen = access.guarantee(actor, replacedId, CreditRiskPermissions.GUARANTEE_CAPTURE)
        requireReplaceable(seen)
        val terms = ask.inPlaceOf(seen)
        val proposed =
            requests.ask(actor, seen.credit, terms) {
                requireLive(loans.lock(seen.credit))
                requireEnough(ask.amount, lock(seen))
            }
        audit(CreditRiskAuditActions.GUARANTEE_SUBSTITUTE, actor, proposed)
        return proposed
    }

    /** Approves the proposed guarantee [guaranteeId]: its guarantor stands for the loan now. */
    @Transactional
    fun approve(
        actor: CreditRiskActor,
        guaranteeId: UUID,
    ): Guarantee {
        val seen = access.guarantee(actor, guaranteeId, CreditRiskPermissions.GUARANTEE_APPROVE)
        val replacedId =
            seen.terms.replacesId ?: conflict(
                CreditRiskErrors.NOT_A_SUBSTITUTION,
                "The guarantee replaces no other one, so there is nothing to approve.",
            )
        val replaced = checkNotNull(store.find(seen.organisationId, replacedId))
        sortedSetOf(seen.terms.guarantorId, replaced.terms.guarantorId, seen.terms.borrowerId)
            .forEach { standings.lockForAct(seen.organisationId, it) }
        val loan = requireLive(loans.lock(seen.credit))
        // The replaced one is the older, so this is the order of ids.
        val old = lock(replaced)
        val new = lock(seen)
        requireDecidable(new, old)
        val own = requireApprover(actor, new)
        holds.lockAccounts(listOf(new), ending = listOf(old))
        val approved = approvedBy(actor, new, own)
        val active =
            holds.place(listOf(GuaranteeActivation(approved, basis(loan, old))), actor.actorId)
        holds.end(old, actor.actorId)
        auditService.record(
            CreditRiskAuditCommands.done(
                CreditRiskAuditActions.GUARANTEE_SUBSTITUTE_APPROVE,
                actor.actorId,
                active.single(),
                selfApproved = own,
            ),
        )
        return active.single()
    }

    private fun requireApprover(
        actor: CreditRiskActor,
        guarantee: Guarantee,
    ): Boolean =
        decisions.requireApprover(
            actor,
            ProposedAct(
                record = guarantee,
                credit = guarantee.credit,
                proposedBy = checkNotNull(guarantee.proposal).proposedBy,
                action = CreditRiskAuditActions.GUARANTEE_SUBSTITUTE_APPROVE,
            ),
            switch,
        )

    private fun approvedBy(
        actor: CreditRiskActor,
        guarantee: Guarantee,
        own: Boolean,
    ): Guarantee =
        guarantee.copy(
            proposal =
                checkNotNull(guarantee.proposal).copy(
                    approvedBy = actor.actorId,
                    approvedAt = clock.instant(),
                    selfApproved = own,
                ),
        )

    private fun requireDecidable(
        new: Guarantee,
        old: Guarantee,
    ) {
        if (new.status != GuaranteeStatus.REQUESTED) {
            conflict(
                CreditRiskErrors.GUARANTEE_NOT_REQUESTED,
                "The change was decided or taken back already.",
            )
        }
        requireReplaceable(old)
        requireEnough(new.terms.amount, old)
        if (!consents.given(new)) {
            conflict(CreditRiskErrors.CONSENT_MISSING, "The new guarantor has not agreed.")
        }
    }

    private fun requireReplaceable(guarantee: Guarantee) {
        if (guarantee.status != GuaranteeStatus.ACTIVE) notActive()
    }

    private fun requireLive(loan: SecuredLoan?): SecuredLoan =
        loan?.takeIf { it.phase in REPLACEABLE } ?: notActive()

    private fun notActive(): Nothing =
        conflict(
            CreditRiskErrors.GUARANTEE_NOT_ACTIVE,
            "Only a guarantee that holds money for a live loan can be replaced.",
        )

    private fun requireEnough(
        amount: BigDecimal,
        replaced: Guarantee,
    ) {
        if (amount < replaced.exposure.amount) {
            invalid(
                CreditRiskErrors.REPLACEMENT_TOO_SMALL,
                "The new guarantor stands for at least what the old one stands for now.",
                "amount",
            )
        }
    }

    private fun GuarantorAsk.inPlaceOf(replaced: Guarantee): GuaranteeTerms =
        replaced.terms.copy(
            guarantorId = guarantorId,
            amount = amount,
            replacesId = replaced.id,
        )

    /** What the new guarantee falls with: what is owed now, or the loan when nothing is yet. */
    private fun basis(
        loan: SecuredLoan,
        old: Guarantee,
    ): BigDecimal =
        if (loan.phase == SecuredLoanPhase.RUNNING) {
            loan.principal
        } else {
            checkNotNull(old.exposure.securedPrincipal)
        }

    private fun lock(guarantee: Guarantee): Guarantee =
        checkNotNull(store.find(guarantee.organisationId, guarantee.id, forUpdate = true))

    private fun audit(
        action: String,
        actor: CreditRiskActor,
        guarantee: Guarantee,
    ) = auditService.record(CreditRiskAuditCommands.done(action, actor.actorId, guarantee))

    private companion object {
        val REPLACEABLE = setOf(SecuredLoanPhase.ACCEPTED, SecuredLoanPhase.RUNNING)
    }
}
