package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.accounting.LedgerAccountActivity
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.payout.PayoutArrivals
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.ReconciledKind
import com.finaxis.platform.payments.domain.ReconciliationReason
import com.finaxis.platform.payments.domain.ReconciliationResolution
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.StatementMatchStatus
import com.finaxis.platform.payments.domain.StatementMatchingRequested
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** How a person says an exception is settled. [note] is typed text. */
data class ResolveException(
    val resolution: ReconciliationResolution,
    /** What the line is; with `MATCHED`, and only with it. */
    val record: Reconciled? = null,
    /** The journal that records it; with `JOURNAL_POSTED`, and only with it. */
    val journalId: UUID? = null,
    val note: String?,
) {
    override fun toString(): String = "ResolveException(resolution=$resolution)"
}

/**
 * Proves what a person says of an exception and writes what follows from it on the statement line
 * (#579), in the caller's transaction. It judges no permission.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReconciliationSettling(
    private val lines: StatementLineMatches,
    private val comparison: StatementComparison,
    private val activity: LedgerAccountActivity,
    private val arrivals: PayoutArrivals,
    private val events: TransitionEventPublisher,
) {
    /** Requires that [command] may settle an exception of this reason and states what it needs. */
    fun requireFitting(
        exception: ReconciliationException,
        command: ResolveException,
    ) {
        val resolution = command.resolution
        val fits =
            resolution.settles(exception.subject.reason) &&
                (command.record != null) == (resolution == ReconciliationResolution.MATCHED) &&
                (command.journalId != null) ==
                (resolution == ReconciliationResolution.JOURNAL_POSTED)
        if (!fits) {
            invalid(
                PaymentErrors.RECONCILIATION_RESOLUTION_INVALID,
                "This resolution does not settle such an exception, or a record or journal is " +
                    "missing or not needed.",
            )
        }
    }

    /** Carries [command] out on the line the locked [exception] is about, if there is one. */
    fun carryOut(
        account: SettlementAccount,
        exception: ReconciliationException,
        command: ResolveException,
        actorId: UUID,
    ) {
        val line =
            exception.subject.lineId?.let {
                checkNotNull(lines.find(exception.organisationId, it, forUpdate = true))
            }
        when (command.resolution) {
            ReconciliationResolution.MATCHED -> {
                match(checkNotNull(line), checkNotNull(command.record), actorId)
            }

            ReconciliationResolution.JOURNAL_POSTED -> {
                explain(account, exception, checkNotNull(line), checkNotNull(command.journalId))
                    ?.let { show(line, it, actorId) }
                    ?: lines.mark(line, StatementMatchStatus.EXPLAINED)
            }

            ReconciliationResolution.REVERSED -> {
                undone(exception, line)
            }

            ReconciliationResolution.PROVIDER_CORRECTED,
            ReconciliationResolution.ACCEPTED,
            -> {
                line?.let { lines.mark(it, StatementMatchStatus.IGNORED) }
            }
        }
    }

    private fun match(
        line: MatchableLine,
        record: Reconciled,
        actorId: UUID,
    ) {
        val amount =
            lines.amountOf(line.organisationId, line.settlementAccountId, record, line.direction)
                ?: invalid(
                    PaymentErrors.RECONCILIATION_RECORD_UNKNOWN,
                    "The settlement account has no such record that moved money this way.",
                )
        if (amount.compareTo(line.amount) != 0) mismatch("The record has another amount.")
        show(line, record, actorId)
    }

    private fun show(
        line: MatchableLine,
        record: Reconciled,
        actorId: UUID,
    ) {
        if (lines.isShown(line.organisationId, record, line.direction)) {
            mismatch("A statement line shows the record already.")
        }
        lines.mark(line, StatementMatchStatus.MATCHED, record)
        if (line.direction != StatementDirection.OUT) return
        if (record.kind == ReconciledKind.PAYOUT) {
            arrivals.arrived(line.organisationId, record.id, line.reference, actorId)
        } else if (record.kind == ReconciledKind.PAYOUT_BATCH) {
            arrivals.fileTaken(line.organisationId, record.id, actorId)
        }
    }

    /**
     * Requires a journal that records exactly what the books miss, and returns the record the line
     * then shows, if it names one.
     */
    private fun explain(
        account: SettlementAccount,
        exception: ReconciliationException,
        line: MatchableLine,
        journalId: UUID,
    ): Reconciled? {
        val organisation = exception.organisationId
        val movement =
            activity.movementOf(organisation, journalId, account.ledger.glAccountId)
                ?: invalid(
                    PaymentErrors.RECONCILIATION_JOURNAL_UNKNOWN,
                    "No standing journal of this id is on the settlement account.",
                )
        val record =
            exception.subject.record.takeIf {
                exception.subject.reason == ReconciliationReason.AMOUNT_DIFFERS
            }
        val booked =
            record?.let { lines.amountOf(organisation, account.id, it, line.direction) }
                ?: BigDecimal.ZERO
        val missing = signed(line.direction, line.amount - booked)
        if (movement.sourceModule == TillCash.SOURCE_MODULE ||
            movement.amount.compareTo(missing) != 0
        ) {
            conflict(
                PaymentErrors.RECONCILIATION_JOURNAL_MISMATCH,
                "The journal is one of a payment, or does not record exactly what is missing.",
            )
        }
        return record
    }

    /** A line whose receipt was undone is matched again, and brings the money anew. */
    private fun undone(
        exception: ReconciliationException,
        line: MatchableLine?,
    ) {
        val record = checkNotNull(exception.subject.record)
        if (!lines.isUndone(exception.organisationId, record)) {
            conflict(
                PaymentErrors.RECONCILIATION_NOT_REVERSED,
                "What the exception is about was not undone.",
            )
        }
        if (line == null) return
        if (record.kind != ReconciledKind.RECEIPT) {
            invalid(
                PaymentErrors.RECONCILIATION_RESOLUTION_INVALID,
                "Money that left with another amount is recorded by a journal, or accepted.",
            )
        }
        events.publish(
            StatementMatchingRequested(
                exception.organisationId,
                line.importId,
                comparison.reopen(exception.organisationId, line.importId),
            ),
        )
    }

    private fun signed(
        direction: StatementDirection,
        amount: BigDecimal,
    ): BigDecimal = if (direction == StatementDirection.IN) amount else amount.negate()

    private fun mismatch(detail: String): Nothing =
        conflict(PaymentErrors.RECONCILIATION_RECORD_MISMATCH, detail)
}
