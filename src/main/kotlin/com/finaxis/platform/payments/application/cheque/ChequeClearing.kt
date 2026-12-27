package com.finaxis.platform.payments.application.cheque

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.payments.application.ChequeAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.allocation.AllocationPlanner
import com.finaxis.platform.payments.application.allocation.AllocationRequest
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptAllocating
import com.finaxis.platform.payments.application.receipt.ReceiptEntry
import com.finaxis.platform.payments.application.receipt.ReceiptFact
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.suspense.SuspenseKeeping
import com.finaxis.platform.payments.application.treasury.TransferFacts
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.ReceiptSplit
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** The two accounts of a cheque: where it waits, and the bank account it is paid into. */
data class ChequeAccounts(
    val clearing: SettlementAccount,
    val bank: SettlementAccount,
)

/** Moves the money of a cheque from where it waits into the bank, through money in transit. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ChequeMoney(
    private val posting: ReceiptPosting,
    private val accounts: SettlementAccountStore,
    private val mappingSets: AccountMappingSets,
) {
    /** The accounts of a cheque that was stored. */
    fun accountsOf(held: HeldCheque): ChequeAccounts {
        val organisation = held.cheque.organisationId
        val clearing = checkNotNull(held.receipt.settlementAccountId)
        return ChequeAccounts(
            clearing = checkNotNull(accounts.find(organisation, clearing)),
            bank = checkNotNull(accounts.find(organisation, held.cheque.settlementAccountId)),
        )
    }

    /**
     * Requires that a cheque can be taken into [accounts] on [today]: its receipt clears where
     * every other one does, and it can clear.
     */
    fun requireReceivable(
        accounts: ChequeAccounts,
        today: LocalDate,
    ) {
        posting.requireClearing(accounts.clearing.organisationId, accounts.clearing.mappingSetId)
        requireClearable(accounts, today)
    }

    /**
     * Requires that a cheque of [accounts] can clear on [today]: both ways need a posting rule,
     * and what leaves one account has to be what reaches the other.
     */
    fun requireClearable(
        accounts: ChequeAccounts,
        today: LocalDate,
    ) {
        val organisation = accounts.bank.organisationId
        listOf(
            accounts.clearing to PaymentPostingEvent.TRANSFER_SENT,
            accounts.bank to PaymentPostingEvent.TRANSFER_RECEIVED,
        ).forEach { (account, event) ->
            mappingSets.requireCovers(
                organisationId = organisation,
                mappingSetId = account.mappingSetId,
                eventCodes = setOf(event.name),
                productClass = null,
                date = today,
            )
        }
        if (transitOf(accounts.clearing) != transitOf(accounts.bank)) {
            conflict(
                PaymentErrors.TRANSIT_NOT_MAPPED,
                "The mapping sets of the two accounts map TRANSIT to different accounts.",
            )
        }
    }

    /** Posts both steps and returns the journal that put the money in the bank. */
    fun move(
        held: HeldCheque,
        accounts: ChequeAccounts,
        actorId: UUID,
    ): UUID {
        val branch = held.receipt.branchId
        post(
            held,
            accounts.clearing,
            PaymentPostingEvent.TRANSFER_SENT,
            "sent",
            listOf(
                ReceiptFact(TransferFacts.SENT, branch, accounts.clearing.code),
                ReceiptFact(TransferFacts.TRANSIT_IN, branch),
            ),
            actorId,
        )
        return post(
            held,
            accounts.bank,
            PaymentPostingEvent.TRANSFER_RECEIVED,
            "received",
            listOf(
                ReceiptFact(TransferFacts.TRANSIT_OUT, branch),
                ReceiptFact(TransferFacts.RECEIVED, branch, accounts.bank.code),
            ),
            actorId,
        )
    }

    @Suppress("LongParameterList") // What one entry of the ledger needs.
    private fun post(
        held: HeldCheque,
        account: SettlementAccount,
        event: PaymentPostingEvent,
        step: String,
        facts: List<ReceiptFact>,
        actorId: UUID,
    ): UUID =
        posting
            .post(
                ReceiptEntry(
                    organisationId = held.cheque.organisationId,
                    actorId = actorId,
                    branchId = held.receipt.branchId,
                    event = event,
                    mappingSetId = account.mappingSetId,
                    sourceId = held.cheque.id,
                    key = "cheque:${held.cheque.id}:$step",
                    amount = held.receipt.amount,
                    currencyCode = held.receipt.currencyCode,
                    facts = facts,
                    narrative = "Cheque of receipt ${held.receipt.number} cleared",
                ),
            ).journalEntryId

    private fun transitOf(account: SettlementAccount): UUID? =
        mappingSets.accountOf(account.organisationId, account.mappingSetId, AccountRole.TRANSIT)
}

/**
 * Clears a member's cheque (#580, ADR 0067 M12): the money goes into the bank account, and only
 * then does it pay what the member owes. It judges no permission and takes no lock; its callers,
 * the route and the matching of statements, did both.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // Each is used directly.
class ChequeClearing(
    private val money: ChequeMoney,
    private val planner: AllocationPlanner,
    private val allocating: ReceiptAllocating,
    private val suspense: SuspenseKeeping,
    private val posting: ReceiptPosting,
    private val receipts: ReceiptStore,
    private val cheques: ChequeStore,
    private val auditService: AuditService,
) {
    /**
     * Clears [held] on [today], for a bank that took it on [clearedOn]. The money goes to
     * suspense when [credit] is false or the member has left.
     */
    fun clear(
        held: HeldCheque,
        today: LocalDate,
        clearedOn: LocalDate,
        credit: Boolean,
        actorId: UUID,
    ): Cheque {
        val accounts = money.accountsOf(held)
        money.requireClearable(accounts, today)
        return actingFor(held.cheque.organisationId, actorId, held.receipt.branchId) {
            val journalId = money.move(held, accounts, actorId)
            val banked =
                receipts.moveToBank(held.receipt, accounts.bank.id, clearedOn, actorId)
            if (credit && held.standing != MemberStandingStatus.EXITED) {
                allocate(banked, today, actorId)
            } else {
                suspense.open(banked, today, actorId)
                receipts.toSuspense(banked, actorId)
            }
            val cleared =
                cheques.clear(held.cheque, ChequeSettlement(clearedOn, journalId), actorId)
            auditService.record(
                ChequeAuditCommands.act(PaymentAuditActions.CHEQUE_CLEAR, actorId, cleared),
            )
            cleared
        }
    }

    private fun allocate(
        receipt: Receipt,
        today: LocalDate,
        actorId: UUID,
    ) {
        val organisation = receipt.organisationId
        val memberId = checkNotNull(receipt.memberId)
        val plan =
            planner.plan(
                AllocationRequest(
                    query = ObligationQuery(organisation, memberId, today),
                    amount = receipt.amount,
                    currencyCode = receipt.currencyCode,
                    split = null,
                ),
            )
        val theirs = receipts.identify(receipt, memberId, ReceiptSplit.PRIORITY, actorId)
        allocating.carryOut(theirs, plan, actorId, posting.tenantSet(organisation))
    }
}
