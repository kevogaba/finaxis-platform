package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareApprovalAct
import com.finaxis.platform.shares.application.ShareApprovalControls
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.account.ShareLedgerPosting
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.application.requireShareReason
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Takes a posted dividend back whole, until the first member is paid out (#562, ADR 0064 S21). It
 * reverses every journal in one transaction and frees the appropriation. Accounting refuses the
 * approver, who posted it, and asks for `journal.reverse`; while the tenant keeps the second person
 * on, the makers are refused too.
 */
@Service
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
@Transactional(propagation = Propagation.MANDATORY)
class DividendReversalService(
    private val guard: SharePermissionGuard,
    private val declarations: DividendDeclarationStore,
    private val approvals: DividendApprovalStore,
    private val store: DividendPostingStore,
    private val ledger: ShareLedgerPosting,
    private val controls: ShareApprovalControls,
    private val auditService: AuditService,
) {
    /** Reverses [declarationId] for [reason]. */
    fun reverse(
        actor: ShareActor,
        declarationId: UUID,
        reason: String?,
    ): DividendDeclaration {
        val organisationId = actor.organisationId
        guard.requireTenantPermission(
            actor.actorId,
            organisationId,
            SharePermissions.DIVIDEND_APPROVE,
        )
        val stated = requireShareReason(reason)
        val posted =
            declarations.find(organisationId, declarationId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (posted.status != DividendDeclarationStatus.POSTED || store.paidOut(posted)) {
            conflict(
                DividendErrors.NOT_REVERSIBLE,
                "Only a posted dividend that no member was paid out of can be reversed.",
            )
        }
        requireNotMaker(actor, posted)
        store.journals(posted).forEach { ledger.dividendReversal(posted, it, actor.actorId) }
        store.reverse(posted, actor.actorId)
        val after = approvals.reverse(posted, stated, actor.actorId)
        auditService.record(
            ShareAuditCommands.dividend(
                ShareAuditActions.DIVIDEND_REVERSE,
                actor.actorId,
                after,
            ),
        )
        return after
    }

    private fun requireNotMaker(
        actor: ShareActor,
        posted: DividendDeclaration,
    ) {
        if (posted.madeBy(actor.actorId) &&
            controls.requiresSecondPerson(actor.organisationId, ShareApprovalAct.DIVIDEND)
        ) {
            val code = DividendErrors.SELF_DECISION
            auditService.recordIndependently(
                ShareAuditCommands.dividend(
                    ShareAuditActions.DIVIDEND_REVERSE,
                    actor.actorId,
                    posted,
                    refusalCode = code,
                ),
            )
            throw ForbiddenOperationException(
                code = code,
                safeDetail = "A person who declared or submitted this dividend may not reverse it.",
            )
        }
    }
}
