package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.query.DepositActor
import org.springframework.stereotype.Component
import java.util.UUID

/** What every act on a declaration shares: which one it is, and how a refusal is recorded. */
@Component
class InterestDeclarationAccess(
    private val declarations: InterestDeclarationStore,
    private val auditService: AuditService,
) {
    /** The declaration [id] of the caller's tenant, or a 404. */
    fun find(
        actor: DepositActor,
        id: UUID,
        forUpdate: Boolean,
    ): InterestDeclaration =
        declarations.find(actor.organisationId, id, forUpdate) ?: throw ResourceNotFoundException()

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    fun deny(
        action: String,
        actor: DepositActor,
        declaration: InterestDeclaration,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            DepositAuditCommands.declaration(
                action,
                actor.actorId,
                declaration,
                refusalCode = code,
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
