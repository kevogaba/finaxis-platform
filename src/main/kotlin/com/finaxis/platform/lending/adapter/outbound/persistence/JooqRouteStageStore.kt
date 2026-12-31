package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanApplicationStageRecord
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_STAGE
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.PlannedStage
import com.finaxis.platform.lending.application.applications.RouteStage
import com.finaxis.platform.lending.application.applications.RouteStageStore
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.lending.domain.RouteStageType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `loan_application_stage` (`V140`), always within one tenant. */
@Component
class JooqRouteStageStore(
    private val dsl: DSLContext,
) : RouteStageStore {
    override fun insert(
        application: LoanApplication,
        stages: List<PlannedStage>,
        actorId: UUID,
    ) {
        dsl
            .batch(
                stages.mapIndexed { index, stage ->
                    insertOne(application, index, stage, actorId)
                },
            ).execute()
    }

    override fun of(application: LoanApplication): List<RouteStage> =
        dsl
            .selectFrom(LOAN_APPLICATION_STAGE)
            .where(ofOne(application))
            .orderBy(LOAN_APPLICATION_STAGE.ROUND, LOAN_APPLICATION_STAGE.SEQUENCE)
            .fetch(::toStage)

    override fun skipRest(
        application: LoanApplication,
        actorId: UUID,
    ) {
        val now = DSL.currentOffsetDateTime()
        dsl
            .update(LOAN_APPLICATION_STAGE)
            .set(LOAN_APPLICATION_STAGE.STATUS, RouteStageStatus.SKIPPED.name)
            .set(LOAN_APPLICATION_STAGE.CLOSED_AT, now)
            .set(LOAN_APPLICATION_STAGE.UPDATED_AT, now)
            .set(LOAN_APPLICATION_STAGE.UPDATED_BY, actorId)
            .set(LOAN_APPLICATION_STAGE.ROW_VERSION, LOAN_APPLICATION_STAGE.ROW_VERSION.plus(1))
            .where(ofOne(application))
            .and(
                LOAN_APPLICATION_STAGE.STATUS.`in`(
                    RouteStageStatus.OPEN.name,
                    RouteStageStatus.WAITING.name,
                ),
            ).execute()
    }

    private fun insertOne(
        application: LoanApplication,
        index: Int,
        stage: PlannedStage,
        actorId: UUID,
    ) = DSL.currentOffsetDateTime().let { now ->
        dsl
            .insertInto(LOAN_APPLICATION_STAGE)
            .set(LOAN_APPLICATION_STAGE.ORGANISATION_ID, application.organisationId)
            .set(LOAN_APPLICATION_STAGE.LOAN_APPLICATION_ID, application.id)
            .set(LOAN_APPLICATION_STAGE.ROUND, application.round.toShort())
            .set(LOAN_APPLICATION_STAGE.SEQUENCE, (index + 1).toShort())
            .set(LOAN_APPLICATION_STAGE.STAGE_TYPE, stage.type.name)
            .set(LOAN_APPLICATION_STAGE.APPROVAL_POLICY_STAGE_ID, stage.policyStageId)
            .set(LOAN_APPLICATION_STAGE.QUORUM, stage.quorum.toShort())
            .set(
                LOAN_APPLICATION_STAGE.STATUS,
                (if (index == 0) RouteStageStatus.OPEN else RouteStageStatus.WAITING).name,
            ).set(
                LOAN_APPLICATION_STAGE.OPENED_AT,
                if (index == 0) now else DSL.castNull(LOAN_APPLICATION_STAGE.OPENED_AT),
            ).set(LOAN_APPLICATION_STAGE.CREATED_AT, now)
            .set(LOAN_APPLICATION_STAGE.CREATED_BY, actorId)
            .set(LOAN_APPLICATION_STAGE.UPDATED_AT, now)
            .set(LOAN_APPLICATION_STAGE.UPDATED_BY, actorId)
    }

    private fun ofOne(application: LoanApplication): Condition =
        LOAN_APPLICATION_STAGE.ORGANISATION_ID
            .eq(application.organisationId)
            .and(LOAN_APPLICATION_STAGE.LOAN_APPLICATION_ID.eq(application.id))

    private fun toStage(row: LoanApplicationStageRecord) =
        RouteStage(
            id = checkNotNull(row.id),
            round = checkNotNull(row.round).toInt(),
            sequence = checkNotNull(row.sequence).toInt(),
            type = RouteStageType.valueOf(checkNotNull(row.stageType)),
            policyStageId = row.approvalPolicyStageId,
            quorum = checkNotNull(row.quorum).toInt(),
            status = RouteStageStatus.valueOf(checkNotNull(row.status)),
            openedAt = row.openedAt?.toInstant(),
            closedAt = row.closedAt?.toInstant(),
        )
}
