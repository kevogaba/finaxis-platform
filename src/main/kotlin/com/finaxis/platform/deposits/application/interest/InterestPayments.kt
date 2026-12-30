package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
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

    /** The tax to withhold when what waits is paid with [run], as [taxPercent] says. */
    fun taxPercent(run: InterestRun): BigDecimal? =
        taxPercent(run.scope.organisationId, run.accruedOn)

    /**
     * The tax to withhold from interest paid on [day], or null when the pack states none: nothing
     * is paid then, because the member would get money that is the tax authority's.
     */
    fun taxPercent(
        organisationId: UUID,
        day: LocalDate,
    ): BigDecimal? =
        try {
            regulations
                .forTenant(organisationId, day)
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
        val unit = DepositAmounts.minorUnit(run.scope.currencyCode)
        val owed = earned.nextToPay(run.scope, after, unit, BATCH_SIZE)
        if (owed.isEmpty()) {
            runs.paid(run.scope)
            auditService.record(DepositAuditCommands.interestPaid(run, earned.paidWith(run)))
            return null
        }
        pay(InterestPayout(run, due.mappingSetId, owed.keys.first()), owed, due.taxPercent)
        return owed.keys.last()
    }

    /**
     * Pays [account], a term deposit the caller holds, what it has earned but for [forfeited],
     * which the society keeps.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun payTerm(
        payout: InterestPayout,
        account: DepositAccount,
        taxPercent: BigDecimal,
        forfeited: BigDecimal = BigDecimal.ZERO,
    ) {
        if (forfeited.signum() > 0) {
            post(payout, DepositPostingEvent.SAVINGS_INTEREST_FORFEITED, forfeited)
            earned.forfeit(account.organisationId, account.id, forfeited, payout.actorId)
        }
        pay(payout, mapOf(account.id to account.accruedInterest - forfeited), taxPercent)
    }

    /**
     * Pays each account of [owed] what it earned, less the tax. A rounded or a full tax may leave
     * the members nothing.
     */
    private fun pay(
        payout: InterestPayout,
        owed: Map<UUID, BigDecimal>,
        taxPercent: BigDecimal,
    ) {
        val currency = payout.run.scope.currencyCode
        val shares =
            owed
                .map { (account, amount) ->
                    val gross = DepositAmounts.postable(amount, currency)
                    val tax = DepositAmounts.percentOf(gross, taxPercent, currency)
                    InterestShare(account, gross, gross - tax)
                }.filter { it.gross.signum() > 0 }
        if (shares.isEmpty()) return
        val net = shares.sumOf { it.net }
        val tax = shares.sumOf { it.gross } - net
        val toMembers = post(payout, DepositPostingEvent.SAVINGS_INTEREST_PAID, net)
        val withheld = post(payout, DepositPostingEvent.SAVINGS_INTEREST_TAX, tax)
        val journal = checkNotNull(toMembers ?: withheld).journalEntryId
        earned.pay(payout, shares, journal)
    }

    /** Posts [amount]; null when there is none. */
    private fun post(
        payout: InterestPayout,
        event: DepositPostingEvent,
        amount: BigDecimal,
    ): PostingReceipt? =
        amount.takeIf { it.signum() > 0 }?.let {
            ledger.post(
                InterestPosting(
                    run = payout.run,
                    event = event,
                    amount = it,
                    mappingSetId = payout.mappingSetId,
                    part = payout.part,
                    on = payout.on,
                    actorId = payout.actorId,
                ),
            )
        }

    private companion object {
        const val BATCH_SIZE = 500

        val ABSENT =
            setOf(RegulatoryPolicyErrors.BINDING_MISSING, RegulatoryPolicyErrors.PARAMETER_MISSING)
    }
}
