package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.LoanQuote
import com.finaxis.platform.lending.domain.LoanQuotes
import com.finaxis.platform.lending.domain.LoanRequest
import com.finaxis.platform.lending.domain.QuoteRequest
import com.finaxis.platform.lending.domain.RequiredApplicationField
import com.finaxis.platform.lending.domain.TermsProblem
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.StandingReason
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What an application has to satisfy before anybody looks at it (ADR 0069 N4). */
@Component
class LoanSubmissionChecks(
    private val regulatory: RegulatoryPolicy,
) {
    /** Requires a member who may take a loan at all. */
    fun requireEligible(standing: MemberStanding?) {
        if (standing == null || standing.restrictions.any { it in NO_LOAN }) {
            conflict(
                LoanApplicationErrors.MEMBER_NOT_ELIGIBLE,
                "The member is suspended or leaving, their identity is not current, or too few " +
                    "of their signatories can sign.",
            )
        }
    }

    /** Requires what every application says, and what the market's law wants it to say. */
    fun requireComplete(
        organisationId: UUID,
        request: LoanRequest,
        finances: ApplicantFinances,
        today: LocalDate,
    ) {
        if (request.insiderDeclared == null) {
            missing("insider_declared")
        }
        if (request.creditConsent != true) {
            invalid(
                LoanApplicationErrors.INCOMPLETE,
                "The applicant has to agree to the use of credit information.",
                "credit_consent",
            )
        }
        regulatory
            .forTenant(organisationId, today)
            .lending
            .loanApplicationRequiredFields()
            .map { RequiredApplicationField.valueOf(it.name) }
            .firstOrNull { !it.isStatedIn(request, finances) }
            ?.let { missing(it.field) }
    }

    /** The last day the market's law gives for a decision on what was handed in [today]. */
    fun decideBy(
        organisationId: UUID,
        today: LocalDate,
    ): LocalDate =
        today.plusDays(
            regulatory.forTenant(organisationId, today).lending.loanDecisionDays(),
        )

    /**
     * The loan [request] asks for under [version], as if it were paid out [today]. A percent is
     * charged on [chargedOn].
     */
    fun requireQuote(
        version: LoanProductVersion,
        request: LoanRequest,
        today: LocalDate,
        chargedOn: BigDecimal = request.amount,
    ): LoanQuote {
        val asked = QuoteRequest(request.amount, request.instalments, today)
        LoanQuotes.problemWith(version.terms, asked, version.currencyCode)?.let(::refuse)
        return LoanQuotes.of(version.terms, asked, version.currencyCode, chargedOn) ?: refuse(
            TermsProblem(
                "The amount is too small for its charges or for so many instalments.",
                "amount",
            ),
        )
    }

    private fun refuse(problem: TermsProblem): Nothing =
        invalid(LoanApplicationErrors.INVALID, problem.detail, problem.field)

    private fun missing(field: String): Nothing =
        invalid(
            LoanApplicationErrors.INCOMPLETE,
            "The application does not say everything it has to.",
            field,
        )

    private companion object {
        val NO_LOAN =
            setOf(
                StandingReason.SUSPENDED,
                StandingReason.EXITING,
                StandingReason.KYC_EXPIRED,
                StandingReason.SIGNATORIES_INSUFFICIENT,
            )
    }
}
