package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.member.MemberNumberLookup
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.payments.application.cheque.Cheque
import com.finaxis.platform.payments.application.cheque.ChequeClearing
import com.finaxis.platform.payments.application.cheque.ChequeStore
import com.finaxis.platform.payments.application.cheque.HeldCheque
import com.finaxis.platform.payments.application.cheque.ReceivedCheques
import com.finaxis.platform.payments.application.payout.PayoutArrivals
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
import com.finaxis.platform.payments.domain.ChequeStatus
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.ReceiptSource
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.ReconciledKind
import com.finaxis.platform.payments.domain.ReconciliationReason
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.StatementMatchStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** A statement being matched: its account, the day, and in whose name. */
data class MatchingRun(
    val account: SettlementAccount,
    val today: LocalDate,
    val actor: PaymentActor,
    /** The business date from which the statements of the account count, or null for all. */
    val from: LocalDate?,
)

/** Records the money of a line that no receipt names as a receipt of its own. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class StatementReceipts(
    private val checks: ReceiptChecks,
    private val booking: ReceiptBooking,
    private val posting: ReceiptPosting,
    private val receipts: ReceiptStore,
) {
    /**
     * Books the money of [line] for [memberId], in the order of the by-laws, or in suspense when
     * that is null. The bank's reference names it, unless another receipt has that already.
     */
    fun book(
        run: MatchingRun,
        line: MatchableLine,
        memberId: UUID?,
    ): UUID {
        val account = run.account
        val place = ReceiptPlace(settlementAccountId = account.id)
        val own = "STATEMENT:${line.id.toString().uppercase()}"
        val money =
            IncomingMoney(
                actor = run.actor,
                memberId = memberId,
                branchId = account.branchId,
                place = place,
                amount = line.amount,
                currencyCode = account.ledger.currencyCode,
                reference =
                    line.reference?.takeIf {
                        receipts.findByReference(line.organisationId, place, it) == null
                    } ?: own,
                split = null,
            )
        val channel = checks.requireReceiving(account)
        posting.requireClearing(line.organisationId, account.mappingSetId)
        return booking
            .book(
                money,
                memberId?.let { booking.planFor(money, run.today, it) },
                Booking(
                    channel = channel,
                    businessDate = run.today,
                    valueDate = minOf(line.valueDate, run.today),
                    payerReference = payerOf(line),
                    event = PaymentPostingEvent.RECEIPT_RECORDED,
                    mappingSetId = account.mappingSetId,
                    facts = listOf(ReceiptFact(ReceiptBooking.RECEIVED, account.branchId)),
                    source = ReceiptSource.STATEMENT,
                ),
            ).receipt.id
    }

    private fun payerOf(line: MatchableLine): String? =
        listOfNotNull(line.text.counterparty, line.text.memberNumber, line.text.details)
            .joinToString(", ")
            .trim()
            .take(MAX_PAYER)
            .ifBlank { null }

    private companion object {
        const val MAX_PAYER = 200
    }
}

/** A member's cheque that a line shows; [held] unless it was cleared before. */
private data class AwaitedCheque(
    val receiptId: UUID,
    val held: HeldCheque?,
)

/**
 * Says what one statement line is (#579, ADR 0067 M9), in its caller's posting transaction and
 * under a context for the branch of the account. A receipt a person recorded is found by the bank's
 * reference, so a line never brings the same money twice.
 *
 * Locks: the member, the business date, then the line; a payout's batch and the payout after it.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // Every kind of record a line can be has its own collaborator.
class StatementLineMatching(
    private val lines: StatementLineMatches,
    private val keeping: ReconciliationKeeping,
    private val arrivals: PayoutArrivals,
    private val receipts: ReceiptStore,
    private val statementReceipts: StatementReceipts,
    private val checks: ReceiptChecks,
    private val numbers: MemberNumberLookup,
    private val cheques: ChequeStore,
    private val held: ReceivedCheques,
    private val clearing: ChequeClearing,
) {
    /**
     * Matches the line, or leaves it when it waits for something. With [credit] its money goes to
     * the member whose number the payer gave, when there is one.
     */
    fun match(
        run: MatchingRun,
        lineId: UUID,
        credit: Boolean,
    ) {
        val organisation = run.actor.organisationId
        val seen = checkNotNull(lines.find(organisation, lineId)) { "Unknown statement line." }
        val shown = chequesShown(seen)
        val cheque = awaited(run, shown)
        val memberId = if (credit && shown.isEmpty()) payingMember(run, seen) else null
        checks.openDay(organisation)
        val line = checkNotNull(lines.find(organisation, lineId, forUpdate = true))
        if (line.status != StatementMatchStatus.UNMATCHED) return
        when {
            run.from != null && line.bookedOn < run.from -> {
                lines.mark(line, StatementMatchStatus.IGNORED)
            }

            cheque != null -> {
                cleared(run, line, cheque, credit)
            }

            // The books have the money of one of them, or will: a person says of which.
            shown.isNotEmpty() -> {
                unexplained(run, line, ReconciliationReason.UNEXPLAINED_IN)
            }

            line.direction == StatementDirection.IN -> {
                incoming(run, line, memberId)
            }

            else -> {
                outgoing(run, line)
            }
        }
    }

    /** The members' cheques [line] may be: more than one when it does not say which. */
    private fun chequesShown(line: MatchableLine): List<Cheque> =
        line.reference
            ?.takeIf { line.direction == StatementDirection.IN }
            ?.let {
                cheques.awaited(
                    line.organisationId,
                    line.settlementAccountId,
                    it,
                    line.amount,
                )
            }.orEmpty()

    /** The one cheque of [shown], held when it waits for the bank. */
    private fun awaited(
        run: MatchingRun,
        shown: List<Cheque>,
    ): AwaitedCheque? =
        shown.singleOrNull()?.let { cheque ->
            AwaitedCheque(
                receiptId = checkNotNull(cheque.receiptId),
                held =
                    cheque
                        .takeIf { it.status == ChequeStatus.RECEIVED }
                        ?.let { held.hold(run.actor, it) },
            )
        }

    /** The bank has the money of [cheque], so it pays what its member owes. */
    private fun cleared(
        run: MatchingRun,
        line: MatchableLine,
        cheque: AwaitedCheque,
        credit: Boolean,
    ) {
        cheque.held?.let {
            clearing.clear(
                it,
                run.today,
                minOf(line.valueDate, run.today),
                credit,
                run.actor.actorId,
            )
        }
        lines.mark(
            line,
            StatementMatchStatus.MATCHED,
            Reconciled(ReconciledKind.RECEIPT, cheque.receiptId),
        )
    }

    /** The member the payer names, held; a member who left is not paid for. */
    private fun payingMember(
        run: MatchingRun,
        line: MatchableLine,
    ): UUID? =
        line.text.memberNumber
            ?.takeIf { line.direction == StatementDirection.IN }
            ?.let { numbers.withNumber(line.organisationId, it.trim().uppercase()) }
            ?.takeIf { checks.holdMember(run.actor, it) != MemberStandingStatus.EXITED }

    private fun incoming(
        run: MatchingRun,
        line: MatchableLine,
        memberId: UUID?,
    ) {
        if (matchedReceipt(run, line) || matchedReturn(line)) return
        // Whoever received the transfer names the line.
        if (lines.awaitsTransfer(line)) return
        if (lines.awaitsReturn(line, memberId)) {
            unexplained(run, line, ReconciliationReason.UNEXPLAINED_IN)
        } else {
            create(run, line, memberId)
        }
    }

    /**
     * Whether the bank's reference names a receipt no line shows yet. Money that was sent back
     * since did come; a receipt undone as an error did not.
     */
    private fun matchedReceipt(
        run: MatchingRun,
        line: MatchableLine,
    ): Boolean {
        val receipt =
            line.reference
                ?.let {
                    receipts.findByReference(
                        line.organisationId,
                        ReceiptPlace(settlementAccountId = line.settlementAccountId),
                        it,
                    )
                } ?: return false
        val record = Reconciled(ReconciledKind.RECEIPT, receipt.id)
        val amount =
            lines
                .amountOf(line.organisationId, line.settlementAccountId, record, line.direction)
                ?.takeUnless { lines.isShown(line.organisationId, record, line.direction) }
                ?: return false
        if (amount.compareTo(line.amount) == 0) {
            lines.mark(line, StatementMatchStatus.MATCHED, record)
        } else {
            unexplained(run, line, ReconciliationReason.AMOUNT_DIFFERS, record)
        }
        return true
    }

    /** Whether it is a payout that failed and came back under its own reference. */
    private fun matchedReturn(line: MatchableLine): Boolean {
        val payout =
            lines.payoutNamedBy(line)?.takeIf { hasAmount(line, it) }
                ?: lines.payoutReferencedBy(line)
                ?: return false
        lines.mark(line, StatementMatchStatus.MATCHED, Reconciled(ReconciledKind.PAYOUT, payout))
        return true
    }

    private fun create(
        run: MatchingRun,
        line: MatchableLine,
        memberId: UUID?,
    ) {
        val receipt = statementReceipts.book(run, line, memberId)
        lines.mark(
            line,
            StatementMatchStatus.CREATED_RECEIPT,
            Reconciled(ReconciledKind.RECEIPT, receipt),
        )
    }

    private fun outgoing(
        run: MatchingRun,
        line: MatchableLine,
    ) {
        val named = lines.payoutNamedBy(line)
        if (named != null && !hasAmount(line, named)) {
            unexplained(
                run,
                line,
                ReconciliationReason.AMOUNT_DIFFERS,
                Reconciled(ReconciledKind.PAYOUT, named),
            )
            return
        }
        val record = leftAs(line, named)
        if (record == null) {
            unexplained(run, line, ReconciliationReason.UNEXPLAINED_OUT)
            return
        }
        lines.mark(line, StatementMatchStatus.MATCHED, record)
        if (record.kind == ReconciledKind.PAYOUT) {
            arrivals.arrived(line.organisationId, record.id, line.reference, run.actor.actorId)
        }
    }

    /** What left the account as [line]: the payout it names, or what its reference finds. */
    private fun leftAs(
        line: MatchableLine,
        named: UUID?,
    ): Reconciled? =
        (named ?: lines.payoutReferencedBy(line))?.let { Reconciled(ReconciledKind.PAYOUT, it) }
            ?: lines.transferReferencedBy(line)?.let { Reconciled(ReconciledKind.TRANSFER, it) }
            ?: lines.refundReferencedBy(line)?.let { Reconciled(ReconciledKind.RECEIPT, it) }

    private fun hasAmount(
        line: MatchableLine,
        payoutId: UUID,
    ): Boolean =
        lines
            .amountOf(
                line.organisationId,
                line.settlementAccountId,
                Reconciled(ReconciledKind.PAYOUT, payoutId),
                line.direction,
            )?.compareTo(line.amount) == 0

    private fun unexplained(
        run: MatchingRun,
        line: MatchableLine,
        reason: ReconciliationReason,
        record: Reconciled? = null,
    ) = keeping.open(
        run.account,
        ExceptionSubject(
            reason = reason,
            settlementAccountId = line.settlementAccountId,
            lineId = line.id,
            record = record,
        ),
        run.today,
    )
}
