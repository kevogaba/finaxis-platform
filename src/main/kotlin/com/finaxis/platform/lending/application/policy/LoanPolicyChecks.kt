package com.finaxis.platform.lending.application.policy

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingErrors
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.requireNamed
import com.finaxis.platform.lending.application.requireStart
import com.finaxis.platform.lending.domain.LoanPolicyRules
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * What a policy has to satisfy (ADR 0069 N2), checked at proposal and again at approval, because
 * the law, the date and the version before it may all have moved in between.
 */
@Component
class LoanPolicyChecks(
    private val regulations: RegulatoryPolicy,
    private val tenants: LendingTenantLookup,
) {
    /**
     * Requires [terms] to start from the business date to one year after it, and after
     * [predecessor], and its stages to be a policy that the pack in force on that start allows.
     * With [lock] the business date is held until the transaction ends.
     */
    fun requireAdmissible(
        organisationId: UUID,
        terms: LoanPolicyTerms,
        predecessor: LoanApprovalPolicy?,
        lock: Boolean,
    ) {
        requireNamed(terms.code, terms.name)
        requireStart(
            terms.effectiveFrom,
            tenants.requireBusinessDate(organisationId, lock),
            predecessor?.terms?.effectiveFrom,
        )
        val committeeRequired =
            regulations
                .forTenant(organisationId, terms.effectiveFrom)
                .lending
                .loanCommitteeRequired()
        val currency = checkNotNull(tenants.functionalCurrency(organisationId))
        LoanPolicyRules.problemWith(terms.stages, currency, committeeRequired)?.let { problem ->
            invalid(
                LendingErrors.POLICY_STAGES_INVALID,
                problem.detail,
                problem.stage?.let { "stages[$it]" } ?: "stages",
            )
        }
    }
}
