package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountErrors
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanDue
import com.finaxis.platform.lending.application.accounts.LoanDues
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

private val UUID_FORM = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/**
 * Takes the part of a receipt that repays a loan (#611, ADR 0069 N10): one obligation for each
 * running loan, named by its id. Undoing a receipt was decided by a second person there, so it asks
 * for none here.
 */
@Component
class LoanObligations(
    private val reader: LoanRepaymentReader,
    private val loans: LoanAccountStore,
    private val clearing: LoanClearing,
    private val movements: LoanMovementService,
    private val postings: LoanRepaymentPostings,
) : ObligationProvider {
    override val type: ObligationType = ObligationType.LOAN

    override fun owns(reference: String): Boolean = UUID_FORM.matches(reference)

    override fun unready(
        organisationId: UUID,
        on: LocalDate,
    ): String? =
        LoanPostingEvent.LOAN_REPAID.name.takeUnless {
            clearing.takesAllFromReceipts(organisationId, on)
        }

    override fun obligationsOf(query: ObligationQuery): List<Obligation> =
        reader.ofMember(query.organisationId, query.memberId).map { it.asObligation(query.on) }

    override fun apply(payment: ObligationPayment): ObligationOutcome {
        val loan =
            movements
                .hold(
                    payment.organisationId,
                    UUID.fromString(payment.reference),
                    payment.actorId,
                )?.takeIf { it.memberId == payment.memberId }
        val reference = LoanReferences.payment(payment.paymentReference)
        return loan?.let { earlier(it, reference) }
            ?: loan?.takeIf { it.status == LoanStatus.ACTIVE }?.let { receive(it, payment) }
            ?: ObligationOutcome.Declined(LoanAccountErrors.NOT_ACTIVE)
    }

    private fun receive(
        loan: LoanAccount,
        payment: ObligationPayment,
    ): ObligationOutcome {
        val held = reader.of(loan)
        if (!clearing.takesFromReceipts(loan.organisationId, loan.productVersionId, held.today)) {
            return ObligationOutcome.Declined(LoanRepaymentErrors.NOT_CLEARED_BY_RECEIPTS)
        }
        val plan =
            LoanRepaymentRules.planOf(held, payment.amount)
                ?: return ObligationOutcome.Declined(LoanAccountErrors.EXCEEDS_BALANCE)
        val reference = LoanReferences.payment(payment.paymentReference)
        val repaid = postings.receive(held, plan, reference, payment.actorId)
        return ObligationOutcome.Applied(repaid.journalEntryId)
    }

    override fun reverse(reversal: ObligationReversal): UUID {
        val repayment =
            checkNotNull(loans.repaymentBy(reversal.organisationId, reversal.journalEntryId)) {
                "The journal is of no repayment."
            }
        return postings
            .undo(reversal.organisationId, reversal.actorId, repayment)
            .journalEntryId
    }

    /** What a repeat of a payment answers: what the first did, unless that was undone. */
    private fun earlier(
        loan: LoanAccount,
        reference: String,
    ): ObligationOutcome? {
        val first = loans.movementsNamed(loan, reference).firstOrNull() ?: return null
        if (loans.movementsNamed(loan, LoanReferences.reversalOf(first.id)).isNotEmpty()) {
            conflict(
                LoanAccountErrors.MOVEMENT_REVERSED,
                "The repayment with this reference was undone; use a new reference.",
            )
        }
        return ObligationOutcome.Applied(first.journalEntryId)
    }

    private fun RepayableLoan.asObligation(on: LocalDate): Obligation {
        val due = LoanDues.on(loan, schedule, today, on)
        val expected =
            LoanDues.on(loan, schedule, today, YearMonth.from(on).atEndOfMonth()).parts.total
        val clearance = LoanRepaymentRules.clearanceOf(this).total
        return Obligation(
            reference = loan.id.toString(),
            branchId = loan.branchId,
            due = due.parts.total,
            expected = expected,
            dueSince = since(due, on),
            accepts = clearance,
            name = loan.loanNumber,
            // The last instalment asks for interest that is earned by its day.
            acceptsInMonth = maxOf(clearance, expected),
        )
    }

    /** Since when something is due: a charge alone since the last instalment or the payout. */
    private fun RepayableLoan.since(
        due: LoanDue,
        on: LocalDate,
    ): LocalDate? =
        if (due.parts.total.signum() == 0) {
            null
        } else {
            due.pastDueSince
                ?: schedule.lastOrNull { it.dueOn <= on }?.dueOn
                ?: loan.terms.disbursedOn
        }
}
