package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ADJUSTMENT
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.waiver.LoanWaiver
import com.finaxis.platform.lending.application.waiver.LoanWaiverStore
import com.finaxis.platform.lending.application.waiver.WaivedLoan
import com.finaxis.platform.lending.application.waiver.WaiverFilter
import com.finaxis.platform.lending.application.waiver.WaiverOutcome
import com.finaxis.platform.lending.application.waiver.WaiverTerms
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LoanWaiverKind
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SelectOnConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `loan_adjustment` (`V145`), each with the loan it is about; always within one tenant. */
@Component
class JooqLoanWaiverStore(
    private val dsl: DSLContext,
) : LoanWaiverStore {
    override fun insert(
        organisationId: UUID,
        loanId: UUID,
        terms: WaiverTerms,
        proposedBy: UUID,
    ): LoanWaiver {
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(LOAN_ADJUSTMENT)
                .set(LOAN_ADJUSTMENT.ORGANISATION_ID, organisationId)
                .set(LOAN_ADJUSTMENT.LOAN_ACCOUNT_ID, loanId)
                .set(LOAN_ADJUSTMENT.KIND, terms.kind.name)
                .set(LOAN_ADJUSTMENT.AMOUNT, terms.amount)
                .set(LOAN_ADJUSTMENT.REQUEST_REASON, terms.reason)
                .set(LOAN_ADJUSTMENT.STATUS, DecisionStatus.PENDING.name)
                .set(LOAN_ADJUSTMENT.PROPOSED_BY, proposedBy)
                .set(LOAN_ADJUSTMENT.PROPOSED_AT, now)
                .set(LOAN_ADJUSTMENT.CREATED_AT, now)
                .set(LOAN_ADJUSTMENT.CREATED_BY, proposedBy)
                .set(LOAN_ADJUSTMENT.UPDATED_AT, now)
                .set(LOAN_ADJUSTMENT.UPDATED_BY, proposedBy)
                .returning(LOAN_ADJUSTMENT.ID)
                .fetchSingle()
                .id
        return checkNotNull(find(organisationId, checkNotNull(id)))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): LoanWaiver? {
        val select =
            selectWaivers()
                .where(LOAN_ADJUSTMENT.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_ADJUSTMENT.ID.eq(id))
        return (if (forUpdate) select.forUpdate().of(LOAN_ADJUSTMENT) else select)
            .fetchOne(::toWaiver)
    }

    override fun list(
        organisationId: UUID,
        filter: WaiverFilter,
        branches: Set<UUID>?,
        page: Int,
        size: Int,
    ): LendingPage<LoanWaiver> {
        val shown =
            DSL.and(
                listOfNotNull(
                    LOAN_ADJUSTMENT.ORGANISATION_ID.eq(organisationId),
                    branches?.let(LOAN_ACCOUNT.BRANCH_ID::`in`),
                    filter.loanId?.let(LOAN_ADJUSTMENT.LOAN_ACCOUNT_ID::eq),
                    filter.status?.let { LOAN_ADJUSTMENT.STATUS.eq(it.name) },
                ),
            )
        return LendingPage(
            items =
                selectWaivers()
                    .where(shown)
                    .orderBy(LOAN_ADJUSTMENT.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toWaiver),
            totalItems = dsl.fetchCount(selectWaivers().where(shown)).toLong(),
        )
    }

    override fun decide(
        waiver: LoanWaiver,
        outcome: WaiverOutcome,
    ): Boolean =
        dsl
            .update(LOAN_ADJUSTMENT)
            .set(LOAN_ADJUSTMENT.STATUS, outcome.status.name)
            .set(LOAN_ADJUSTMENT.DECIDED_BY, outcome.actorId)
            .set(LOAN_ADJUSTMENT.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_ADJUSTMENT.DECISION_REASON, outcome.reason)
            .set(LOAN_ADJUSTMENT.LOAN_MOVEMENT_ID, outcome.movementId)
            .set(
                LOAN_ADJUSTMENT.SELF_APPROVED,
                waiver.decision.approvedByProposer(outcome.status, outcome.actorId),
            ).set(LOAN_ADJUSTMENT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_ADJUSTMENT.UPDATED_BY, outcome.actorId)
            .set(LOAN_ADJUSTMENT.ROW_VERSION, LOAN_ADJUSTMENT.ROW_VERSION.plus(1))
            .where(LOAN_ADJUSTMENT.ORGANISATION_ID.eq(waiver.organisationId))
            .and(LOAN_ADJUSTMENT.ID.eq(waiver.id))
            .and(LOAN_ADJUSTMENT.STATUS.eq(DecisionStatus.PENDING.name))
            .execute() == 1

    private fun selectWaivers(): SelectOnConditionStep<Record> =
        dsl
            .select(
                LOAN_ADJUSTMENT.fields().toList() +
                    listOf(
                        LOAN_ACCOUNT.LOAN_NUMBER,
                        LOAN_ACCOUNT.MEMBER_ID,
                        LOAN_ACCOUNT.BRANCH_ID,
                        LOAN_ACCOUNT.CURRENCY_CODE,
                        LOAN_ACCOUNT.LOAN_APPLICATION_ID,
                    ),
            ).from(LOAN_ADJUSTMENT)
            .join(LOAN_ACCOUNT)
            .on(LOAN_ACCOUNT.ORGANISATION_ID.eq(LOAN_ADJUSTMENT.ORGANISATION_ID))
            .and(LOAN_ACCOUNT.ID.eq(LOAN_ADJUSTMENT.LOAN_ACCOUNT_ID))

    private fun toWaiver(joined: Record): LoanWaiver {
        val row = joined.into(LOAN_ADJUSTMENT)
        return LoanWaiver(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            loan =
                WaivedLoan(
                    id = checkNotNull(row.loanAccountId),
                    loanNumber = checkNotNull(joined[LOAN_ACCOUNT.LOAN_NUMBER]),
                    memberId = checkNotNull(joined[LOAN_ACCOUNT.MEMBER_ID]),
                    branchId = checkNotNull(joined[LOAN_ACCOUNT.BRANCH_ID]),
                    currencyCode = checkNotNull(joined[LOAN_ACCOUNT.CURRENCY_CODE]),
                    credit =
                        SecuredCredit(
                            checkNotNull(row.organisationId),
                            joined[LOAN_ACCOUNT.LOAN_APPLICATION_ID],
                            checkNotNull(row.loanAccountId),
                        ),
                ),
            terms =
                WaiverTerms(
                    kind = LoanWaiverKind.valueOf(checkNotNull(row.kind)),
                    amount = checkNotNull(row.amount),
                    reason = checkNotNull(row.requestReason),
                ),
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
            movementId = row.loanMovementId,
            rowVersion = checkNotNull(row.rowVersion),
        )
    }
}
