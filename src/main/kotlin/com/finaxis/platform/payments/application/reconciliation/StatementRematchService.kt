package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.application.statement.StatementStore
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.StatementImportStatus
import com.finaxis.platform.payments.domain.StatementMatchingRequested
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Lets a person have the lines that still wait matched again (#579), once the transfer they wait
 * for was received or the business day opened. The nightly run asks too, but may find the day
 * closed.
 */
@Service
class StatementRematchService(
    private val guard: PaymentPermissionGuard,
    private val statements: StatementStore,
    private val accounts: SettlementAccountStore,
    private val comparison: StatementComparison,
    private val events: TransitionEventPublisher,
    private val auditService: AuditService,
) {
    /** Queues another matching of the statement. */
    @Transactional
    fun request(
        actor: PaymentActor,
        importId: UUID,
    ): StatementImport {
        val organisation = actor.organisationId
        guard.requireTenantPermission(
            actor.actorId,
            organisation,
            PaymentPermissions.STATEMENT_IMPORT,
        )
        val import =
            statements.find(organisation, importId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (import.status != StatementImportStatus.PARSED) {
            conflict(
                PaymentErrors.STATEMENT_NOT_WAITING,
                "No line of this statement waits to be matched.",
            )
        }
        val version = comparison.reopen(organisation, importId)
        events.publish(StatementMatchingRequested(organisation, importId, version))
        auditService.record(
            PaymentAuditCommands.statement(
                PaymentAuditActions.STATEMENT_MATCH,
                actor.actorId,
                checkNotNull(accounts.find(organisation, import.settlementAccountId)),
                import,
            ),
        )
        return checkNotNull(statements.find(organisation, importId))
    }
}
