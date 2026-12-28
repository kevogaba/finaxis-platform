package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** What waits in a scope and can be paid with [run], its newest day: the tax and the accounts. */
data class DuePayment(
    val run: InterestRun,
    val taxPercent: BigDecimal,
    val mappingSetId: UUID,
)

/**
 * Adds the interest accounts have earned to them, less the tax the regulatory pack states (ADR 0068
 * N5). Whole minor units are paid and the rest stays earned. An account that was paid has less than
 * one unit left, so a payment that stopped half-way goes on with the others.
 */
@Component
class InterestPayments(
    private val runs: InterestRunStore,
    private val earned: EarnedInterestStore,
    private val ledger: InterestLedgerPosting,
    private val regulations: RegulatoryPolicy,
    private val auditService: AuditService,
) {
    /**
     * What waits in [scope] and can be paid, or null. It waits on while the pack states no tax, and
     * while the product has no terms yet, as for interest an opening brought in before them.
     */
    fun due(
        scope: InterestScope,
        terms: InterestTerms,
    ): DuePayment? =
        runs.paymentDue(scope)?.let { run ->
            terms.on(run.accruedOn)?.let { inForce ->
                taxPercent(run)?.let { DuePayment(run, it, inForce.mappingSetId) }
            }
        }

    /**
     * The tax to withhold when what waits is paid with [run], or null when the pack states none:
     * nothing is paid then, because the member would get money that is the tax authority's.
     */
    fun taxPercent(run: InterestRun): BigDecimal? =
        try {
            regulations
                .forTenant(run.scope.organisationId, run.accruedOn)
                .deposits
                .interestWithholdingTaxPercent()
        } catch (refusal: ConflictException) {
            if (refusal.code !in ABSENT) throw refusal
            null
        }

    /**
     * Pays the accounts after [after] and answers the last it looked at. Null when none is left,
     * which ends what waited, or when another job paid it or has begun a later day: what is paid
     * now would be dated before interest that was worked out without it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun payBatch(
        due: DuePayment,
        after: UUID?,
    ): UUID? {
        val run = runs.lock(due.run)
        if (runs.paymentDue(run.scope)?.id != run.id) return null
        val currency = run.scope.currencyCode
        val owed =
            earned.nextToPay(run.scope, after, DepositAmounts.minorUnit(currency), BATCH_SIZE)
        if (owed.isEmpty()) {
            runs.paid(run.scope)
            auditService.record(DepositAuditCommands.interestPaid(run, earned.paidWith(run)))
            return null
        }
        val shares =
            owed.map { (account, amount) ->
                val gross = DepositAmounts.postable(amount, currency)
                val tax = DepositAmounts.percentOf(gross, due.taxPercent, currency)
                InterestShare(account, gross, gross - tax)
            }
        earned.pay(run, shares, post(due, shares).journalEntryId)
        return owed.keys.last()
    }

    /** Posts what [shares] come to; a rounded or a full tax may leave the members nothing. */
    private fun post(
        due: DuePayment,
        shares: List<InterestShare>,
    ): PostingReceipt {
        val net = shares.sumOf { it.net }
        val tax = shares.sumOf { it.gross } - net

        fun post(
            event: DepositPostingEvent,
            amount: BigDecimal,
        ) = amount.takeIf { it.signum() > 0 }?.let {
            val part = shares.first().accountId
            ledger.post(InterestPosting(due.run, event, it, due.mappingSetId, part))
        }

        val toMembers = post(DepositPostingEvent.SAVINGS_INTEREST_PAID, net)
        val withheld = post(DepositPostingEvent.SAVINGS_INTEREST_TAX, tax)
        return checkNotNull(toMembers ?: withheld)
    }

    private companion object {
        const val BATCH_SIZE = 500

        val ABSENT =
            setOf(RegulatoryPolicyErrors.BINDING_MISSING, RegulatoryPolicyErrors.PARAMETER_MISSING)
    }
}
