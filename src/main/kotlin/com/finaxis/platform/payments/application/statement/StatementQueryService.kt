package com.finaxis.platform.payments.application.statement

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.StatementMatchStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Reads statement imports and their lines (#571). `statement.view`, tenant-wide: a line may name
 * the person who paid.
 */
@Service
class StatementQueryService(
    private val guard: PaymentPermissionGuard,
    private val statements: StatementStore,
) {
    /** A page of the tenant's imports, newest first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: PaymentActor,
        filter: StatementImportFilter,
        page: Int,
        size: Int,
    ): PaymentPage<StatementImport> {
        require(actor)
        requireValidPage(page, size)
        return statements.list(actor.organisationId, filter, page, size)
    }

    /** One import; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: PaymentActor,
        importId: UUID,
    ): StatementImport {
        require(actor)
        return find(actor, importId)
    }

    /** A page of the lines an import brought, in the order of the file. */
    @GatedRead
    @Transactional(readOnly = true)
    fun lines(
        actor: PaymentActor,
        importId: UUID,
        matchStatus: StatementMatchStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<StatementLine> {
        require(actor)
        requireValidPage(page, size)
        return statements.lines(find(actor, importId), matchStatus, page, size)
    }

    private fun find(
        actor: PaymentActor,
        importId: UUID,
    ): StatementImport =
        statements.find(actor.organisationId, importId) ?: throw ResourceNotFoundException()

    private fun require(actor: PaymentActor) {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.STATEMENT_VIEW,
        )
    }
}
