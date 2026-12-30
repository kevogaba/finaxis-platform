package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.query.LoanApplicationSight
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanDecision
import com.finaxis.platform.lending.domain.RouteStageType
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

/** An application under review, locked, with what an act on it goes by. */
class LockedReview(
    val round: LoanReviewRound,
    val standing: MemberStanding?,
    val today: LocalDate,
)

/**
 * How a decision reaches an application: the caller sees it, and who may decide follows from the
 * stage that is open. The member is locked first, then the application, then the business date.
 */
@Component
class LoanReviewPermissionGuard(
    private val sight: LoanApplicationSight,
    private val access: LoanApplicationPermissionGuard,
    private val applications: LoanApplicationStore,
    private val rounds: LoanReviewRounds,
    private val standings: MemberStandings,
    private val tenants: LendingTenantLookup,
) {
    /** The application at the version the caller read, if [actor] sees it and it is in review. */
    fun lock(
        actor: LendingActor,
        target: LoanApplicationTarget,
    ): LockedReview {
        val organisationId = actor.organisationId
        val seen = sight.find(actor, target.id)
        val standing = standings.lockForAct(organisationId, seen.memberId)
        val application =
            checkNotNull(applications.find(organisationId, target.id, forUpdate = true))
        access.requireCurrent(application, target, setOf(LoanApplicationStatus.IN_REVIEW))
        return LockedReview(
            rounds.of(application),
            standing,
            tenants.requireBusinessDate(organisationId, lock = true),
        )
    }
}

/** Checks what a person says at the open stage, by the rules of the stage and the appraisal. */
@Component
class LoanDecisionJudge(
    private val authority: LoanDecisionAuthority,
    private val checks: LoanDecisionChecks,
    private val quotes: LoanApplicationQuotes,
    private val appraiser: LoanAppraiser,
) {
    /** The decision of [actor], or a refusal. */
    fun judge(
        actor: LendingActor,
        command: DecideLoanCommand,
        review: LockedReview,
    ): CheckedDecision {
        val round = review.round
        authority.requireMayDecide(actor, round, review.today)
        val reason = checks.requireSound(command, round)
        val amount = command.given.amount ?: round.application.amount
        val appraisal =
            if (command.given.outcome.agrees) agreed(actor, command, review, amount) else null
        return CheckedDecision(
            decision =
                LoanDecision(
                    stageId = round.open.id,
                    decidedBy = actor.actorId,
                    outcome = command.given.outcome,
                    amount = amount,
                    overridden = command.given.overridden,
                    reason = reason,
                    decidedAt = Instant.now(),
                ),
            refusalCode = command.given.refusalCode,
            appraisal = appraisal,
            today = review.today,
        )
    }

    /** Requires that a yes to [amount] is possible; returns the appraisal when this stage is it. */
    private fun agreed(
        actor: LendingActor,
        command: DecideLoanCommand,
        review: LockedReview,
        amount: BigDecimal,
    ): AppraisalResult? {
        val round = review.round
        checks.requireEligible(review.standing)
        val quoted = quotes.of(round.application, amount, review.today)
        val principal = quoted.quote.principal
        checks.requireSecured(round, quoted)
        if (round.open.type == RouteStageType.APPRAISAL) {
            return appraiser
                .appraise(round.application, quoted, review.today)
                .also(checks::requireLawful)
        }
        authority.requireWithinLimit(actor, round, principal)
        appraiser.again(round.application, quoted)?.let {
            checks.requireOverrides(command, round, it, principal)
        }
        return null
    }
}

/**
 * Decides on loan applications at the stage that is open (#608, ADR 0069 N2 to N5). The permission
 * follows from the stage, and everybody who decides on one application is a different person.
 */
@Service
class LoanDecisionService(
    private val reviews: LoanReviewPermissionGuard,
    private val judge: LoanDecisionJudge,
    private val decisions: LoanDecisionStore,
    private val steps: LoanReviewSteps,
    private val auditService: AuditService,
) {
    /** Records what [actor] says at the open stage and takes the application on from there. */
    @Transactional
    fun decide(
        actor: LendingActor,
        command: DecideLoanCommand,
    ): LoanApplication {
        val review = reviews.lock(actor, command.target)
        val open = review.round.open
        val checked = judge.judge(actor, command, review)
        decisions.insert(review.round.application, checked.decision, open.type.permission)
        val taken = steps.take(review.round, checked)
        auditService.record(
            LendingAuditCommands.created(
                actionAt(open.type),
                actor.actorId,
                taken,
                buildMap {
                    put("stageType", open.type.name)
                    put("outcome", command.given.outcome.name)
                    if (command.given.overridden.isNotEmpty()) {
                        put(
                            "overriddenRules",
                            command.given.overridden
                                .sorted()
                                .joinToString(),
                        )
                    }
                    command.given.refusalCode?.let { put("refusalReason", it.name) }
                },
            ),
        )
        return taken
    }
}
