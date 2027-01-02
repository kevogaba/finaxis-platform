package com.finaxis.platform.lending.application.security

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.SecuredLoan
import com.finaxis.platform.lending.SecuredLoanPhase
import com.finaxis.platform.lending.SecuredLoans
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanPositionStore
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationStore
import com.finaxis.platform.lending.application.applications.LoanInterests
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Answers [SecuredLoans] from the applications and the loans. */
@Component
class SecuredLoanReader(
    private val applications: LoanApplicationStore,
    private val loans: LoanAccountStore,
    private val positions: LoanPositionStore,
    private val versions: LoanProductVersionStore,
    private val interests: LoanInterests,
    private val tenants: LendingTenantLookup,
) : SecuredLoans {
    @Transactional(readOnly = true)
    override fun find(credit: SecuredCredit): SecuredLoan? =
        read(
            credit,
            credit.applicationId?.let { applications.find(credit.organisationId, it) },
        ) { loans.find(credit.organisationId, it) }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lock(credit: SecuredCredit): SecuredLoan? =
        read(
            credit,
            credit.applicationId?.let { applications.find(credit.organisationId, it, true) },
        ) { positions.lock(credit.organisationId, it) }

    @Transactional(readOnly = true)
    override fun hasInterest(
        actorId: UUID,
        credit: SecuredCredit,
    ): Boolean {
        val borrower = find(credit)?.memberId ?: return false
        val today = tenants.requireBusinessDate(credit.organisationId)
        return interests.has(actorId, credit, borrower, today)
    }

    private fun read(
        credit: SecuredCredit,
        application: LoanApplication?,
        loanOf: (UUID) -> LoanAccount?,
    ): SecuredLoan? {
        val loan = credit.loanId?.let(loanOf)
        return when {
            loan != null && loan.status != LoanStatus.CANCELLED -> of(credit, loan)
            application != null -> of(credit, application)
            loan != null -> of(credit, loan)
            else -> null
        }
    }

    private fun of(
        credit: SecuredCredit,
        loan: LoanAccount,
    ): SecuredLoan =
        SecuredLoan(
            credit = credit,
            memberId = loan.memberId,
            branchId = loan.branchId,
            currencyCode = loan.currencyCode,
            phase =
                if (loan.status == LoanStatus.ACTIVE) {
                    SecuredLoanPhase.RUNNING
                } else {
                    SecuredLoanPhase.ENDED
                },
            reschedules = false,
            releaseRule = termsOf(loan.organisationId, loan.productVersionId).guaranteeReleaseRule,
            principal = loan.position.owed.principal,
            annualRate = loan.terms.annualRate,
            instalments = loan.terms.instalments,
            number = loan.loanNumber,
        )

    private fun of(
        credit: SecuredCredit,
        application: LoanApplication,
    ): SecuredLoan {
        val terms = termsOf(application.organisationId, application.productVersionId)
        return SecuredLoan(
            credit = credit,
            memberId = application.memberId,
            branchId = application.branchId,
            currencyCode = application.currencyCode,
            phase =
                when (application.status) {
                    in UNDECIDED -> SecuredLoanPhase.OPEN
                    LoanApplicationStatus.ACCEPTED -> SecuredLoanPhase.ACCEPTED
                    else -> SecuredLoanPhase.ENDED
                },
            reschedules = application.kind.reschedules,
            releaseRule = terms.guaranteeReleaseRule,
            principal = application.amount,
            annualRate = terms.interest.annualRate,
            instalments = application.request.instalments,
            number = application.number.toString(),
        )
    }

    private fun termsOf(
        organisationId: UUID,
        versionId: UUID,
    ) = checkNotNull(versions.find(organisationId, versionId)).terms

    private companion object {
        val UNDECIDED =
            setOf(
                LoanApplicationStatus.DRAFT,
                LoanApplicationStatus.SUBMITTED,
                LoanApplicationStatus.IN_REVIEW,
                LoanApplicationStatus.APPROVED,
                LoanApplicationStatus.OFFERED,
            )
    }
}
