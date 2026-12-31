package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.lending.LoanPositions
import com.finaxis.platform.lending.LoanStanding
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.change.LoanRestructureStore
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Reads where running loans stand; tenant-scoped throughout. */
@Component
@Transactional(readOnly = true)
class JooqLoanPositions(
    private val dsl: DSLContext,
    private val restructures: LoanRestructureStore,
) : LoanPositions {
    override fun of(
        organisationId: UUID,
        loanId: UUID,
    ): LoanStanding? = running(organisationId, LOAN_ACCOUNT.ID.eq(loanId), 1).firstOrNull()

    override fun page(
        organisationId: UUID,
        after: UUID?,
        limit: Int,
    ): List<LoanStanding> =
        running(organisationId, after?.let(LOAN_ACCOUNT.ID::gt) ?: DSL.noCondition(), limit)

    private fun running(
        organisationId: UUID,
        which: Condition,
        limit: Int,
    ): List<LoanStanding> {
        val loans =
            dsl
                .selectLoans()
                .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name))
                .and(which)
                .orderBy(LOAN_ACCOUNT.ID)
                .limit(limit)
                .fetch(::toLoanAccount)
        val counts = restructures.countsOf(organisationId, loans.map { it.id })
        return loans.map { it.standing(counts[it.id] ?: 0) }
    }

    private fun LoanAccount.standing(timesRescheduled: Int) =
        LoanStanding(
            loanId = id,
            memberId = memberId,
            branchId = branchId,
            currencyCode = currencyCode,
            principal = position.owed.principal,
            interest = position.owed.interest,
            charges = position.owed.fees + position.owed.penalty,
            pastDueSince = position.pastDueSince,
            daysPastDue = position.daysPastDue,
            timesRescheduled = timesRescheduled,
        )
}
