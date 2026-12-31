package com.finaxis.platform.lending.domain

import com.finaxis.platform.lending.SecurityKind

/** What the appraisal and the security of every loan product have to be (ADR 0069 N5, N11). */
internal object AppraisalTermsRules {
    private const val MAXIMUM_NEW_MEMBER_MONTHS = 120

    /** The first thing wrong with the appraisal of [terms], or null. */
    fun problemWith(
        terms: LoanTerms,
        currencyCode: String,
    ): TermsProblem? =
        problemOfRules(terms.appraisal, currencyCode)
            ?: problemOfRoute(terms)
            ?: problemOfSecurity(terms.security)

    private fun problemOfRules(
        appraisal: AppraisalTerms,
        currencyCode: String,
    ): TermsProblem? {
        val rules = appraisal.rules
        val months = appraisal.newMemberMonths
        return unless(
            rules.distinctBy { it.type }.size == rules.size,
            "appraisal.rules",
            "Each rule is stated once.",
        ) ?: rules.withIndex().firstNotNullOfOrNull { (index, rule) ->
            unless(
                isLimit(rule, currencyCode),
                "appraisal.rules[$index]",
                "The limit is not one of its rule.",
            )
        } ?: unless(
            months == null || months in 1..MAXIMUM_NEW_MEMBER_MONTHS,
            "appraisal.new_member_months",
            "A member is new for 1 to 120 months.",
        )
    }

    private fun isLimit(
        rule: AppraisalRule,
        currencyCode: String,
    ): Boolean {
        val largest = rule.type.largest ?: return isAmount(rule.limit, currencyCode)
        return rule.limit.signum() > 0 &&
            rule.limit <= largest &&
            hasPercentScale(rule.limit) &&
            (!rule.type.whole || rule.limit.stripTrailingZeros().scale() <= 0)
    }

    private fun problemOfRoute(terms: LoanTerms): TermsProblem? {
        val route = terms.appraisal.route
        val kinds = terms.security.map { it.kind }
        val confirmed = ProductStage.SECURITY_CONFIRMATION in route
        return unless(
            ProductStage.APPRAISAL in route && route.toSet().size == route.size,
            "appraisal.route",
            "The route has the appraisal, and no stage twice.",
        ) ?: unless(
            confirmed || kinds.all { it == SecurityKind.DEPOSITS },
            "appraisal.route",
            "Guarantors and collateral need the stage that confirms them.",
        ) ?: unless(
            !confirmed || kinds.isNotEmpty(),
            "appraisal.route",
            "There is no security to confirm.",
        )
    }

    private fun problemOfSecurity(security: List<SecurityRequirement>): TermsProblem? =
        unless(
            security.distinctBy { it.kind }.size == security.size,
            "security",
            "Each kind of security is stated once.",
        ) ?: security.withIndex().firstNotNullOfOrNull { (index, asked) ->
            unless(
                isPercent(asked.coverPercent),
                "security[$index]",
                "The cover is a percent above 0 and up to 100.",
            )
        }
}
