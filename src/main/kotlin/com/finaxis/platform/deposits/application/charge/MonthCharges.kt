package com.finaxis.platform.deposits.application.charge

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.MonthChargeKind
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * Takes the charges of a month that is over (#597, ADR 0068 N8), an account at a time for as much
 * as it has available: what it does not have is not owed. The society takes them, so they are no
 * sign of the member.
 */
@Component
class MonthCharges(
    private val store: DepositChargeStore,
    private val ledger: ChargeLedgerPosting,
    private val auditService: AuditService,
) {
    /** Charges the next accounts by [terms]; false when none is left, which ends the charge. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun chargeBatch(
        charge: MonthCharge,
        terms: DepositTerms,
    ): Boolean {
        val run = store.hold(charge) ?: return false
        val accounts = store.next(run, BATCH_SIZE)
        if (accounts.isEmpty()) {
            store.finish(run)
            if (run.accounts > 0) {
                auditService.record(DepositAuditCommands.monthCharged(charge, run.accounts))
            }
            return false
        }
        val amounts =
            accounts
                .filter { charge.kind.falls(it, terms) }
                .associate { it.accountId to amountOf(charge.kind, terms).min(it.available) }
                .filterValues { it.signum() > 0 }
        if (amounts.isNotEmpty()) take(charge, amounts, terms.mappingSetId)
        store.advance(
            run.copy(
                lastAccountId = accounts.last().accountId,
                accounts = run.accounts + amounts.size,
            ),
        )
        return true
    }

    private fun take(
        charge: MonthCharge,
        amounts: Map<UUID, BigDecimal>,
        mappingSetId: UUID,
    ) {
        val receipt =
            ledger.post(
                ChargePosting(
                    charge = charge,
                    amount = amounts.values.sumOf { it },
                    mappingSetId = mappingSetId,
                    part = amounts.keys.first(),
                ),
            )
        check(!receipt.replayed) { "The ledger holds charges that have no movements." }
        store.take(charge, amounts, receipt.journalEntryId, receipt.businessDate)
    }

    private fun MonthChargeKind.falls(
        account: ChargeableAccount,
        terms: DepositTerms,
    ): Boolean =
        when (this) {
            MonthChargeKind.MONTHLY -> true
            MonthChargeKind.BELOW_MINIMUM -> account.heldAtMonthEnd < terms.minimumBalance
        }

    /** The amounts that may be charged. */
    companion object {
        private const val BATCH_SIZE = 500

        /** What [terms] charge for [kind]; zero for what is free. */
        fun amountOf(
            kind: MonthChargeKind,
            terms: DepositTerms,
        ): BigDecimal =
            when (kind) {
                MonthChargeKind.MONTHLY -> terms.charges?.monthly
                MonthChargeKind.BELOW_MINIMUM -> terms.charges?.belowMinimum
            } ?: BigDecimal.ZERO
    }
}
