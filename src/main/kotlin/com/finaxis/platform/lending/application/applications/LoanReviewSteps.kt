package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.domain.LoanApplicationTransition
import com.finaxis.platform.lending.domain.LoanDecision
import com.finaxis.platform.lending.domain.LoanOffer
import com.finaxis.platform.lending.domain.LoanRefusalCode
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.lending.domain.RouteStageType
import com.finaxis.platform.lending.domain.StageRejectionRule
import com.finaxis.platform.lending.domain.StageVerdict
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A decision that was checked, with what it goes by. */
class CheckedDecision(
    val decision: LoanDecision,
    val refusalCode: LoanRefusalCode?,
    /** What the open stage worked out when it is the appraisal. */
    val appraisal: AppraisalResult?,
    val today: LocalDate,
)

/**
 * Takes an application on from a decision: it waits for more people, ends, goes back, moves to its
 * next stage, or is approved and offered (ADR 0069 N4). It checks no permission.
 */
@Component
class LoanReviewSteps(
    private val records: LoanApplicationRecords,
    private val quotes: LoanApplicationQuotes,
    private val appraiser: LoanAppraiser,
    private val checks: LoanDecisionChecks,
    private val offers: LoanOfferCodec,
) {
    /** What becomes of the application of [round] after [checked] was decided at its open stage. */
    fun take(
        round: LoanReviewRound,
        checked: CheckedDecision,
    ): LoanApplication {
        val actorId = checked.decision.decidedBy
        val decisions = round.atOpen + checked.decision
        val verdict =
            StageVerdict.of(
                decisions,
                round.open.quorum,
                round.rule?.rejectionRule ?: StageRejectionRule.ANY_REJECTS,
            )
        if (verdict == RouteStageStatus.OPEN) {
            return records.applications.touch(round.application, actorId)
        }
        records.stages.move(round.application, round.open, verdict, actorId)
        return when (verdict) {
            RouteStageStatus.REJECTED -> reject(round, checked)
            RouteStageStatus.RETURNED -> sendBack(round, checked)
            else -> pass(round, checked, decisions)
        }
    }

    private fun reject(
        round: LoanReviewRound,
        checked: CheckedDecision,
    ): LoanApplication {
        val before = round.application
        val actorId = checked.decision.decidedBy
        records.stages.skipRest(before, actorId)
        return records.states.apply(
            actorId,
            before,
            LoanApplicationTransition.REJECT,
            before.copy(
                review =
                    before.review.copy(
                        decidedOn = checked.today,
                        refusalCode = checked.refusalCode,
                    ),
                statusReason = checked.decision.reason,
            ),
        )
    }

    /** The next round starts from nothing: only the decisions of this one stay. */
    private fun sendBack(
        round: LoanReviewRound,
        checked: CheckedDecision,
    ): LoanApplication {
        val actorId = checked.decision.decidedBy
        records.stages.skipRest(round.application, actorId)
        return records.states.apply(
            actorId,
            round.application,
            LoanApplicationTransition.RETURN,
            round.application.copy(
                review = LoanReview(),
                statusReason = checked.decision.reason,
            ),
        )
    }

    private fun pass(
        round: LoanReviewRound,
        checked: CheckedDecision,
        decisions: List<LoanDecision>,
    ): LoanApplication {
        val before = round.application
        val actorId = checked.decision.decidedBy
        val amount = StageVerdict.amountOf(decisions)
        val quoted = quotes.of(before, amount, checked.today)
        val result = checked.appraisal ?: againFor(before, amount)
        val reviewed =
            records.reviews.review(
                before.copy(
                    flags = result?.flags ?: before.flags,
                    review =
                        before.review.copy(
                            approvedAmount = amount.takeIf { it < before.request.amount },
                            appraisal = result?.appraisal,
                            appraisedBy =
                                if (checked.appraisal == null) {
                                    before.review.appraisedBy
                                } else {
                                    actorId
                                },
                        ),
                ),
                checked.appraisal?.figures,
                actorId,
            )
        if (opensNext(round, reviewed, quoted.quote.principal, actorId)) return reviewed
        checks.requireSettled(
            checkNotNull(result) { "A loan was approved without an appraisal." },
            round.overridden + decisions.flatMap { it.overridden },
        )
        return offer(reviewed, amount, quoted, checked)
    }

    /**
     * The stored appraisal judged for [amount], on the day it was made: its figures and limits are
     * of that day, and so is the loan it is shown with.
     */
    private fun againFor(
        application: LoanApplication,
        amount: BigDecimal,
    ): AppraisalResult? =
        application.review.appraisal?.let {
            appraiser.again(application, quotes.of(application, amount, it.appraisedOn))
        }

    /** Picks the policy's stages ahead again and opens the next one; false when none is left. */
    private fun opensNext(
        round: LoanReviewRound,
        application: LoanApplication,
        principal: BigDecimal,
        actorId: UUID,
    ): Boolean {
        val wanted = round.ahead(principal, application.flags)
        val rows = wanted.map(round.rules::getValue)
        val (ofPolicy, ofProduct) = round.waiting.partition { it.policyStageId != null }
        if (ofPolicy.map { it.policyStageId } != rows) {
            ofPolicy.forEach {
                records.stages.move(application, it, RouteStageStatus.SKIPPED, actorId)
            }
            records.stages.append(
                application,
                wanted.map {
                    PlannedStage(RouteStageType.of(it.type), round.rules.getValue(it), it.quorum)
                },
                actorId,
            )
        }
        val next =
            ofProduct.firstOrNull() ?: records.stages.of(application).firstOrNull {
                it.round == application.round && it.status == RouteStageStatus.WAITING
            } ?: return false
        records.stages.move(application, next, RouteStageStatus.OPEN, actorId)
        return true
    }

    private fun offer(
        reviewed: LoanApplication,
        amount: BigDecimal,
        quoted: QuotedApplication,
        checked: CheckedDecision,
    ): LoanApplication {
        val actorId = checked.decision.decidedBy
        val approved =
            records.states.apply(
                actorId,
                reviewed,
                LoanApplicationTransition.APPROVE,
                reviewed.copy(
                    review =
                        reviewed.review.copy(
                            approvedAmount = amount,
                            decidedOn = checked.today,
                        ),
                    statusReason = null,
                ),
            )
        val terms = quoted.version.terms
        val content = LoanOffer.of(quoted.quote, terms, reviewed.currencyCode)
        return records.states.apply(
            actorId,
            approved,
            LoanApplicationTransition.OFFER,
            approved.copy(
                offer = offers.seal(content, checked.today.plusDays(terms.offer.days.toLong())),
            ),
        )
    }
}
