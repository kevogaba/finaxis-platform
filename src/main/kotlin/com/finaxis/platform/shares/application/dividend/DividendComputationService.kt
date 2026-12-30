package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose
import com.finaxis.platform.shares.domain.DividendAmounts
import com.finaxis.platform.shares.domain.DividendEligibility
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.interceptor.TransactionAspectSupport
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Works out what each share account earns under one run of a declaration (#559, ADR 0064 S21), in
 * the background. It checks no permission: only the job a preparer's act queued calls it.
 *
 * A run reads the accounts in bounded pages, all from one snapshot, and commits whole or not at
 * all. It counts only while the declaration is a draft that still asks for it: a later request, a
 * cancellation or a second delivery of the job leaves nothing behind.
 */
@Service
class DividendComputationService(
    private val declarations: DividendDeclarationStore,
    private val allocations: DividendAllocationStore,
    private val appropriated: AppropriatedFunds,
) {
    /** Computes [run] of [declarationId], unless it is done or no longer asked for. */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    fun compute(
        organisationId: UUID,
        declarationId: UUID,
        run: Int,
    ) {
        val declaration = declarations.find(organisationId, declarationId) ?: return
        if (!declaration.computing || declaration.requestedRun != run) return
        val source =
            appropriated
                .find(
                    organisationId,
                    setOf(declaration.appropriationId),
                    AppropriationPurpose.DIVIDEND,
                ).values
                .singleOrNull()
                ?: return
        val dates = declaration.terms.basis.balanceDates(source.yearEndDate)
        val total = allocate(declaration, dates)
        if (!allocations.complete(declaration, total)) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
        }
    }

    private fun allocate(
        declaration: DividendDeclaration,
        dates: List<LocalDate>,
    ): BigDecimal {
        val rates =
            declarations
                .rates(declaration.organisationId, setOf(declaration.id))
                .getValue(declaration.id)
                .associate { it.shareProductId to it.ratePercent }
        var total = BigDecimal.ZERO
        var after: UUID? = null
        do {
            val held =
                allocations.held(declaration.organisationId, rates.keys, dates, after, PAGE_SIZE)
            val earned =
                held.filter { it.earns(declaration.terms.eligibility) }.map {
                    val rate = rates.getValue(it.shareProductId)
                    NewDividendAllocation(
                        it.shareAccountId,
                        DividendAmounts.average(it.sum, dates.size),
                        DividendAmounts.gross(it.sum, dates.size, rate, it.currencyCode),
                    )
                }
            allocations.insert(declaration, earned)
            total += earned.sumOf { it.gross }
            after = held.lastOrNull()?.shareAccountId
        } while (held.size == PAGE_SIZE)
        return total
    }

    private fun HeldShares.earns(eligibility: DividendEligibility): Boolean =
        sum.signum() > 0 &&
            (eligibility == DividendEligibility.HELD_DURING_YEAR || atEnd.signum() > 0)

    private companion object {
        const val PAGE_SIZE = 1000
    }
}
