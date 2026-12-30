package com.finaxis.platform.lending.application.product

import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.domain.AppraisalRule
import com.finaxis.platform.lending.domain.AppraisalRuleType
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.member.application.policy.SocietyLoanRules
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.LendingPolicy
import com.finaxis.platform.regulatory.application.policy.LoanSecurityRule
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * What the market's law and the society's by-laws ask of the terms of a loan product on the day
 * they start (ADR 0069 N1, N5, N11). Terms may be stricter than either, never looser.
 */
@Component
class LoanTermsLegalChecks(
    private val regulations: RegulatoryPolicy,
    private val society: SocietyPolicy,
) {
    /** Requires [terms] to be allowed by the pack and the by-laws of [organisationId]. */
    fun requireLawful(
        organisationId: UUID,
        terms: LoanTerms,
    ) {
        val law = regulations.forTenant(organisationId, terms.effectiveFrom).lending
        requireTerm(law, terms)
        requireNoPrepaymentCharge(law, terms)
        requireSecurity(law, terms)
        if (law.loanProductNeedsAuthority() && terms.authorityApprovalReference == null) {
            invalid(
                LoanProductErrors.AUTHORITY_APPROVAL_REQUIRED,
                "The law asks for the Authority's approval of the product; state its reference.",
                "authority_approval_reference",
            )
        }
        // The daily interest needs both; a missing one is better found now than on a loan.
        law.delinquentInterestCapped()
        law.loanDelinquentAfterDays()
        requireByLaws(organisationId, terms)
    }

    private fun requireTerm(
        law: LendingPolicy,
        terms: LoanTerms,
    ) {
        val repayment = terms.repayment
        if (!repayment.frequency.fitsWithin(repayment.instalmentsMax, law.loanMaxTermMonths())) {
            invalid(
                LoanProductErrors.TERM_TOO_LONG,
                "The most instalments take longer than the law allows a loan to run.",
                "repayment.instalments_max",
            )
        }
    }

    private fun requireNoPrepaymentCharge(
        law: LendingPolicy,
        terms: LoanTerms,
    ) {
        val index = terms.charges.indexOfFirst { it.timing == ChargeTiming.AT_PAYOFF }
        if (!law.loanPrepaymentChargeAllowed() && index >= 0) {
            invalid(
                LoanProductErrors.PREPAYMENT_CHARGE_NOT_ALLOWED,
                "The law allows no charge for paying a loan early.",
                "charges[$index]",
            )
        }
    }

    private fun requireSecurity(
        law: LendingPolicy,
        terms: LoanTerms,
    ) {
        val covered = terms.security.sumOf { it.coverPercent }
        val enough =
            when (law.loanSecurityRule()) {
                LoanSecurityRule.NONE -> true
                LoanSecurityRule.PARTIAL -> covered.signum() > 0
                LoanSecurityRule.FULL -> covered >= FULL_COVER
            }
        if (!enough) {
            invalid(
                LoanProductErrors.SECURITY_INSUFFICIENT,
                "The security asked for covers less of a loan than the law asks.",
                "security",
            )
        }
    }

    private fun requireByLaws(
        organisationId: UUID,
        terms: LoanTerms,
    ) {
        val rules = terms.appraisal.rules
        if (rules.all { it.type == AppraisalRuleType.EXISTING_LOANS }) return
        val asked = society.forTenant(organisationId, terms.effectiveFrom).loanRules
        val index = rules.indexOfFirst { isLooser(it, asked) }
        if (index >= 0) {
            invalid(
                LoanProductErrors.LOOSER_THAN_BYLAW,
                "The by-laws ask for more than this rule does.",
                "appraisal.rules[$index]",
            )
        }
    }

    private fun isLooser(
        rule: AppraisalRule,
        asked: SocietyLoanRules,
    ): Boolean {
        val limit =
            when (rule.type) {
                AppraisalRuleType.DEPOSIT_MULTIPLE -> asked.depositMultiple
                AppraisalRuleType.NET_PAY -> asked.minimumNetPayPercent
                AppraisalRuleType.TENURE -> asked.minimumMembershipMonths?.toBigDecimal()
                AppraisalRuleType.SHARES -> asked.minimumShareCapital?.amount
                AppraisalRuleType.EXISTING_LOANS -> null
            } ?: return false
        val isMost = rule.type == AppraisalRuleType.DEPOSIT_MULTIPLE
        return if (isMost) rule.limit > limit else rule.limit < limit
    }

    private companion object {
        val FULL_COVER = BigDecimal(100)
    }
}
