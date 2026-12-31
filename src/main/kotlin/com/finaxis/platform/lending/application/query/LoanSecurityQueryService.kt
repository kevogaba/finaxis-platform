package com.finaxis.platform.lending.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.applications.LoanApplicationErrors
import com.finaxis.platform.lending.application.applications.LoanApplicationQuotes
import com.finaxis.platform.lending.application.applications.LoanReviewStore
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.security.LoanSecurityChecks
import com.finaxis.platform.lending.application.security.SecurityFinding
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The gated read of the security an application needs and has (#613): `loan.view` at its branch. It
 * tells what is missing, never an amount.
 */
@Service
class LoanSecurityQueryService(
    private val sight: LoanApplicationSight,
    private val reviews: LoanReviewStore,
    private val quotes: LoanApplicationQuotes,
    private val security: LoanSecurityChecks,
    private val tenants: LendingTenantLookup,
) {
    /** Where each kind of security stands today, for the offer or for what is asked so far. */
    @GatedRead
    @Transactional(readOnly = true)
    fun findings(
        actor: LendingActor,
        applicationId: UUID,
    ): List<SecurityFinding> {
        val application = sight.find(actor, applicationId)
        if (application.status !in BEFORE_PAYOUT) {
            conflict(
                LoanApplicationErrors.WRONG_STATE,
                "The application is not in a state that allows this.",
            )
        }
        val offer = reviews.offer(application)
        if (offer != null) {
            return security.findings(application, offer.terms.security, offer.amounts.principal)
        }
        val today = tenants.requireBusinessDate(actor.organisationId)
        val quoted = quotes.of(application, application.amount, today)
        return security.findings(
            application,
            quoted.version.terms.security,
            quoted.quote.principal,
        )
    }

    private companion object {
        val BEFORE_PAYOUT =
            setOf(
                LoanApplicationStatus.DRAFT,
                LoanApplicationStatus.IN_REVIEW,
                LoanApplicationStatus.OFFERED,
                LoanApplicationStatus.ACCEPTED,
            )
    }
}
