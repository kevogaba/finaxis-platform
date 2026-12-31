package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.requireReason
import com.finaxis.platform.lending.application.security.LoanSecurityChecks
import com.finaxis.platform.lending.domain.AppraisalCheck
import com.finaxis.platform.lending.domain.GivenDecision
import com.finaxis.platform.lending.domain.LoanDecisionRules
import com.finaxis.platform.lending.domain.RouteStageType
import com.finaxis.platform.member.MemberStanding
import org.springframework.stereotype.Component
import java.math.BigDecimal

/** What a person says at the open stage of an application. */
class DecideLoanCommand(
    val target: LoanApplicationTarget,
    val given: GivenDecision,
    /** That they are neither the applicant nor related to them. */
    val noInterestDeclared: Boolean,
    val reason: String?,
)

/** Requires that a decision is one the open stage takes and that the appraisal allows it. */
@Component
class LoanDecisionChecks(
    private val submissions: LoanSubmissionChecks,
    private val security: LoanSecurityChecks,
) {
    /** Requires [command] to be complete and to fit the open stage; returns its reason. */
    fun requireSound(
        command: DecideLoanCommand,
        round: LoanReviewRound,
    ): String? {
        if (!command.noInterestDeclared) {
            invalid(
                LoanApplicationErrors.INTEREST_NOT_DECLARED,
                "Whoever decides states that they are neither the applicant nor related to them.",
                "no_interest_declared",
            )
        }
        LoanDecisionRules
            .problemWith(command.given, round.open.type, round.application.amount)
            ?.let { invalid(LoanApplicationErrors.DECISION_INVALID, it.detail, it.field) }
        val lowers = command.given.amount?.let { it < round.application.amount } == true
        if (lowers && round.application.kind.reschedules) {
            invalid(
                LoanApplicationErrors.DECISION_INVALID,
                "What is owed on a running loan can't be lowered; send the application back.",
                "amount",
            )
        }
        val needed =
            !command.given.outcome.agrees || lowers || command.given.overridden.isNotEmpty()
        return if (needed || command.reason != null) requireReason(command.reason) else null
    }

    /** Requires that the member may take a loan. */
    fun requireEligible(standing: MemberStanding?) = submissions.requireEligible(standing)

    /** Requires the security that the open stage confirms, for the loan as it is [quoted]. */
    fun requireSecured(
        round: LoanReviewRound,
        quoted: QuotedApplication,
    ) {
        if (round.open.type == RouteStageType.SECURITY_CONFIRMATION) {
            security.requireMet(
                round.application,
                quoted.version.terms.security,
                quoted.quote.principal,
            )
        }
    }

    /** Requires that an application may leave its appraisal: the law's own rules passed. */
    fun requireLawful(result: AppraisalResult) {
        val broken = result.appraisal.failed.filterNot { it.overridable }
        if (broken.isNotEmpty()) refuseFailed(broken)
    }

    /**
     * Requires the open stage to deal with what the appraisal [result] fails at this amount: a
     * stage that may override names all of it; one that may not leaves it to a later one.
     */
    fun requireOverrides(
        command: DecideLoanCommand,
        round: LoanReviewRound,
        result: AppraisalResult,
        principal: BigDecimal,
    ) {
        val rule = round.rule ?: return
        val pending = result.appraisal.failed - round.overridden
        val mayOverride = rule.mayOverrideAppraisal
        when {
            !mayOverride && command.given.overridden.isNotEmpty() -> {
                invalid(
                    LoanApplicationErrors.DECISION_INVALID,
                    "This stage may not approve against the appraisal.",
                    OVERRIDDEN_RULES,
                )
            }

            mayOverride && command.given.overridden != pending -> {
                invalid(
                    LoanApplicationErrors.DECISION_INVALID,
                    "Name exactly the rules that the appraisal fails and nobody approved " +
                        "against yet: ${pending.sorted().joinToString().ifEmpty { "none" }}.",
                    OVERRIDDEN_RULES,
                )
            }

            !mayOverride && pending.isNotEmpty() && rule.type.decides &&
                round.ahead(principal, result.flags).none { it.mayOverrideAppraisal } -> {
                refuseFailed(pending)
            }
        }
    }

    /** Requires that nothing the appraisal [result] fails is left once the last stage passed. */
    fun requireSettled(
        result: AppraisalResult,
        overridden: Set<AppraisalCheck>,
    ) {
        val left = result.appraisal.failed - overridden
        if (left.isNotEmpty()) refuseFailed(left)
    }

    private fun refuseFailed(rules: Collection<AppraisalCheck>): Nothing =
        conflict(
            LoanApplicationErrors.APPRAISAL_FAILED,
            "The appraisal fails a rule that cannot be approved against here: " +
                "${rules.sorted().joinToString()}.",
        )

    private companion object {
        const val OVERRIDDEN_RULES = "overridden_rules"
    }
}
