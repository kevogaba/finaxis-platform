package com.finaxis.platform.lending.application.policy

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingErrors
import com.finaxis.platform.lending.application.fitsText
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.requireWithinAYear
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
        requireNamed(terms)
        val today = tenants.requireBusinessDate(organisationId, lock)
        if (terms.effectiveFrom.isBefore(today)) {
            invalid(
                LendingErrors.EFFECTIVE_FROM_PAST,
                "The policy must start on or after the business date.",
            )
        }
        requireWithinAYear(terms.effectiveFrom, today)
        if (predecessor != null && terms.effectiveFrom <= predecessor.terms.effectiveFrom) {
            invalid(
                LendingErrors.STARTS_BEFORE_PREDECESSOR,
                "The policy must start after the approved version it follows.",
            )
        }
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

    private fun requireNamed(terms: LoanPolicyTerms) {
        if (!CODE.matches(terms.code)) {
            invalid(
                LendingErrors.FIELD_INVALID,
                "The code is up to 20 capital letters, digits and underscores, and starts with " +
                    "a letter.",
                "code",
            )
        }
        if (!fitsText(terms.name, MAX_NAME_LENGTH)) {
            invalid(LendingErrors.FIELD_INVALID, "The name is 1 to 200 characters.", "name")
        }
    }

    private companion object {
        const val MAX_NAME_LENGTH = 200
        val CODE = Regex("^[A-Z][A-Z0-9_]{0,19}$")
    }
}
