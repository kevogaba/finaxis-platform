package com.finaxis.platform.payments.application.treasury

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.CashTransferSwitch
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.TreasuryAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A transfer that waits, and where its money would leave. */
private data class Waiting(
    val transfer: TreasuryTransfer,
    val from: EndPlace,
)

/**
 * Asking for money to move between a vault, a bank and a float, and deciding it (#576, ADR 0067
 * M10; SASRA 11.5.2). One person asks and another approves, within their own authority limit,
 * unless the tenant switched the second person off (ADR 0066). Nothing moves until it is sent
 * ([TreasuryTransferMoving]). Every act is authorised at the branch of the source.
 *
 * Locks: the transfer, the settlement accounts, the business date.
 */
@Service
@Transactional
@Suppress("LongParameterList") // Each is used directly.
class TreasuryTransferService(
    private val guard: PaymentPermissionGuard,
    private val transfers: TreasuryTransferStore,
    private val ends: TreasuryEnds,
    private val limits: AuthorityLimits,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: CashTransferSwitch,
    private val auditService: AuditService,
) {
    /** Asks to move money. */
    fun request(
        actor: PaymentActor,
        transfer: NewTreasuryTransfer,
    ): TreasuryTransfer {
        val organisation = actor.organisationId
        val visibility = visibility(actor, PaymentPermissions.TRANSFER_REQUEST)
        val from =
            ends.find(organisation, transfer.from)?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        ends.find(organisation, transfer.to) ?: throw unseen(visibility)
        transfer.reason?.let(::requirePaymentReason)
        ends.requireUsable(organisation, transfer)
        if (transfer.expectedOn < ends.openDay(organisation)) {
            invalid(
                PaymentErrors.TRANSFER_INVALID,
                "The day it should arrive is the business date or later.",
            )
        }
        val pending = transfers.insert(organisation, transfer, actor.actorId)
        audit(PaymentAuditActions.TREASURY_REQUEST, actor, Waiting(pending, from))
        return pending
    }

    /** Approves a transfer, which may then be sent. */
    fun approve(
        actor: PaymentActor,
        transferId: UUID,
    ): TreasuryTransfer {
        val act = PaymentAuditActions.TREASURY_APPROVE
        val waiting = lockPending(actor, transferId, PaymentPermissions.TRANSFER_APPROVE)
        val (pending, from) = waiting
        if (pending.requestedBy == actor.actorId &&
            switches.requiresSecondPerson(actor.organisationId, secondPerson)
        ) {
            deny(act, actor, waiting, SELF_DECISION)
        }
        ends.requireUsable(
            actor.organisationId,
            pending.run {
                NewTreasuryTransfer(this.from, to, amount, expectedOn, requestReason)
            },
        )
        val authority =
            limits.check(
                AuthorityLimitQuery(
                    organisationId = actor.organisationId,
                    actorId = actor.actorId,
                    branchId = from.branchId,
                    operationClass = AuthorityOperationClass.CASH_TRANSFER,
                    amount = pending.amount,
                    currencyCode = pending.currencyCode,
                ),
            )
        if (authority == AuthorityLimitOutcome.OVER) deny(act, actor, waiting, OVER_LIMIT)
        return decided(act, actor, waiting, CashTransferStatus.APPROVED, null)
    }

    /** Rejects a transfer with a reason; never the person who asked, who withdraws. */
    fun reject(
        actor: PaymentActor,
        transferId: UUID,
        reason: String?,
    ): TreasuryTransfer {
        val act = PaymentAuditActions.TREASURY_REJECT
        val waiting = lockPending(actor, transferId, PaymentPermissions.TRANSFER_APPROVE)
        val stated = requirePaymentReason(reason)
        if (waiting.transfer.requestedBy == actor.actorId) {
            deny(act, actor, waiting, SELF_DECISION)
        }
        return decided(act, actor, waiting, CashTransferStatus.REJECTED, stated)
    }

    /** Takes a transfer back for the person who asked. */
    fun withdraw(
        actor: PaymentActor,
        transferId: UUID,
    ): TreasuryTransfer {
        val act = PaymentAuditActions.TREASURY_WITHDRAW
        val waiting = lockPending(actor, transferId, PaymentPermissions.TRANSFER_REQUEST)
        if (waiting.transfer.requestedBy != actor.actorId) {
            deny(act, actor, waiting, NOT_REQUESTER)
        }
        return decided(act, actor, waiting, CashTransferStatus.WITHDRAWN, null)
    }

    private fun decided(
        action: String,
        actor: PaymentActor,
        waiting: Waiting,
        to: CashTransferStatus,
        reason: String?,
    ): TreasuryTransfer {
        val after = transfers.decide(waiting.transfer, to, actor.actorId, reason)
        audit(action, actor, waiting.copy(transfer = after))
        return after
    }

    private fun lockPending(
        actor: PaymentActor,
        transferId: UUID,
        permission: String,
    ): Waiting {
        val organisation = actor.organisationId
        val visibility = visibility(actor, permission)
        val transfer =
            transfers.find(organisation, transferId, forUpdate = true) ?: throw unseen(visibility)
        val from = checkNotNull(ends.find(organisation, transfer.from))
        if (!visibility.covers(from.branchId)) throw unseen(visibility)
        if (transfer.status != CashTransferStatus.PENDING) {
            conflict(PaymentErrors.TRANSFER_NOT_PENDING, "The transfer is not pending.")
        }
        return Waiting(transfer, from)
    }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: PaymentActor,
        waiting: Waiting,
    ) = auditService.record(
        TreasuryAuditCommands.transfer(
            action,
            actor.actorId,
            waiting.from.branchId,
            waiting.transfer,
        ),
    )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        waiting: Waiting,
        refusal: Pair<String, String>,
    ): Nothing {
        val (code, detail) = refusal
        auditService.recordIndependently(
            TreasuryAuditCommands.transfer(
                action,
                actor.actorId,
                waiting.from.branchId,
                waiting.transfer,
                refusalCode = code,
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private companion object {
        val SELF_DECISION =
            PaymentErrors.TRANSFER_SELF_DECISION to
                "The person who asked may not decide this transfer."
        val NOT_REQUESTER =
            PaymentErrors.TRANSFER_NOT_REQUESTER to
                "Only the person who asked may withdraw this transfer."
        val OVER_LIMIT =
            PaymentErrors.AUTHORITY_LIMIT to
                "The amount is above your authority limit for this act."
    }
}
