package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.ApprovalPolicyRecord
import com.finaxis.platform.jooq.tables.records.ApprovalPolicyStageRecord
import com.finaxis.platform.jooq.tables.references.APPROVAL_POLICY
import com.finaxis.platform.jooq.tables.references.APPROVAL_POLICY_STAGE
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicy
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicyStore
import com.finaxis.platform.lending.application.policy.LoanPolicyFilter
import com.finaxis.platform.lending.application.policy.LoanPolicyTerms
import com.finaxis.platform.lending.domain.AmountBand
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanStageType
import com.finaxis.platform.lending.domain.PolicyStage
import com.finaxis.platform.lending.domain.StageRejectionRule
import com.finaxis.platform.lending.domain.StageScope
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `approval_policy` and `approval_policy_stage` (`V138`), always within one tenant. */
@Component
class JooqLoanApprovalPolicyStore(
    private val dsl: DSLContext,
) : LoanApprovalPolicyStore {
    override fun insert(
        organisationId: UUID,
        terms: LoanPolicyTerms,
        proposedBy: UUID,
    ): LoanApprovalPolicy {
        val now = DSL.currentOffsetDateTime()
        val row =
            dsl
                .insertInto(APPROVAL_POLICY)
                .set(APPROVAL_POLICY.ORGANISATION_ID, organisationId)
                .set(APPROVAL_POLICY.CODE, terms.code)
                .set(APPROVAL_POLICY.NAME, terms.name)
                .set(APPROVAL_POLICY.VERSION_NUMBER, nextNumber(organisationId, terms.code))
                .set(APPROVAL_POLICY.STATUS, DecisionStatus.PENDING.name)
                .set(APPROVAL_POLICY.EFFECTIVE_FROM, terms.effectiveFrom)
                .set(APPROVAL_POLICY.PROPOSED_BY, proposedBy)
                .set(APPROVAL_POLICY.PROPOSED_AT, now)
                .set(APPROVAL_POLICY.CREATED_AT, now)
                .set(APPROVAL_POLICY.CREATED_BY, proposedBy)
                .set(APPROVAL_POLICY.UPDATED_AT, now)
                .set(APPROVAL_POLICY.UPDATED_BY, proposedBy)
                .returning()
                .fetchSingle()
        val policyId = checkNotNull(row.id)
        dsl
            .batch(
                terms.stages.map { insertStage(organisationId, policyId, it, proposedBy) },
            ).execute()
        return withStages(row)
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): LoanApprovalPolicy? = fetchOne(organisationId, APPROVAL_POLICY.ID.eq(id), forUpdate)

    override fun approved(
        organisationId: UUID,
        code: String,
        forUpdate: Boolean,
    ): LoanApprovalPolicy? =
        fetchOne(
            organisationId,
            APPROVAL_POLICY.CODE
                .eq(code)
                .and(APPROVAL_POLICY.STATUS.eq(DecisionStatus.APPROVED.name)),
            forUpdate,
        )

    override fun inForce(
        organisationId: UUID,
        code: String,
        date: LocalDate,
    ): LoanApprovalPolicy? =
        fetchOne(
            organisationId,
            DSL.and(
                APPROVAL_POLICY.CODE.eq(code),
                APPROVAL_POLICY.STATUS.`in`(
                    DecisionStatus.APPROVED.name,
                    DecisionStatus.SUPERSEDED.name,
                ),
                APPROVAL_POLICY.EFFECTIVE_FROM.le(date),
                APPROVAL_POLICY.EFFECTIVE_TO.isNull.or(APPROVAL_POLICY.EFFECTIVE_TO.ge(date)),
            ),
            forUpdate = false,
        )

    override fun stageIds(
        organisationId: UUID,
        policyId: UUID,
    ): Map<PolicyStage, UUID> =
        dsl
            .selectFrom(APPROVAL_POLICY_STAGE)
            .where(APPROVAL_POLICY_STAGE.ORGANISATION_ID.eq(organisationId))
            .and(APPROVAL_POLICY_STAGE.APPROVAL_POLICY_ID.eq(policyId))
            .fetch()
            .associate { toStage(it) to checkNotNull(it.id) }

    override fun decide(
        policy: LoanApprovalPolicy,
        to: DecisionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean =
        dsl
            .update(APPROVAL_POLICY)
            .set(APPROVAL_POLICY.STATUS, to.name)
            .set(APPROVAL_POLICY.DECIDED_BY, actorId)
            .set(APPROVAL_POLICY.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(APPROVAL_POLICY.DECISION_REASON, reason)
            .set(APPROVAL_POLICY.SELF_APPROVED, policy.decision.approvedByProposer(to, actorId))
            .set(APPROVAL_POLICY.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(APPROVAL_POLICY.UPDATED_BY, actorId)
            .set(APPROVAL_POLICY.ROW_VERSION, APPROVAL_POLICY.ROW_VERSION.plus(1))
            .where(APPROVAL_POLICY.ORGANISATION_ID.eq(policy.organisationId))
            .and(APPROVAL_POLICY.ID.eq(policy.id))
            .and(APPROVAL_POLICY.STATUS.eq(DecisionStatus.PENDING.name))
            .execute() == 1

    override fun supersede(
        policy: LoanApprovalPolicy,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(APPROVAL_POLICY)
            .set(APPROVAL_POLICY.STATUS, DecisionStatus.SUPERSEDED.name)
            .set(APPROVAL_POLICY.EFFECTIVE_TO, effectiveTo)
            .set(APPROVAL_POLICY.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(APPROVAL_POLICY.UPDATED_BY, actorId)
            .set(APPROVAL_POLICY.ROW_VERSION, APPROVAL_POLICY.ROW_VERSION.plus(1))
            .where(APPROVAL_POLICY.ORGANISATION_ID.eq(policy.organisationId))
            .and(APPROVAL_POLICY.ID.eq(policy.id))
            .and(APPROVAL_POLICY.STATUS.eq(DecisionStatus.APPROVED.name))
            .execute() == 1

    override fun list(
        organisationId: UUID,
        filter: LoanPolicyFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanApprovalPolicy> {
        val shown =
            DSL.and(
                listOfNotNull(
                    APPROVAL_POLICY.ORGANISATION_ID.eq(organisationId),
                    filter.code?.let(APPROVAL_POLICY.CODE::eq),
                    filter.status?.let { APPROVAL_POLICY.STATUS.eq(it.name) },
                ),
            )
        val rows =
            dsl
                .selectFrom(APPROVAL_POLICY)
                .where(shown)
                .orderBy(APPROVAL_POLICY.CODE, APPROVAL_POLICY.VERSION_NUMBER.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch()
        val stages = stagesOf(organisationId, rows.map { checkNotNull(it.id) })
        val currency = dsl.currencyOf(organisationId)
        return LendingPage(
            items = rows.map { toPolicy(it, stages[it.id].orEmpty(), currency) },
            totalItems = dsl.fetchCount(APPROVAL_POLICY, shown).toLong(),
        )
    }

    private fun fetchOne(
        organisationId: UUID,
        condition: Condition,
        forUpdate: Boolean,
    ): LoanApprovalPolicy? {
        val select =
            dsl
                .selectFrom(APPROVAL_POLICY)
                .where(APPROVAL_POLICY.ORGANISATION_ID.eq(organisationId))
                .and(condition)
        return (if (forUpdate) select.forUpdate() else select).fetchOne()?.let(::withStages)
    }

    private fun withStages(row: ApprovalPolicyRecord): LoanApprovalPolicy {
        val organisationId = checkNotNull(row.organisationId)
        val stages = stagesOf(organisationId, listOf(checkNotNull(row.id)))
        return toPolicy(row, stages[row.id].orEmpty(), dsl.currencyOf(organisationId))
    }

    private fun nextNumber(
        organisationId: UUID,
        code: String,
    ): Int =
        checkNotNull(
            dsl
                .select(DSL.coalesce(DSL.max(APPROVAL_POLICY.VERSION_NUMBER), 0).plus(1))
                .from(APPROVAL_POLICY)
                .where(APPROVAL_POLICY.ORGANISATION_ID.eq(organisationId))
                .and(APPROVAL_POLICY.CODE.eq(code))
                .fetchSingle()
                .value1(),
        )

    private fun insertStage(
        organisationId: UUID,
        policyId: UUID,
        stage: PolicyStage,
        actorId: UUID,
    ) = dsl
        .insertInto(APPROVAL_POLICY_STAGE)
        .set(APPROVAL_POLICY_STAGE.ORGANISATION_ID, organisationId)
        .set(APPROVAL_POLICY_STAGE.APPROVAL_POLICY_ID, policyId)
        .set(APPROVAL_POLICY_STAGE.SEQUENCE, stage.sequence.toShort())
        .set(APPROVAL_POLICY_STAGE.STAGE_TYPE, stage.type.name)
        .set(APPROVAL_POLICY_STAGE.BAND_FROM, stage.band.above)
        .set(APPROVAL_POLICY_STAGE.BAND_TO, stage.band.upTo)
        .set(
            APPROVAL_POLICY_STAGE.FLAGS,
            stage.flags
                .sorted()
                .map { it.name }
                .toTypedArray(),
        ).set(APPROVAL_POLICY_STAGE.SCOPE, stage.scope.name)
        .set(APPROVAL_POLICY_STAGE.QUORUM, stage.quorum.toShort())
        .set(APPROVAL_POLICY_STAGE.REJECTION_RULE, stage.rejectionRule.name)
        .set(APPROVAL_POLICY_STAGE.USES_AUTHORITY_LIMIT, stage.type.usesAuthorityLimit)
        .set(APPROVAL_POLICY_STAGE.MAY_OVERRIDE_APPRAISAL, stage.mayOverrideAppraisal)
        .set(APPROVAL_POLICY_STAGE.CREATED_AT, DSL.currentOffsetDateTime())
        .set(APPROVAL_POLICY_STAGE.CREATED_BY, actorId)

    private fun stagesOf(
        organisationId: UUID,
        policyIds: List<UUID>,
    ): Map<UUID?, List<PolicyStage>> =
        dsl
            .selectFrom(APPROVAL_POLICY_STAGE)
            .where(APPROVAL_POLICY_STAGE.ORGANISATION_ID.eq(organisationId))
            .and(APPROVAL_POLICY_STAGE.APPROVAL_POLICY_ID.`in`(policyIds))
            .orderBy(
                APPROVAL_POLICY_STAGE.SEQUENCE,
                APPROVAL_POLICY_STAGE.BAND_FROM,
                APPROVAL_POLICY_STAGE.ID,
            ).fetch()
            .groupBy({ it.approvalPolicyId }, ::toStage)

    private fun toStage(row: ApprovalPolicyStageRecord) =
        PolicyStage(
            sequence = checkNotNull(row.sequence).toInt(),
            type = LoanStageType.valueOf(checkNotNull(row.stageType)),
            band = AmountBand(checkNotNull(row.bandFrom), row.bandTo),
            flags =
                checkNotNull(row.flags)
                    .map { LoanFlag.valueOf(checkNotNull(it)) }
                    .toSet(),
            scope = StageScope.valueOf(checkNotNull(row.scope)),
            quorum = checkNotNull(row.quorum).toInt(),
            rejectionRule = StageRejectionRule.valueOf(checkNotNull(row.rejectionRule)),
            mayOverrideAppraisal = checkNotNull(row.mayOverrideAppraisal),
        )

    private fun toPolicy(
        row: ApprovalPolicyRecord,
        stages: List<PolicyStage>,
        currencyCode: String,
    ) = LoanApprovalPolicy(
        id = checkNotNull(row.id),
        organisationId = checkNotNull(row.organisationId),
        versionNumber = checkNotNull(row.versionNumber),
        currencyCode = currencyCode,
        terms =
            LoanPolicyTerms(
                code = checkNotNull(row.code),
                name = checkNotNull(row.name),
                effectiveFrom = checkNotNull(row.effectiveFrom),
                stages = stages,
            ),
        effectiveTo = row.effectiveTo,
        decision =
            Decision(
                status = DecisionStatus.valueOf(checkNotNull(row.status)),
                proposedBy = checkNotNull(row.proposedBy),
                proposedAt = checkNotNull(row.proposedAt).toInstant(),
                decidedBy = row.decidedBy,
                decidedAt = row.decidedAt?.toInstant(),
                reason = row.decisionReason,
                selfApproved = checkNotNull(row.selfApproved),
            ),
        rowVersion = checkNotNull(row.rowVersion),
    )
}
