package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** What a person says at a stage. */
enum class DecisionOutcome(
    /** Whether it is a yes. */
    val agrees: Boolean,
) {
    /** What the product's own stage checks is in order. */
    CONFIRM(true),

    /** The loan should be approved. */
    RECOMMEND(true),

    /** The loan is approved. */
    APPROVE(true),

    /** The loan is refused, for good. */
    REJECT(false),

    /** Something has to be put right: the application becomes a draft again. */
    RETURN(false),
    ;

    /** The yes of each kind of stage. */
    companion object {
        /** What a person who agrees says at a stage of [type]. */
        fun yesOf(type: RouteStageType): DecisionOutcome =
            when {
                type.ofProduct -> CONFIRM
                type == RouteStageType.RECOMMENDATION -> RECOMMEND
                else -> APPROVE
            }
    }
}

/** Why a loan is refused, in words that may be told to the member. */
enum class LoanRefusalCode {
    /** The income does not carry the instalments. */
    INCOME_TOO_LOW,

    /** The deposits do not carry the amount. */
    DEPOSITS_TOO_LOW,

    /** The share capital is too low. */
    SHARES_TOO_LOW,

    /** The membership is too short. */
    MEMBERSHIP_TOO_SHORT,

    /** The member owes too much already. */
    TOO_MUCH_DEBT,

    /** The member is behind with a loan, or was. */
    REPAYMENT_HISTORY,

    /** The security is not enough. */
    SECURITY_INSUFFICIENT,

    /** What the application says is not proven. */
    INFORMATION_NOT_PROVEN,

    /** The purpose is not one the society lends for. */
    PURPOSE_NOT_FINANCED,

    /** The society has no money to lend for it now. */
    FUNDS_NOT_AVAILABLE,

    /** Another reason; the written one says which. */
    OTHER,
}

/** What one person decided at one stage (`loan_decision`). */
data class LoanDecision(
    val stageId: UUID,
    val decidedBy: UUID,
    val outcome: DecisionOutcome,
    /** The amount they agreed to, or had before them. */
    val amount: BigDecimal,
    /** The failed rules they approved against. */
    val overridden: Set<AppraisalCheck>,
    val reason: String?,
    val decidedAt: Instant,
) {
    override fun toString(): String = "LoanDecision(stageId=$stageId, outcome=$outcome)"
}

/** Where the decisions of a stage leave it. */
object StageVerdict {
    /**
     * What becomes of a stage that asks for [quorum] people after [decisions], in the state it
     * then has; `OPEN` while it waits for more.
     */
    fun of(
        decisions: List<LoanDecision>,
        quorum: Int,
        rule: StageRejectionRule,
    ): RouteStageStatus {
        val rejections = decisions.count { it.outcome == DecisionOutcome.REJECT }
        val refused =
            when (rule) {
                StageRejectionRule.ANY_REJECTS -> rejections > 0
                StageRejectionRule.MAJORITY -> rejections * 2 > quorum
            }
        return when {
            decisions.any { it.outcome == DecisionOutcome.RETURN } -> RouteStageStatus.RETURNED
            refused -> RouteStageStatus.REJECTED
            decisions.count { it.outcome.agrees } >= quorum -> RouteStageStatus.PASSED
            else -> RouteStageStatus.OPEN
        }
    }

    /** What the people who agreed all agreed to: the lowest of their amounts. */
    fun amountOf(decisions: List<LoanDecision>): BigDecimal =
        decisions.filter { it.outcome.agrees }.minOf { it.amount }
}

/** Where a route stands when its remaining stages are picked again. */
data class RouteProgress(
    /** The policy's stage that decides now; null at a stage of the product. */
    val current: PolicyStage?,
    /** The policy's stages that passed in this round, the current one included. */
    val passed: Set<PolicyStage>,
)

/**
 * The stages of a policy that are still ahead of a loan of [amount] with [flags]: those after the
 * current one, and at its own place in the order the alternatives to it as long as it decided
 * nothing. A lower amount never leaves out a committee or a board that has not looked at the loan:
 * where the stages of the lower amount ask for one earlier in the order, it still has its turn.
 * When all that would leave the loan without anybody who decides on it, every stage that applies
 * and has not passed counts.
 */
fun stagesAhead(
    stages: List<PolicyStage>,
    progress: RouteProgress,
    amount: BigDecimal,
    flags: Set<LoanFlag>,
): List<PolicyStage> {
    val open = routeOf(stages, amount, flags).filterNot { it in progress.passed }
    val current = progress.current ?: return open
    val next =
        open.filter {
            it.sequence > current.sequence ||
                (it.sequence == current.sequence && !current.type.decides)
        }
    val heard = (progress.passed + next).map { it.type }.toSet()
    val ahead = open.filter { it in next || (it.type.collective && it.type !in heard) }
    val decided = (progress.passed + ahead).any { it.type.decides }
    return if (decided) ahead else open
}

/** What a person says at a stage, before anybody looked whether it fits. */
class GivenDecision(
    val outcome: DecisionOutcome,
    /** Less than what is on the table; null to agree to it. */
    val amount: BigDecimal?,
    /** The failed rules they approve against. */
    val overridden: Set<AppraisalCheck>,
    val refusalCode: LoanRefusalCode?,
)

/** What a decision has to look like. Pure. */
object LoanDecisionRules {
    /** What is wrong with [given] at a stage of [type] while [current] is on the table, or null. */
    fun problemWith(
        given: GivenDecision,
        type: RouteStageType,
        current: BigDecimal,
    ): TermsProblem? =
        unless(
            !given.outcome.agrees || given.outcome == DecisionOutcome.yesOf(type),
            "outcome",
            "The stage takes ${DecisionOutcome.yesOf(type)}, REJECT or RETURN.",
        ) ?: unless(
            (given.outcome == DecisionOutcome.REJECT) == (given.refusalCode != null),
            "refusal_code",
            "A refusal code goes with REJECT, and only with it.",
        ) ?: unless(
            given.amount == null || given.outcome.agrees,
            "amount",
            "Only a yes names an amount.",
        ) ?: unless(
            given.amount == null || given.amount <= current,
            "amount",
            "The amount is above the one on the table. To lend more, return the application.",
        ) ?: unless(
            given.overridden.isEmpty() || given.outcome == DecisionOutcome.APPROVE,
            "overridden_rules",
            "Only an approval goes against the appraisal.",
        )
}
