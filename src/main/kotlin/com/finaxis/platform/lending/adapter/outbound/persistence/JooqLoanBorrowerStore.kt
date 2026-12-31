package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.lending.application.member.LoanBorrowerStore
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads what a member has open in lending; tenant-scoped throughout. */
@Component
class JooqLoanBorrowerStore(
    private val dsl: DSLContext,
) : LoanBorrowerStore {
    override fun hasRunningLoan(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean = dsl.fetchExists(LOAN_ACCOUNT, runningOf(organisationId, memberId))

    override fun hasOpenApplication(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean =
        dsl.fetchExists(
            LOAN_APPLICATION,
            LOAN_APPLICATION.ORGANISATION_ID.eq(organisationId),
            LOAN_APPLICATION.MEMBER_ID.eq(memberId),
            LOAN_APPLICATION.STATUS.`in`(OPEN),
        )

    private fun runningOf(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        LOAN_ACCOUNT.ORGANISATION_ID
            .eq(organisationId)
            .and(LOAN_ACCOUNT.MEMBER_ID.eq(memberId))
            .and(LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name))

    private companion object {
        val OPEN =
            listOf(
                LoanApplicationStatus.DRAFT,
                LoanApplicationStatus.SUBMITTED,
                LoanApplicationStatus.IN_REVIEW,
                LoanApplicationStatus.APPROVED,
                LoanApplicationStatus.OFFERED,
                LoanApplicationStatus.ACCEPTED,
            ).map { it.name }
    }
}
