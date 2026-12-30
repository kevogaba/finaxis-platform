package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanToday
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.security.PledgedLoan
import com.finaxis.platform.lending.domain.LoanApplicationKind
import com.finaxis.platform.lending.domain.LoanChange
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Whether an application may change the running loan it names (#615, ADR 0069 N13). */
@Component
class LoanChangeChecks(
    private val loans: LoanAccountStore,
    private val versions: LoanProductVersionStore,
    private val today: LoanToday,
) {
    /** The loan that [change] names, or null when the tenant has none of that id. */
    fun loanOf(
        organisationId: UUID,
        change: LoanChange,
    ): LoanAccount? = loans.find(organisationId, change.loanId)

    /** What is pledged for the loan that [application] pays off, or null when it pays none off. */
    fun replacedBy(application: LoanApplication): PledgedLoan? =
        application.change
            ?.takeIf { it.kind.replaces }
            ?.let { loanOf(application.organisationId, it) }
            ?.let(PledgedLoan::of)

    /** Requires [loan] to be one of [memberId] that still runs. */
    fun requireRunning(
        loan: LoanAccount?,
        memberId: UUID,
    ): LoanAccount {
        if (loan == null || loan.memberId != memberId) {
            invalid(
                LoanApplicationErrors.CHANGED_LOAN_INVALID,
                "The member has no such loan.",
                "changes_loan_id",
            )
        }
        if (loan.status != LoanStatus.ACTIVE) {
            conflict(
                LoanApplicationErrors.CHANGED_LOAN_NOT_RUNNING,
                "The loan is closed or cancelled.",
            )
        }
        return loan
    }

    /**
     * The terms that [change] of [loan] goes by on [day]. A new schedule keeps the terms of the
     * loan; a loan that pays it off has those in force of [productId], which has to allow it.
     */
    fun termsFor(
        change: LoanChange,
        loan: LoanAccount,
        productId: UUID,
        day: LocalDate,
    ): LoanProductVersion {
        val organisationId = loan.organisationId
        val own = checkNotNull(versions.find(organisationId, loan.productVersionId))
        if (change.kind != LoanApplicationKind.REFINANCE && own.productId != productId) {
            invalid(
                LoanApplicationErrors.CHANGED_LOAN_INVALID,
                "The loan is of another product; only a refinancing may change it.",
                "loan_product_id",
            )
        }
        if (change.kind.reschedules) return own
        val inForce =
            versions.inForce(organisationId, productId, day) ?: conflict(
                LoanApplicationErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )
        if (!inForce.terms.topUpAllowed) {
            conflict(
                LoanApplicationErrors.TOP_UP_NOT_ALLOWED,
                "A loan of the product pays no earlier loan off.",
            )
        }
        return inForce
    }

    /**
     * Requires [amount] to reach what the change has to carry as things stand today. It is
     * looked at again when the change is carried out, on what is owed then.
     */
    fun requireCovered(
        change: LoanChange,
        loan: LoanAccount,
        amount: BigDecimal,
    ) {
        val position = today.of(loan).loan.position
        val owed = position.owed
        val arrears =
            if (change.kind == LoanApplicationKind.RESTRUCTURE) {
                position.interestDue + owed.fees + owed.penalty
            } else {
                BigDecimal.ZERO
            }
        if (amount < owed.principal + arrears) {
            conflict(
                LoanApplicationErrors.BELOW_WHAT_IS_OWED,
                "The amount is below what is owed on the loan.",
            )
        }
    }
}
