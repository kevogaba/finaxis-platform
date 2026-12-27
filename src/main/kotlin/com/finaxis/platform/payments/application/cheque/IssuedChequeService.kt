package com.finaxis.platform.payments.application.cheque

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.ChequeAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.payout.PayoutArrivals
import com.finaxis.platform.payments.application.payout.PayoutBatchChecks
import com.finaxis.platform.payments.application.payout.PayoutIssuing
import com.finaxis.platform.payments.application.payout.PayoutMembers
import com.finaxis.platform.payments.application.payout.PayoutReturns
import com.finaxis.platform.payments.application.payout.PayoutStore
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.ChequeDirection
import com.finaxis.platform.payments.domain.ChequeNumbers
import com.finaxis.platform.payments.domain.ChequeStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutFailureCode
import com.finaxis.platform.payments.domain.PayoutStatus
import com.finaxis.platform.payments.domain.SettlementAccountKind
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The cheques the society draws for approved payouts (#580, ADR 0067 M12). The money leaves the
 * bank account in the books when the cheque is handed over; until the bank pays it, it is what the
 * books and the statement differ by.
 *
 * Locks: the member, the settlement account, the payout, the cheque, then the business date.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // Each is used directly.
class IssuedChequeService(
    private val guard: PaymentPermissionGuard,
    private val cheques: ChequeStore,
    private val payouts: PayoutStore,
    private val accounts: SettlementAccountStore,
    private val checks: PayoutBatchChecks,
    private val issuing: PayoutIssuing,
    private val arrivals: PayoutArrivals,
    private val members: PayoutMembers,
    private val returns: PayoutReturns,
    private val auditService: AuditService,
) {
    /** Draws the cheque [number] of the bank account [accountId] for an approved payout. */
    fun draw(
        actor: PaymentActor,
        payoutId: UUID,
        accountId: UUID,
        number: String,
    ): Cheque {
        val leaf =
            ChequeNumbers.normalised(number)
                ?: invalid(
                    PaymentErrors.CHEQUE_NUMBER_INVALID,
                    "The number of a cheque is 1 to 20 letters and digits.",
                )
        val (payout, account) = lockForDrawing(actor, payoutId, accountId)
        requireBank(account, payout.currencyCode)
        if (payout.channel != PayoutChannel.CHEQUE || payout.status != PayoutStatus.APPROVED) {
            conflict(PaymentErrors.PAYOUT_STATE, "Only an APPROVED cheque payout is drawn.")
        }
        val today = checks.requirePostable(account)
        actingFor(actor.organisationId, actor.actorId, account.branchId) {
            issuing.issue(account, payoutId, actor.actorId)
        }
        val cheque =
            try {
                cheques.insertIssued(payout, account.id, leaf, today, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = PaymentErrors.CHEQUE_NUMBER_USED,
                    safeDetail = "This cheque of the account was used before.",
                    cause = ex,
                )
            }
        audit(PaymentAuditActions.CHEQUE_DRAW, actor, cheque)
        return cheque
    }

    private fun lockForDrawing(
        actor: PaymentActor,
        payoutId: UUID,
        accountId: UUID,
    ): Pair<Payout, SettlementAccount> {
        val visibility = visibility(actor, PaymentPermissions.PAYOUT_PREPARE)
        val organisation = actor.organisationId
        val seen = payouts.find(organisation, payoutId)
        if (seen == null || !visibility.covers(seen.branchId)) throw unseen(visibility)
        val account =
            accounts
                .find(organisation, accountId, forUpdate = true)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        return checkNotNull(payouts.find(organisation, payoutId, forUpdate = true)) to account
    }

    /** Records that the bank paid the cheque, which confirms its payout. */
    fun present(
        actor: PaymentActor,
        chequeId: UUID,
    ): Cheque {
        val seen = find(actor, chequeId, PaymentPermissions.PAYOUT_PREPARE)
        requireIssued(seen)
        arrivals.arrived(
            actor.organisationId,
            checkNotNull(seen.payoutId),
            seen.number,
            actor.actorId,
        )
        val after = checkNotNull(cheques.find(actor.organisationId, chequeId))
        if (after.status != ChequeStatus.PRESENTED) requireIssued(after)
        return after
    }

    /**
     * Stops a cheque the bank has not paid. What was posted when it was drawn is reversed and the
     * product takes the money back. The ledger refuses the person who drew it.
     */
    fun cancel(
        actor: PaymentActor,
        chequeId: UUID,
    ): Cheque {
        val seen = find(actor, chequeId, PaymentPermissions.PAYOUT_APPROVE)
        requireIssued(seen)
        members.hold(actor.organisationId, checkNotNull(seen.subject.memberId))
        val payout = lockPayout(seen)
        val cheque =
            checkNotNull(cheques.find(actor.organisationId, chequeId, forUpdate = true))
        requireIssued(cheque)
        val today = checks.openDay(actor.organisationId)
        val failed = payouts.markFailed(payout, PayoutFailureCode.NOT_SENT, actor.actorId)
        val journalId = returns.reverseIssue(failed, actor.actorId)
        returns.toSource(failed, actor.actorId)
        val cancelled = cheques.cancel(cheque, ChequeSettlement(today, journalId), actor.actorId)
        audit(PaymentAuditActions.CHEQUE_CANCEL, actor, cancelled)
        return cancelled
    }

    private fun lockPayout(cheque: Cheque): Payout =
        checkNotNull(
            payouts.find(
                cheque.organisationId,
                checkNotNull(cheque.payoutId),
                forUpdate = true,
            ),
        )

    private fun find(
        actor: PaymentActor,
        chequeId: UUID,
        permission: String,
    ): Cheque {
        val visibility = visibility(actor, permission)
        return cheques
            .find(actor.organisationId, chequeId)
            ?.takeIf { visibility.covers(it.subject.branchId) }
            ?: throw unseen(visibility)
    }

    private fun requireIssued(cheque: Cheque) {
        if (cheque.direction != ChequeDirection.OUT || cheque.status != ChequeStatus.ISSUED) {
            conflict(PaymentErrors.CHEQUE_STATE, "The cheque is ${cheque.status}.")
        }
    }

    private fun requireBank(
        account: SettlementAccount,
        currencyCode: String,
    ) {
        if (account.kind != SettlementAccountKind.BANK ||
            account.ledger.currencyCode != currencyCode
        ) {
            invalid(
                PaymentErrors.CHEQUE_ACCOUNT_INVALID,
                "A cheque is drawn on a bank account in the currency of the payout.",
            )
        }
        if (account.status != SettlementAccountStatus.APPROVED) {
            conflict(PaymentErrors.SETTLEMENT_NOT_APPROVED, "The account is not in use.")
        }
    }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: PaymentActor,
        cheque: Cheque,
    ) = auditService.record(ChequeAuditCommands.act(action, actor.actorId, cheque))
}
