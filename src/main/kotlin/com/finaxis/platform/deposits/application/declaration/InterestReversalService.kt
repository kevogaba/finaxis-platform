package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositApprovalAct
import com.finaxis.platform.deposits.application.DepositApprovalControls
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.requireDepositReason
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Takes a posted year's interest back whole, until its payment is asked for (#593, ADR 0068 N6).
 * Every journal is reversed in one transaction, and the year may then be declared anew. Accounting
 * refuses the approver, who posted it; while the tenant keeps the second person on, the person who
 * declared it is refused too.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // What one reversal is checked against.
class InterestReversalService(
    private val guard: DepositPermissionGuard,
    private val access: InterestDeclarationAccess,
    private val auditService: AuditService,
    private val declarations: InterestDeclarationStore,
    private val allocations: InterestAllocationStore,
    private val ledger: DeclaredInterestPosting,
    private val tenants: DepositTenantLookup,
    private val controls: DepositApprovalControls,
) {
    /** Reverses [id] for [reason]. */
    fun reverse(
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
        val posted = access.find(actor, id, forUpdate = true)
        if (posted.status != DeclarationStatus.POSTED || allocations.anyPaid(posted)) {
            conflict(
                InterestDeclarationErrors.NOT_REVERSIBLE,
                "Only posted interest that nobody was paid, a member who left included, can be " +
                    "reversed.",
            )
        }
        if (posted.declaredBy == actor.actorId &&
            controls.requiresSecondPerson(actor.organisationId, DepositApprovalAct.INTEREST)
        ) {
            access.deny(
                DepositAuditActions.DECLARATION_REVERSE,
                actor,
                posted,
                InterestDeclarationErrors.SELF_DECISION,
                "The person who declared this interest may not reverse it.",
            )
        }
        val today = checkNotNull(tenants.lockCurrentBusinessDate(actor.organisationId))
        allocations.journals(posted).forEach {
            ledger.reversal(actor.organisationId, it, actor.actorId, posted.id)
        }
        val after = declarations.reverse(posted, today, stated, actor.actorId)
        auditService.record(
            DepositAuditCommands.declaration(
                DepositAuditActions.DECLARATION_REVERSE,
                actor.actorId,
                after,
            ),
        )
        return after
    }
}
