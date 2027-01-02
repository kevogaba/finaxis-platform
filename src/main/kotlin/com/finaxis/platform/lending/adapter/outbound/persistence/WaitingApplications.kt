package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.APPROVAL_POLICY_STAGE
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_STAGE
import com.finaxis.platform.jooq.tables.references.LOAN_DECISION
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.application.applications.DecisionReach
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.lending.domain.RouteStageType
import com.finaxis.platform.lending.domain.StageScope
import org.jooq.Condition
import org.jooq.impl.DSL
import java.util.UUID

/** An application that the person of [reach] may still decide on: no part in it, no interest. */
internal fun waitsFor(reach: DecisionReach): Condition =
    DSL.and(
        LOAN_APPLICATION.CAPTURED_BY.ne(reach.actorId),
        LOAN_APPLICATION.SUBMITTED_BY.isDistinctFrom(reach.actorId),
        if (reach.closedTo.isEmpty()) {
            DSL.noCondition()
        } else {
            LOAN_APPLICATION.MEMBER_ID.notIn(reach.closedTo)
        },
        notAbout(reach.closedCredits),
        DSL.exists(openStage(reach)),
        DSL.notExists(decided(reach.actorId)),
    )

/** Neither one of the applications of [credits] nor an application about one of their loans. */
private fun notAbout(credits: Set<SecuredCredit>): Condition {
    val applications = credits.mapNotNull { it.applicationId }
    val loans = credits.mapNotNull { it.loanId }
    return DSL.and(
        if (applications.isEmpty()) {
            DSL.noCondition()
        } else {
            LOAN_APPLICATION.ID.notIn(applications)
        },
        if (loans.isEmpty()) {
            DSL.noCondition()
        } else {
            LOAN_APPLICATION.CHANGES_LOAN_ID.isNull
                .or(LOAN_APPLICATION.CHANGES_LOAN_ID.notIn(loans))
        },
    )
}

private fun openStage(reach: DecisionReach) =
    DSL
        .selectOne()
        .from(LOAN_APPLICATION_STAGE)
        .leftJoin(APPROVAL_POLICY_STAGE)
        .on(APPROVAL_POLICY_STAGE.ORGANISATION_ID.eq(LOAN_APPLICATION_STAGE.ORGANISATION_ID))
        .and(APPROVAL_POLICY_STAGE.ID.eq(LOAN_APPLICATION_STAGE.APPROVAL_POLICY_STAGE_ID))
        .where(ofApplication())
        .and(LOAN_APPLICATION_STAGE.STATUS.eq(RouteStageStatus.OPEN.name))
        .and(DSL.or(reach.stages.map { (type, branches) -> covers(type, branches) }))

/** A stage that the policy keeps for the whole tenant needs a grant for the whole tenant. */
private fun covers(
    type: RouteStageType,
    branches: Set<UUID>?,
): Condition {
    val ofType = LOAN_APPLICATION_STAGE.STAGE_TYPE.eq(type.name)
    if (branches == null) return ofType
    return ofType
        .and(LOAN_APPLICATION.BRANCH_ID.`in`(branches))
        .and(APPROVAL_POLICY_STAGE.SCOPE.isDistinctFrom(StageScope.TENANT.name))
}

private fun decided(actorId: UUID) =
    DSL
        .selectOne()
        .from(LOAN_DECISION)
        .join(LOAN_APPLICATION_STAGE)
        .on(LOAN_APPLICATION_STAGE.ORGANISATION_ID.eq(LOAN_DECISION.ORGANISATION_ID))
        .and(LOAN_APPLICATION_STAGE.ID.eq(LOAN_DECISION.LOAN_APPLICATION_STAGE_ID))
        .where(ofApplication())
        .and(LOAN_APPLICATION_STAGE.ROUND.eq(LOAN_APPLICATION.ROUND))
        .and(LOAN_DECISION.DECIDED_BY.eq(actorId))

private fun ofApplication(): Condition =
    LOAN_APPLICATION_STAGE.ORGANISATION_ID
        .eq(LOAN_APPLICATION.ORGANISATION_ID)
        .and(LOAN_APPLICATION_STAGE.LOAN_APPLICATION_ID.eq(LOAN_APPLICATION.ID))
