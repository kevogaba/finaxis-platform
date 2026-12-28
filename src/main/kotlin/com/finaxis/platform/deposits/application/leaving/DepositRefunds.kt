package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DecidedMovement
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.DepositClearing
import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.application.account.DepositRemovals
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.LeavingAmounts
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberExits
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Sends what a leaving member held to them, or to their nominees (#600, ADR 0068 N11): the whole
 * balance leaves the account in one posting, and each person gets a payout of their own.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // What one refund reads and writes.
class DepositRefunds(
    private val versions: DepositProductVersionStore,
    private val clearing: DepositClearing,
    private val removals: DepositRemovals,
    private val refunds: DepositRefundStore,
    private val exits: MemberExits,
    private val dispatcher: PayoutDispatcher,
    private val auditService: AuditService,
) {
    /** Sends the balance of the locked [account], which is above zero, on for [exit]. */
    fun send(
        exit: MemberExitFacts,
        account: DepositAccount,
        today: LocalDate,
        actorId: UUID,
    ) {
        val event = FamilyPolicy.of(account.family).refundEvent
        requireCleared(account, event, today)
        val recipients = recipients(exit, account)
        val movement =
            removals.remove(
                account,
                DecidedMovement(
                    type = DepositMovementType.REFUND,
                    event = event,
                    amount = account.ledgerBalance,
                    reference = DepositReferences.leaving(exit.exitId),
                    today = today,
                    actorId = actorId,
                ),
            )
        recipients.forEach { (nomineeId, amount) ->
            val refund =
                refunds.insert(
                    NewDepositRefund(
                        account = account,
                        memberExitId = exit.exitId,
                        nomineeId = nomineeId,
                        movementId = movement.id,
                        amount = amount,
                        actorId = actorId,
                    ),
                )
            dispatch(refund, movement.journalEntryId, actorId)
            audit(DepositAuditActions.REFUND_SEND, refund, actorId)
        }
    }

    /** Sends the locked [refund] of the closed [account], which is owed, once more. */
    fun sendAgain(
        account: DepositAccount,
        refund: DepositRefund,
        today: LocalDate,
        actorId: UUID,
    ): DepositRefund {
        requireCleared(account, DepositPostingEvent.REFUND_PAYOUT, today)
        val sent = refunds.sendAgain(refund, actorId)
        val receipt =
            removals.postOnly(
                account,
                DecidedMovement(
                    type = DepositMovementType.REFUND,
                    event = DepositPostingEvent.REFUND_PAYOUT,
                    amount = sent.amount,
                    reference = DepositReferences.refund(sent.id, sent.attempt),
                    today = today,
                    actorId = actorId,
                ),
            )
        dispatch(sent, receipt.journalEntryId, actorId)
        audit(DepositAuditActions.REFUND_RESEND, sent, actorId)
        return sent
    }

    private fun recipients(
        exit: MemberExitFacts,
        account: DepositAccount,
    ): List<Pair<UUID?, BigDecimal>> {
        if (exit.kind != MemberExitKind.DECEASED) return listOf(null to account.ledgerBalance)
        val nominees =
            exits
                .nominees(
                    exit.organisationId,
                    exit.memberId,
                ).map { it.relatedPartyId to it.percent }
        if (!LeavingAmounts.isWhole(nominees.map { it.second })) {
            conflict(
                LeavingErrors.NOMINEES_INCOMPLETE,
                "The nominees of the member do not share out the whole.",
            )
        }
        return LeavingAmounts
            .shareOut(account.ledgerBalance, nominees, account.currencyCode)
            .map { it.relatedPartyId to it.amount }
    }

    private fun requireCleared(
        account: DepositAccount,
        event: DepositPostingEvent,
        today: LocalDate,
    ) {
        val version =
            versions.inForce(
                FamilyScope(account.organisationId, account.family),
                account.depositProductId,
                today,
            ) ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
        if (!clearing.givesToPayouts(version, event, today)) {
            conflict(
                DepositAccountErrors.NOT_CLEARED_BY_PAYOUTS,
                "The product must send refunds to the payouts clearing account.",
            )
        }
    }

    private fun dispatch(
        refund: DepositRefund,
        journalEntryId: UUID,
        actorId: UUID,
    ) = dispatcher.dispatch(
        PayoutRequest(
            organisationId = refund.organisationId,
            actorId = actorId,
            sourceModule = DepositLedgerPosting.SOURCE_MODULE,
            sourceReference = DepositReferences.refund(refund.id, refund.attempt),
            memberId = refund.memberId,
            branchId = refund.branchId,
            amount = refund.amount,
            currencyCode = refund.currencyCode,
            channel = null,
            sourceJournalId = journalEntryId,
            nomineeId = refund.nomineeId,
        ),
    )

    private fun audit(
        action: String,
        refund: DepositRefund,
        actorId: UUID,
    ) = auditService.record(DepositAuditCommands.refund(action, actorId, refund))
}

/**
 * Owes a refund again when its payout never arrived. The account is closed and stays so: the money
 * is a payable of the member until it is sent once more.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class RefundReturns(
    private val refunds: DepositRefundStore,
    private val accounts: DepositAccountStore,
    private val removals: DepositRemovals,
    private val auditService: AuditService,
) {
    /** Takes back [payout], which was of the refund [refundId]. */
    fun returned(
        payout: ReturnedPayout,
        refundId: UUID,
        today: LocalDate,
    ) {
        val refund = checkNotNull(refunds.lock(payout.organisationId, refundId))
        val account =
            checkNotNull(
                accounts.lock(
                    FamilyScope(refund.organisationId, refund.family),
                    refund.depositAccountId,
                ),
            )
        removals.postOnly(
            account,
            DecidedMovement(
                type = DepositMovementType.REFUND,
                event = DepositPostingEvent.REFUND_RETURNED,
                amount = refund.amount,
                reference = payout.sourceReference,
                today = today,
                actorId = payout.actorId,
            ),
        )
        val owed = refunds.owe(refund, payout.actorId)
        auditService.record(
            DepositAuditCommands.refund(DepositAuditActions.REFUND_RETURN, payout.actorId, owed),
        )
    }
}
