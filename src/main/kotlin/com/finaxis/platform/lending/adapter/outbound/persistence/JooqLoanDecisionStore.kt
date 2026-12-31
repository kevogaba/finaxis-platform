package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanDecisionRecord
import com.finaxis.platform.jooq.tables.references.LOAN_DECISION
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanDecisionStore
import com.finaxis.platform.lending.domain.AppraisalCheck
import com.finaxis.platform.lending.domain.DecisionOutcome
import com.finaxis.platform.lending.domain.LoanDecision
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.ZoneOffset

/** `loan_decision` (`V140`), always within one tenant. */
@Component
class JooqLoanDecisionStore(
    private val dsl: DSLContext,
) : LoanDecisionStore {
    override fun insert(
        application: LoanApplication,
        decision: LoanDecision,
        permission: String,
    ): LoanDecision =
        dsl
            .insertInto(LOAN_DECISION)
            .set(LOAN_DECISION.ORGANISATION_ID, application.organisationId)
            .set(LOAN_DECISION.LOAN_APPLICATION_ID, application.id)
            .set(LOAN_DECISION.LOAN_APPLICATION_STAGE_ID, decision.stageId)
            .set(LOAN_DECISION.DECIDED_BY, decision.decidedBy)
            .set(LOAN_DECISION.CREATED_AT, decision.decidedAt.atOffset(ZoneOffset.UTC))
            .set(LOAN_DECISION.CREATED_BY, decision.decidedBy)
            .set(LOAN_DECISION.PERMISSION_USED, permission)
            .set(LOAN_DECISION.OUTCOME, decision.outcome.name)
            .set(LOAN_DECISION.AMOUNT, decision.amount)
            // A decision without the statement is refused before it gets here.
            .set(LOAN_DECISION.NO_INTEREST_DECLARED, true)
            .set(
                LOAN_DECISION.OVERRIDDEN_RULES,
                decision.overridden
                    .sorted()
                    .map<AppraisalCheck, String?> { it.name }
                    .toTypedArray(),
            ).set(LOAN_DECISION.REASON, decision.reason)
            .returning()
            .fetchSingle()
            .let(::toDecision)

    override fun of(application: LoanApplication): List<LoanDecision> =
        dsl
            .selectFrom(LOAN_DECISION)
            .where(LOAN_DECISION.ORGANISATION_ID.eq(application.organisationId))
            .and(LOAN_DECISION.LOAN_APPLICATION_ID.eq(application.id))
            .orderBy(LOAN_DECISION.CREATED_AT, LOAN_DECISION.ID)
            .fetch(::toDecision)

    private fun toDecision(row: LoanDecisionRecord) =
        LoanDecision(
            stageId = checkNotNull(row.loanApplicationStageId),
            decidedBy = checkNotNull(row.decidedBy),
            outcome = DecisionOutcome.valueOf(checkNotNull(row.outcome)),
            amount = checkNotNull(row.amount),
            overridden =
                checkNotNull(row.overriddenRules)
                    .map { AppraisalCheck.valueOf(checkNotNull(it)) }
                    .toSet(),
            reason = row.reason,
            decidedAt = checkNotNull(row.createdAt).toInstant(),
        )
}
