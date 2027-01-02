package com.finaxis.platform.lending.application.product

import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.PenaltyRule

/** The columns a proposal of [terms] states, for the change log. */
internal fun stated(terms: LoanTerms): Map<String, Any?> =
    mapOf(
        "effective_from" to terms.effectiveFrom,
        "amount_min" to terms.amountMin,
        "amount_max" to terms.amountMax,
        "interest_method" to terms.interest.method,
        "annual_rate" to terms.interest.annualRate,
        "late_interest" to terms.interest.late,
        "day_count" to terms.interest.dayCount,
        "frequency" to terms.repayment.frequency,
        "instalments_min" to terms.repayment.instalmentsMin,
        "instalments_max" to terms.repayment.instalmentsMax,
        "principal_grace" to terms.repayment.principalGrace,
        "interest_grace" to terms.repayment.interestGrace,
        "due_day" to terms.repayment.dueDay,
        "first_instalment_days" to terms.repayment.firstInstalmentDays,
        "rounding_step" to terms.repayment.roundingStep,
        "allocation_order" to terms.repayment.allocationOrder.map { it.name },
        "prepayment_mode" to terms.repayment.prepaymentMode,
        "route" to terms.appraisal.route.map { it.name },
        "appraisal_rules" to
            terms.appraisal.rules.map { mapOf("type" to it.type, "limit" to it.limit) },
        "new_member_months" to terms.appraisal.newMemberMonths,
        "security" to
            terms.security.map { mapOf("kind" to it.kind, "cover_percent" to it.coverPercent) },
        "charges" to terms.charges.map(::stated),
        "penalty_rule" to terms.penalty?.let(::stated),
        "acceptance_methods" to terms.offer.acceptanceMethods.map { it.name },
        "offer_days" to terms.offer.days,
        "top_up_allowed" to terms.topUpAllowed,
        "tranches_allowed" to terms.tranchesAllowed,
        "authority_approval_reference" to terms.authorityApprovalReference,
        "mapping_set_id" to terms.mappingSetId,
        "approval_policy_id" to terms.approvalPolicyId,
        "guarantee_release_rule" to terms.guaranteeReleaseRule,
    )

private fun stated(charge: LoanCharge): Map<String, Any?> =
    mapOf(
        "code" to charge.code,
        "name" to charge.name,
        "basis" to charge.basis,
        "value" to charge.value,
        "minimum" to charge.minimum,
        "maximum" to charge.maximum,
        "timing" to charge.timing,
        "role" to charge.role,
    )

private fun stated(penalty: PenaltyRule): Map<String, Any?> =
    mapOf(
        "basis" to penalty.basis,
        "value" to penalty.value,
        "base" to penalty.base,
        "grace_days" to penalty.graceDays,
        "monthly" to penalty.monthly,
        "maximum" to penalty.maximum,
    )
