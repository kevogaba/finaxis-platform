package com.finaxis.platform.lending.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanFilter
import com.finaxis.platform.lending.application.accounts.LoanToday
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationErrors
import com.finaxis.platform.lending.application.applications.LoanChangeChecks
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.payout.HeldPayout
import com.finaxis.platform.lending.application.payout.LoanPayerAuthority
import com.finaxis.platform.lending.application.payout.LoanPayoutPlanner
import com.finaxis.platform.lending.application.payout.LoanToClear
import com.finaxis.platform.lending.application.payout.PayerBar
import com.finaxis.platform.lending.application.payout.PlannedPayout
import com.finaxis.platform.lending.application.repayment.LoanRepaymentReader
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Reads the loans that a payout would change, as they are today. It locks and writes nothing. */
@Component
class LoanPayoutReader(
    private val loans: LoanAccountStore,
    private val today: LoanToday,
    private val changes: LoanChangeChecks,
    private val repayable: LoanRepaymentReader,
) {
    /** The loan of [application] that an earlier payout opened, or null before the first. */
    fun loanOf(application: LoanApplication): LoanAccount? =
        loans
            .list(
                application.organisationId,
                LoanFilter(applicationId = application.id),
                branches = null,
                page = 0,
                size = 1,
            ).items
            .singleOrNull()
            // An earlier try that never reached the member; another payout opens a new loan.
            ?.takeIf { it.status != LoanStatus.CANCELLED }
            ?.let { today.of(it).loan }

    /** The loan that the first payout of [application] pays off, or null when it pays none off. */
    fun replacedBy(application: LoanApplication): LoanToClear? {
        val loanId = application.replacedLoanId ?: return null
        val loan = loans.find(application.organisationId, loanId)
        return LoanToClear.of(
            repayable.of(changes.requireRunning(loan, application.memberId)),
        )
    }
}

/** What a payout of an application would come to today. */
data class LoanPayoutOutlook(
    val application: LoanApplication,
    val planned: PlannedPayout,
    /** Why the caller may not be the one who pays it out; null when they may. */
    val bar: PayerBar?,
) {
    override fun toString(): String = "LoanPayoutOutlook(application=$application)"
}

/**
 * What paying an accepted loan out would come to, before anybody does (#610): `loan.view` at the
 * application's branch. It refuses whatever the payout itself would.
 */
@Service
class LoanPayoutOutlookQueryService(
    private val sight: LoanApplicationSight,
    private val reader: LoanPayoutReader,
    private val planner: LoanPayoutPlanner,
    private val authority: LoanPayerAuthority,
    private val standings: MemberStandings,
    private val tenants: LendingTenantLookup,
) {
    /** What paying [amount], or all that is left, of the application [id] would come to. */
    @GatedRead
    @Transactional(readOnly = true)
    fun of(
        actor: LendingActor,
        id: UUID,
        amount: BigDecimal?,
    ): LoanPayoutOutlook {
        val application = sight.find(actor, id)
        if (application.status !in PAYABLE) {
            conflict(
                LoanApplicationErrors.WRONG_STATE,
                "The application is not in a state that allows this.",
            )
        }
        val today = tenants.requireBusinessDate(actor.organisationId)
        val standing = standings.of(actor.organisationId, application.memberId)
        val loan = reader.loanOf(application)
        val replaced = if (loan == null) reader.replacedBy(application) else null
        return LoanPayoutOutlook(
            application,
            planner.plan(HeldPayout(application, standing, today), loan, amount, replaced),
            authority.barOf(actor.actorId, application, today),
        )
    }

    private companion object {
        val PAYABLE = setOf(LoanApplicationStatus.ACCEPTED, LoanApplicationStatus.DISBURSED)
    }
}
