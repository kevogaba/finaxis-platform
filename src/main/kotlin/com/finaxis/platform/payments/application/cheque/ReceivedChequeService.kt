package com.finaxis.platform.payments.application.cheque

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.ChequeAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.Booking
import com.finaxis.platform.payments.application.receipt.IncomingMoney
import com.finaxis.platform.payments.application.receipt.ReceiptBooking
import com.finaxis.platform.payments.application.receipt.ReceiptChecks
import com.finaxis.platform.payments.application.receipt.ReceiptFact
import com.finaxis.platform.payments.application.receipt.ReceiptPlace
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.domain.ChequeBounceReason
import com.finaxis.platform.payments.domain.ChequeNumbers
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.SettlementAccountKind
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A cheque a member hands in. Its drawer is personal data: [toString] shows none of it. */
data class ReceiveCheque(
    /** Where it waits until it clears. */
    val clearingAccountId: UUID,
    /** The bank account it is paid into. */
    val bankAccountId: UUID,
    val memberId: UUID,
    val amount: BigDecimal,
    val number: String,
    val bankCode: String,
    val chequeDate: LocalDate,
    val drawer: String?,
) {
    override fun toString(): String = "ReceiveCheque(memberId=$memberId)"
}

/**
 * Takes in the cheques members pay with (#580, ADR 0067 M12). The receipt is there at once and its
 * money pays nothing until the bank has it. Everything is posted in one posting transaction, which
 * the route opens, and is authorised at the branch that took the cheque.
 *
 * Locks: the member, the receipt, the cheque, then the business date and what products lock.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
class ReceivedChequeService(
    private val guard: PaymentPermissionGuard,
    private val held: ReceivedCheques,
    private val checks: ReceiptChecks,
    private val booking: ReceiptBooking,
    private val clearing: ChequeClearing,
    private val money: ChequeMoney,
    private val cheques: ChequeStore,
) {
    /**
     * Records a cheque. A repeat with the same bank, number and member answers with the first,
     * unless that one bounced: a member may hand the same cheque in again.
     */
    fun receive(
        actor: PaymentActor,
        command: ReceiveCheque,
    ): Cheque {
        val accounts = accountsFor(actor, command)
        val incoming = moneyOf(actor, command, accounts.clearing)
        val facts = factsOf(command)
        val standing = checks.holdMember(actor, command.memberId)
        replayOf(incoming, facts)?.let { return it }
        checks.requireStaying(standing)
        requireUsable(accounts)
        val today = checks.openDay(actor.organisationId)
        if (facts.chequeDate > today || facts.chequeDate < EARLIEST) {
            invalid(PaymentErrors.CHEQUE_DATE, "The date of a cheque is not after today.")
        }
        money.requireReceivable(accounts, today)
        val receipt =
            booking
                .book(
                    incoming,
                    plan = null,
                    Booking(
                        channel = ReceiptChannel.CHEQUE,
                        businessDate = today,
                        valueDate = today,
                        payerReference = null,
                        event = PaymentPostingEvent.RECEIPT_RECORDED,
                        mappingSetId = accounts.clearing.mappingSetId,
                        facts =
                            listOf(
                                ReceiptFact(ReceiptBooking.RECEIVED, accounts.clearing.branchId),
                            ),
                        note = ", a cheque",
                        uncleared = true,
                    ),
                ).receipt
        return cheques.insertReceived(receipt, facts, actor.actorId)
    }

    /** Records that the bank has the money of a cheque, which then pays what the member owes. */
    fun clear(
        actor: PaymentActor,
        chequeId: UUID,
    ): Cheque {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.RECEIPT_RECORD,
            )
        val cheque = held.lock(actor, chequeId, visibility)
        val today = checks.openDay(actor.organisationId)
        return clearing.clear(cheque, today, today, credit = true, actor.actorId)
    }

    private fun accountsFor(
        actor: PaymentActor,
        command: ReceiveCheque,
    ) = ChequeAccounts(
        clearing = checks.accountFor(actor, command.clearingAccountId),
        bank = checks.accountFor(actor, command.bankAccountId),
    )

    private fun requireUsable(accounts: ChequeAccounts) {
        val (clearing, bank) = accounts
        if (listOf(clearing, bank).any { it.status != SettlementAccountStatus.APPROVED }) {
            conflict(PaymentErrors.SETTLEMENT_NOT_APPROVED, "An account is not in use.")
        }
        val fits =
            clearing.kind == SettlementAccountKind.CHEQUE_CLEARING &&
                bank.kind == SettlementAccountKind.BANK &&
                clearing.branchId == bank.branchId &&
                clearing.ledger.currencyCode == bank.ledger.currencyCode
        if (!fits) {
            invalid(
                PaymentErrors.CHEQUE_ACCOUNT_INVALID,
                "A cheque waits in a cheque clearing account for a bank account of its branch.",
            )
        }
    }

    private fun moneyOf(
        actor: PaymentActor,
        command: ReceiveCheque,
        account: SettlementAccount,
    ): IncomingMoney {
        val currency = account.ledger.currencyCode
        return IncomingMoney(
            actor = actor,
            memberId = command.memberId,
            branchId = account.branchId,
            place = ReceiptPlace(settlementAccountId = account.id),
            amount = checks.amount(command.amount, currency),
            currencyCode = currency,
            reference =
                "CHEQUE:${code(command.bankCode)}:${code(command.number)}:" +
                    command.memberId.toString().uppercase(),
            split = null,
        )
    }

    private fun factsOf(command: ReceiveCheque): ReceivedChequeFacts {
        val drawer = command.drawer?.trim()
        if (drawer != null && (drawer.isEmpty() || drawer.length > MAX_DRAWER)) {
            invalid(PaymentErrors.CHEQUE_DRAWER, "A drawer is 1 to $MAX_DRAWER characters.")
        }
        return ReceivedChequeFacts(
            settlementAccountId = command.bankAccountId,
            number = code(command.number),
            bankCode = code(command.bankCode),
            chequeDate = command.chequeDate,
            drawer = drawer,
        )
    }

    private fun code(text: String): String =
        ChequeNumbers.normalised(text)
            ?: invalid(
                PaymentErrors.CHEQUE_NUMBER_INVALID,
                "The number of a cheque and the code of a bank are 1 to 20 letters and digits.",
            )

    private fun replayOf(
        incoming: IncomingMoney,
        facts: ReceivedChequeFacts,
    ): Cheque? {
        val known =
            cheques.findReceived(incoming.actor.organisationId, incoming.reference) ?: return null
        val same =
            known.subject.amount.compareTo(incoming.amount) == 0 &&
                known.subject.branchId == incoming.branchId &&
                known.settlementAccountId == facts.settlementAccountId &&
                known.chequeDate == facts.chequeDate
        if (!same) {
            conflict(
                PaymentErrors.RECEIPT_CONFLICT,
                "This cheque was recorded before, with other facts.",
            )
        }
        return known
    }

    private companion object {
        const val MAX_DRAWER = 200
        val EARLIEST: LocalDate = LocalDate.of(1900, 1, 1)
    }
}

/**
 * Undoes a cheque the bank did not honour (#580): what was posted when it came in is reversed
 * whole, and the member owes what the by-laws charge for it. The ledger refuses the person who
 * recorded the cheque.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // Each is used directly.
class ChequeBouncing(
    private val guard: PaymentPermissionGuard,
    private val held: ReceivedCheques,
    private val checks: ReceiptChecks,
    private val posting: ReceiptPosting,
    private val mappingSets: AccountMappingSets,
    private val bylaws: SocietyPolicy,
    private val receipts: ReceiptStore,
    private val cheques: ChequeStore,
    private val auditService: AuditService,
) {
    /** Records that the cheque came back for [reason]. */
    fun bounce(
        actor: PaymentActor,
        chequeId: UUID,
        reason: ChequeBounceReason,
    ): Cheque {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.RECEIPT_REVERSAL_APPROVE,
            )
        val (cheque, receipt) = held.lock(actor, chequeId, visibility)
        val today = checks.openDay(actor.organisationId)
        val fee = feeFor(cheque, reason, today)
        val journalId =
            actingFor(actor.organisationId, actor.actorId, receipt.branchId) {
                posting.reverse(
                    organisationId = actor.organisationId,
                    actorId = actor.actorId,
                    branchId = receipt.branchId,
                    journalId = checkNotNull(receipt.settlementJournalId),
                    reason = "Cheque of receipt ${receipt.number} bounced",
                )
            }
        receipts.markBounced(receipt, actor.actorId)
        val bounced =
            cheques.bounce(
                cheque,
                ChequeSettlement(today, journalId),
                ChequeBounce(reason, fee, BigDecimal.ZERO),
                actor.actorId,
            )
        auditService.record(
            ChequeAuditCommands.act(PaymentAuditActions.CHEQUE_BOUNCE, actor.actorId, bounced),
        )
        return bounced
    }

    /** What the by-laws charge, once a payment of it can be posted; null for nothing. */
    private fun feeFor(
        cheque: Cheque,
        reason: ChequeBounceReason,
        today: LocalDate,
    ): BigDecimal? {
        if (reason == ChequeBounceReason.RECORDED_IN_ERROR) return null
        val organisation = cheque.organisationId
        val fee =
            bylaws
                .forTenant(organisation, today)
                .chequeBounceFee
                ?.amount
                ?.takeIf { it.signum() > 0 } ?: return null
        mappingSets.requireCovers(
            organisationId = organisation,
            mappingSetId = posting.tenantSet(organisation),
            eventCodes = setOf(PaymentPostingEvent.CHEQUE_BOUNCE_FEE.name),
            productClass = null,
            date = today,
        )
        return PaymentAmounts.atMinorUnit(fee, cheque.subject.currencyCode)
    }
}
