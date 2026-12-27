package com.finaxis.platform.payments.application.settlement

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentChangeRecorder
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.SettlementAccountSwitch
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The acts that end a settlement account's `PENDING` state (#568). They run in the transaction of
 * [SettlementAccountService], which has checked the permission.
 */
@Component
class SettlementAccountDecisions(
    private val accounts: SettlementAccountStore,
    private val checks: SettlementAccountChecks,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: SettlementAccountSwitch,
    private val auditService: AuditService,
    private val changes: PaymentChangeRecorder,
) {
    /**
     * Approves [accountId] once everything it was proposed on still holds. The proposer may only
     * while the tenant has switched the second person off (ADR 0066), which the audit row then
     * says.
     */
    fun approve(
        actor: PaymentActor,
        accountId: UUID,
    ): SettlementAccount {
        val organisation = actor.organisationId
        val pending = lockPending(actor, accountId)
        if (pending.proposedBy == actor.actorId &&
            switches.requiresSecondPerson(organisation, secondPerson)
        ) {
            denySelfDecision(PaymentAuditActions.SETTLEMENT_APPROVE, actor, pending)
        }
        checks.requireActiveBranch(organisation, pending.branchId)
        checks.requireSettings(organisation, pending.settings, pending.ledger.currencyCode)
        // An approved set never changes, so this refuses only one that was retired meanwhile.
        check(checks.ledgerOf(organisation, pending.mappingSetId) == pending.ledger) {
            "The mapping set settles through another account than the proposal."
        }
        if (pending.settings.statementExpected) checks.requireOpenDay(organisation)
        return decide(actor, pending, SettlementAccountStatus.APPROVED)
    }

    /**
     * Rejects [accountId] with a reason. Never the proposer, whatever the tenant's switch says:
     * they withdraw.
     */
    fun reject(
        actor: PaymentActor,
        accountId: UUID,
        reason: String?,
    ): SettlementAccount {
        val stated = requirePaymentReason(reason)
        val pending = lockPending(actor, accountId)
        if (pending.proposedBy == actor.actorId) {
            denySelfDecision(PaymentAuditActions.SETTLEMENT_REJECT, actor, pending)
        }
        return decide(actor, pending, SettlementAccountStatus.REJECTED, stated)
    }

    /** Withdraws [accountId] for its proposer. */
    fun withdraw(
        actor: PaymentActor,
        accountId: UUID,
    ): SettlementAccount {
        val pending = lockPending(actor, accountId)
        if (pending.proposedBy != actor.actorId) {
            deny(
                PaymentAuditActions.SETTLEMENT_WITHDRAW,
                actor,
                pending,
                PaymentErrors.SETTLEMENT_NOT_PROPOSER,
                "Only the proposer may withdraw this settlement account.",
            )
        }
        return decide(actor, pending, SettlementAccountStatus.WITHDRAWN)
    }

    private fun lockPending(
        actor: PaymentActor,
        accountId: UUID,
    ): SettlementAccount {
        val account =
            accounts.find(actor.organisationId, accountId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (account.status != SettlementAccountStatus.PENDING) {
            conflict(
                PaymentErrors.SETTLEMENT_NOT_PENDING,
                "The settlement account is not pending.",
            )
        }
        return account
    }

    private fun decide(
        actor: PaymentActor,
        pending: SettlementAccount,
        to: SettlementAccountStatus,
        reason: String? = null,
    ): SettlementAccount {
        val from =
            if (to == SettlementAccountStatus.APPROVED) {
                checks.today(actor.organisationId)
            } else {
                null
            }
        val after = accounts.decide(pending, to, actor.actorId, reason, from)
        changes.settlementDecided(actor.actorId, after)
        return after
    }

    private fun denySelfDecision(
        action: String,
        actor: PaymentActor,
        account: SettlementAccount,
    ): Nothing =
        deny(
            action,
            actor,
            account,
            PaymentErrors.SETTLEMENT_SELF_DECISION,
            "The proposer may not decide this settlement account.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        account: SettlementAccount,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            PaymentAuditCommands.settlement(action, actor.actorId, account, code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
