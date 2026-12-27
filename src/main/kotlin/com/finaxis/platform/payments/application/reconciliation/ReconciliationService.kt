package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.accounting.LedgerAccountActivity
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.ReconciliationAuditCommands
import com.finaxis.platform.payments.application.ReconciliationSwitch
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.ReconciliationStatus
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Says who had a part in what an exception is about (#579, ADR 0067 M13). */
@Component
class ReconciliationIndependence(
    private val exceptions: ReconciliationStore,
    private val comparison: StatementComparison,
    private val activity: LedgerAccountActivity,
    private val switches: MakerCheckerSwitches,
    private val independent: ReconciliationSwitch,
) {
    /**
     * Whether [actorId] had a part in the money or in the [record] they say it is, imported the
     * statement, or posted to the account since it was last reconciled.
     */
    fun isInvolved(
        account: SettlementAccount,
        exception: ReconciliationException,
        record: Reconciled?,
        actorId: UUID,
    ): Boolean =
        actorId in exceptions.peopleIn(exception, record) ||
            actorId in
            activity.postersOf(
                exception.organisationId,
                account.ledger.glAccountId,
                comparison.lastReconciledDay(exception),
            )

    /** Whether the tenant asks for somebody who was not involved. */
    fun isRequired(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, independent)
}

/**
 * Settles what a statement and the books do not agree on (#579, ADR 0067 M13). One person does,
 * who had no part in the money unless the tenant switched that off. It joins the route's posting
 * transaction.
 *
 * Locks: the exception, the statement line, then a payout's batch and the payout.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ReconciliationService(
    private val guard: PaymentPermissionGuard,
    private val exceptions: ReconciliationStore,
    private val accounts: SettlementAccountStore,
    private val settling: ReconciliationSettling,
    private val independence: ReconciliationIndependence,
    private val auditService: AuditService,
) {
    /** Settles the open exception as [command] says, once that is proven. */
    fun resolve(
        actor: PaymentActor,
        exceptionId: UUID,
        command: ResolveException,
    ): ReconciliationException {
        val organisation = actor.organisationId
        guard.requireTenantPermission(
            actor.actorId,
            organisation,
            PaymentPermissions.RECONCILIATION_RESOLVE,
        )
        val note = requirePaymentReason(command.note)
        val exception =
            exceptions.find(organisation, exceptionId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (exception.status != ReconciliationStatus.OPEN) {
            conflict(PaymentErrors.RECONCILIATION_SETTLED, "The exception was settled already.")
        }
        settling.requireFitting(exception, command)
        val account =
            checkNotNull(accounts.find(organisation, exception.subject.settlementAccountId))
        val involved = independence.isInvolved(account, exception, command.record, actor.actorId)
        if (involved && independence.isRequired(organisation)) deny(actor, exception)
        settling.carryOut(account, exception, command, actor.actorId)
        val settled =
            settle(
                exception,
                ExceptionSettlement(
                    resolution = command.resolution,
                    by = actor.actorId,
                    journalId = command.journalId,
                    note = note,
                    independenceWaived = involved,
                ),
            )
        auditService.record(ReconciliationAuditCommands.resolution(ACTION, actor.actorId, settled))
        return settled
    }

    private fun settle(
        exception: ReconciliationException,
        settlement: ExceptionSettlement,
    ): ReconciliationException =
        try {
            exceptions.settle(exception, settlement)
        } catch (ex: DuplicateKeyException) {
            throw ConflictException(
                code = PaymentErrors.RECONCILIATION_JOURNAL_MISMATCH,
                safeDetail = "The journal settled another exception already.",
                cause = ex,
            )
        }

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        actor: PaymentActor,
        exception: ReconciliationException,
    ): Nothing {
        val code = PaymentErrors.RECONCILIATION_NOT_INDEPENDENT
        auditService.recordIndependently(
            ReconciliationAuditCommands.resolution(ACTION, actor.actorId, exception, code),
        )
        throw ForbiddenOperationException(
            code = code,
            safeDetail = "Somebody who had no part in this money has to settle it.",
        )
    }

    private companion object {
        const val ACTION = PaymentAuditActions.RECONCILIATION_RESOLVE
    }
}
