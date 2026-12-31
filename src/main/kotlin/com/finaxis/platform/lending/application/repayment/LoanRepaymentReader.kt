package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanFilter
import com.finaxis.platform.lending.application.accounts.runningSchedule
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.requireBusinessDate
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
    private val tenants: LendingTenantLookup,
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

    /** [loan] as it stands on the business date. */
    fun of(loan: LoanAccount): RepayableLoan =
        RepayableLoan(
            loan = loan,
            terms =
                checkNotNull(versions.find(loan.organisationId, loan.productVersionId)).terms,
            schedule = loans.runningSchedule(loan),
            chargesTaken =
                loans
                    .movementsNamed(loan, LoanReferences.PAYOFF)
                    .filter { it.type == LoanMovementType.FEE }
                    .filter {
                        loans.movementsNamed(loan, LoanReferences.reversalOf(it.id)).isEmpty()
                    }.mapTo(mutableSetOf()) { it.sourceReference.split(':')[1] },
            today = tenants.requireBusinessDate(loan.organisationId),
        )

    private companion object {
        const val PAGE = 100
    }
}
