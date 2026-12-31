package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanFilter
import com.finaxis.platform.lending.application.accounts.LoanToday
import com.finaxis.platform.lending.application.accounts.runningSchedule
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads running loans with what a repayment of them goes by. It checks no permission. */
@Component
class LoanRepaymentReader(
    private val loans: LoanAccountStore,
    private val versions: LoanProductVersionStore,
    private val today: LoanToday,
) {
    /** The running loans of a member, the oldest first. */
    fun ofMember(
        organisationId: UUID,
        memberId: UUID,
    ): List<RepayableLoan> {
        val filter = LoanFilter(status = LoanStatus.ACTIVE, memberId = memberId)
        return generateSequence(0) { it + 1 }
            .map { loans.list(organisationId, filter, branches = null, it, PAGE).items }
            .takeWhile { it.isNotEmpty() }
            .flatten()
            .toList()
            .reversed()
            .map(::of)
    }

    /** The loan of [organisationId] that [id] names, running or not. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): LoanAccount? = loans.find(organisationId, id)

    /** [loan] as it stands on the business date, even if the daily run is behind. */
    fun of(loan: LoanAccount): RepayableLoan {
        val now = today.of(loan)
        return RepayableLoan(
            loan = now.loan,
            // A loan of the old books may have another rate than its product.
            terms =
                checkNotNull(versions.find(loan.organisationId, loan.productVersionId))
                    .terms
                    .at(loan.terms.annualRate),
            schedule = loans.runningSchedule(loan),
            chargesTaken =
                loans
                    .movementsNamed(loan, LoanReferences.PAYOFF)
                    .filter { it.type == LoanMovementType.FEE }
                    .filter {
                        loans.movementsNamed(loan, LoanReferences.reversalOf(it.id)).isEmpty()
                    }.mapTo(mutableSetOf()) { it.sourceReference.split(':')[1] },
            today = now.today,
            pending = now.charges,
        )
    }

    private companion object {
        const val PAGE = 100
    }
}
