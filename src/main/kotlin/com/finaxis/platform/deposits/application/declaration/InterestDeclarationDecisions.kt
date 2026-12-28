package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.accounting.AppropriatedFund
import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositApprovalAct
import com.finaxis.platform.deposits.application.DepositApprovalControls
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositTermsChecks
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.requireDepositReason
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.InterestApproved
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Ends the wait of declared interest (#593, ADR 0068 N6, N13): the person who declared it
 * withdraws it, a second person rejects or approves it. A year that is approved is posted in the
 * background; an interim rate is then in force.
 *
 * Locks: the appropriation, the declaration, the organisation (only when the person who declared
 * it approves), the business date.
 */
@Service
@Transactional
@Suppress("LongParameterList") // What one approval is checked against.
class InterestDeclarationDecisions(
    private val guard: DepositPermissionGuard,
    private val access: InterestDeclarationAccess,
    private val auditService: AuditService,
    private val declarations: InterestDeclarationStore,
    private val reader: InterestDeclarationReader,
    private val appropriated: AppropriatedFunds,
    private val mapping: InterestDeclarationMapping,
    private val terms: DepositTermsChecks,
    private val tenants: DepositTenantLookup,
    private val controls: DepositApprovalControls,
    private val events: TransitionEventPublisher,
) {
    /** Withdraws [id], also while its shares are still being worked out. */
    fun withdraw(
        actor: DepositActor,
        id: UUID,
    ): InterestDeclaration {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            DepositPermissions.BOSA_INTEREST_PREPARE,
        )
        val declaration = access.find(actor, id, forUpdate = true)
        if (declaration.status != DeclarationStatus.DRAFT) requirePending(declaration)
        if (declaration.declaredBy != actor.actorId) {
            access.deny(
                DepositAuditActions.DECLARATION_WITHDRAW,
                actor,
                declaration,
                InterestDeclarationErrors.NOT_DECLARER,
                "Only the person who declared this interest may withdraw it.",
            )
        }
        val after = declarations.decide(declaration, DeclarationStatus.WITHDRAWN, actor.actorId)
        auditService.record(
            DepositAuditCommands.declaration(
                DepositAuditActions.DECLARATION_WITHDRAW,
                actor.actorId,
                after,
            ),
        )
        return after
    }

    /** Rejects [id] for [reason]; never the person who declared it, who withdraws. */
    fun reject(
        actor: DepositActor,
        id: UUID,
        reason: String?,
    ): InterestDeclaration {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            DepositPermissions.BOSA_INTEREST_APPROVE,
        )
        val stated = requireDepositReason(reason)
        val pending = requirePending(access.find(actor, id, forUpdate = true))
        if (pending.declaredBy == actor.actorId) {
            denySelfDecision(DepositAuditActions.DECLARATION_REJECT, actor, pending)
        }
        val after =
            declarations.decide(pending, DeclarationStatus.REJECTED, actor.actorId, stated)
        auditService.record(
            DepositAuditCommands.declaration(
                DepositAuditActions.DECLARATION_REJECT,
                actor.actorId,
                after,
            ),
        )
        return after
    }

    /** Approves [id], and has a year's interest posted. */
    fun approve(
        actor: DepositActor,
        id: UUID,
    ): InterestDeclaration {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            DepositPermissions.BOSA_INTEREST_APPROVE,
        )
        val fund = fundOf(requirePending(access.find(actor, id, forUpdate = false)))
        val pending = requirePending(access.find(actor, id, forUpdate = true))
        if (pending.declaredBy == actor.actorId &&
            controls.requiresSecondPerson(actor.organisationId, DepositApprovalAct.INTEREST)
        ) {
            denySelfDecision(DepositAuditActions.DECLARATION_APPROVE, actor, pending)
        }
        val terms = pending.terms
        if (terms is DeclaredTerms.Interim) {
            this.terms.requireStartInWindow(
                actor.organisationId,
                terms.effectiveFrom,
                lock = true,
            )
        } else {
            requireFits(pending, fund)
            val today = checkNotNull(tenants.lockCurrentBusinessDate(actor.organisationId))
            mapping.toPost(pending, fund, today)
            events.publish(InterestApproved(pending.organisationId, pending.id))
        }
        val after = declarations.decide(pending, DeclarationStatus.APPROVED, actor.actorId)
        auditService.record(
            DepositAuditCommands.declaration(
                DepositAuditActions.DECLARATION_APPROVE,
                actor.actorId,
                after,
            ),
        )
        return after
    }

    private fun fundOf(declaration: InterestDeclaration): AppropriatedFund? =
        (declaration.terms as? DeclaredTerms.Year)?.appropriationId?.let {
            // It cannot be reversed while a declaration rests on it.
            checkNotNull(
                appropriated.claim(
                    declaration.organisationId,
                    it,
                    AppropriationPurpose.DEPOSIT_INTEREST,
                ),
            )
        }

    /** Several products share one appropriation, which this transaction holds. */
    private fun requireFits(
        pending: InterestDeclaration,
        fund: AppropriatedFund?,
    ) {
        if (fund == null) return
        val others = reader.committed(pending.organisationId, fund.appropriationId)
        if (others + checkNotNull(pending.totalGross) > fund.amount) {
            conflict(
                InterestDeclarationErrors.APPROPRIATION_EXCEEDED,
                "The interest comes to more than the appropriation set aside for it.",
            )
        }
    }

    private fun requirePending(declaration: InterestDeclaration): InterestDeclaration {
        if (declaration.status != DeclarationStatus.PENDING) {
            conflict(
                InterestDeclarationErrors.NOT_PENDING,
                "The declaration does not await a decision.",
            )
        }
        return declaration
    }

    private fun denySelfDecision(
        action: String,
        actor: DepositActor,
        declaration: InterestDeclaration,
    ): Nothing =
        access.deny(
            action,
            actor,
            declaration,
            InterestDeclarationErrors.SELF_DECISION,
            "The person who declared this interest may not decide it.",
        )
}
