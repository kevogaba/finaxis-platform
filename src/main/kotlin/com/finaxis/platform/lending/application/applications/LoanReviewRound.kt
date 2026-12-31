package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.domain.AppraisalCheck
import com.finaxis.platform.lending.domain.LoanDecision
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.PolicyStage
import com.finaxis.platform.lending.domain.RouteProgress
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.lending.domain.stagesAhead
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * The current round of a locked application that is being reviewed: its stages and what was
 * decided at them. [rules] are the stages of the policy version it goes through, by row.
 */
class LoanReviewRound(
    val application: LoanApplication,
    allStages: List<RouteStage>,
    allDecisions: List<LoanDecision>,
    val rules: Map<PolicyStage, UUID>,
) {
    private val stages = allStages.filter { it.round == application.round }
    private val decisions =
        stages.map { it.id }.toSet().let { ids -> allDecisions.filter { it.stageId in ids } }
    private val passed = stages.filter { it.status == RouteStageStatus.PASSED }
    private val byRow = rules.entries.associate { (rule, row) -> row to rule }

    /** The stage whose turn it is. */
    val open: RouteStage = stages.single { it.status == RouteStageStatus.OPEN }

    /** The policy's stage that [open] stands for; null when the product asks for it. */
    val rule: PolicyStage? = ruleOf(open)

    /** What was decided at [open] so far. */
    val atOpen: List<LoanDecision> = decisions.filter { it.stageId == open.id }

    /** The stages that still wait, in order. */
    val waiting: List<RouteStage> = stages.filter { it.status == RouteStageStatus.WAITING }

    /** Everybody who decided anything in this round. */
    val deciders: Set<UUID> = decisions.map { it.decidedBy }.toSet()

    /** The failed rules that a stage already approved against. */
    val overridden: Set<AppraisalCheck> =
        passed
            .map { it.id }
            .toSet()
            .let { ids -> decisions.filter { it.stageId in ids }.flatMap { it.overridden } }
            .toSet()

    /** The policy's stages ahead of a loan of [principal] with [flags] once [open] has passed. */
    fun ahead(
        principal: BigDecimal,
        flags: Set<LoanFlag>,
    ): List<PolicyStage> =
        stagesAhead(
            rules.keys.toList(),
            RouteProgress(rule, (passed + open).mapNotNull(::ruleOf).toSet()),
            principal,
            flags,
        )

    private fun ruleOf(stage: RouteStage): PolicyStage? = stage.policyStageId?.let(byRow::getValue)
}

/** Reads the round that an application under review is in. */
@Component
class LoanReviewRounds(
    private val records: LoanApplicationRecords,
    private val decisions: LoanDecisionStore,
    private val planner: LoanRoutePlanner,
) {
    /** The round of [application], which the caller holds locked. */
    fun of(application: LoanApplication): LoanReviewRound =
        LoanReviewRound(
            application = application,
            allStages = records.stages.of(application),
            allDecisions = decisions.of(application),
            rules =
                planner.policyStagesOf(
                    application.organisationId,
                    checkNotNull(application.submission).approvalPolicyId,
                ),
        )
}
