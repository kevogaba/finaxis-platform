package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.insider.InsiderLookup
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.RouteStageType
import com.finaxis.platform.lending.domain.StageScope
import com.finaxis.platform.member.MemberMandates
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/** The audit action of a decision at a stage of [type]. */
internal fun actionAt(type: RouteStageType): String =
    when (type) {
        RouteStageType.EMPLOYER_CONFIRMATION,
        RouteStageType.APPRAISAL,
        RouteStageType.SECURITY_CONFIRMATION,
        -> LendingAuditActions.STAGE_APPRAISE

        RouteStageType.RECOMMENDATION -> LendingAuditActions.STAGE_RECOMMEND

        RouteStageType.APPROVAL -> LendingAuditActions.STAGE_APPROVE

        RouteStageType.COMMITTEE -> LendingAuditActions.STAGE_COMMITTEE

        RouteStageType.BOARD -> LendingAuditActions.STAGE_BOARD
    }

/**
 * Who may decide at a stage (ADR 0069 N3): somebody with its permission where the policy asks for
 * it, who had no part in the application and no interest in it. No setting of a tenant changes
 * this. A refusal is recorded `DENIED` in a transaction of its own.
 */
@Component
class LoanDecisionAuthority(
    private val guard: LendingPermissionGuard,
    private val insiders: InsiderLookup,
    private val mandates: MemberMandates,
    private val limits: AuthorityLimits,
    private val auditService: AuditService,
) {
    /** Requires that [actor] may decide at the open stage of [round] at all. */
    fun requireMayDecide(
        actor: LendingActor,
        round: LoanReviewRound,
        today: LocalDate,
    ) {
        requirePermission(actor, round)
        val application = round.application
        val tookPart =
            round.deciders +
                setOfNotNull(application.capturedBy, application.submission?.submittedBy)
        if (actor.actorId in tookPart) {
            refuse(
                actor,
                round,
                LoanApplicationErrors.DECIDER_TOOK_PART,
                "Somebody who captured, submitted or already decided on the application may not " +
                    "decide on it.",
            )
        }
        if (isInterested(actor, application, today)) {
            refuse(
                actor,
                round,
                LoanApplicationErrors.DECIDER_IS_INTERESTED,
                "The applicant, somebody who signs for them and somebody related to them may " +
                    "not decide on the application.",
            )
        }
    }

    /**
     * Requires [principal] to be within the actor's own limit when the open stage asks for one. A
     * person without a limit may approve nothing there.
     */
    fun requireWithinLimit(
        actor: LendingActor,
        round: LoanReviewRound,
        principal: BigDecimal,
    ) {
        if (round.rule?.type?.usesAuthorityLimit != true) return
        val outcome =
            limits.check(
                AuthorityLimitQuery(
                    organisationId = actor.organisationId,
                    actorId = actor.actorId,
                    branchId = round.application.branchId,
                    operationClass = AuthorityOperationClass.LOAN_APPROVE,
                    amount = principal,
                    currencyCode = round.application.currencyCode,
                ),
            )
        if (outcome != AuthorityLimitOutcome.WITHIN) {
            refuse(
                actor,
                round,
                LoanApplicationErrors.AUTHORITY_LIMIT,
                "The loan is above your authority limit, or you have none.",
            )
        }
    }

    private fun requirePermission(
        actor: LendingActor,
        round: LoanReviewRound,
    ) {
        val permission = round.open.type.permission
        if (round.rule?.scope == StageScope.TENANT) {
            guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
            return
        }
        val held =
            guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)
        if (!held.covers(round.application.branchId)) {
            throw MissingPermissionException(permission)
        }
    }

    private fun isInterested(
        actor: LendingActor,
        application: LoanApplication,
        today: LocalDate,
    ): Boolean {
        val signatories =
            mandates
                .of(actor.organisationId, application.memberId)
                ?.signatoryMemberIds
                .orEmpty()
        return insiders.isLoginOfOrRelatedTo(
            actor.organisationId,
            actor.actorId,
            signatories + application.memberId,
            today,
        )
    }

    private fun refuse(
        actor: LendingActor,
        round: LoanReviewRound,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            LendingAuditCommands.denied(
                actionAt(round.open.type),
                actor.actorId,
                round.application,
                code,
                mapOf("stageType" to round.open.type.name),
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
