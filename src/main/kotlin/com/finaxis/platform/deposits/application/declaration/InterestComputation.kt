package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.YearlyInterest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Works out what each account earns under a year's declaration (#593, ADR 0068 N6), in the
 * background. It checks no permission: only the job a declaration queued calls it. It reads the
 * accounts in bounded pages, all from one snapshot, and commits whole or not at all.
 */
@Service
class InterestComputation(
    private val declarations: InterestDeclarationStore,
    private val allocations: InterestAllocationStore,
) {
    /** Computes [declarationId], unless that is done or it was withdrawn. */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    fun compute(
        organisationId: UUID,
        declarationId: UUID,
    ) {
        val draft =
            declarations
                .find(organisationId, declarationId, forUpdate = true)
                ?.takeIf { it.status == DeclarationStatus.DRAFT }
                ?: return
        val dates = draft.year.basis.balanceDates(draft.year.startDate, draft.year.endDate)
        var total = BigDecimal.ZERO
        var after: UUID? = null
        do {
            val held = allocations.held(draft, dates, after, PAGE_SIZE)
            val shares = held.filter { it.sum.signum() > 0 }.map { share(draft, it, dates) }
            allocations.insert(draft, shares)
            total += shares.sumOf { it.gross }
            after = held.lastOrNull()?.accountId
        } while (held.size == PAGE_SIZE)
        declarations.computed(draft, total)
    }

    private fun share(
        draft: InterestDeclaration,
        held: HeldDeposits,
        dates: List<LocalDate>,
    ) = NewInterestAllocation(
        accountId = held.accountId,
        basisAmount = YearlyInterest.average(held.sum, dates.size),
        gross =
            YearlyInterest.gross(
                held.sum,
                dates.size,
                draft.year.ratePercent,
                draft.product.currencyCode,
            ),
    )

    private companion object {
        const val PAGE_SIZE = 1000
    }
}
