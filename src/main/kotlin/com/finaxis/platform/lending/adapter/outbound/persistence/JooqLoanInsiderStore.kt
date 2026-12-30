package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanInsiderRecord
import com.finaxis.platform.jooq.tables.references.LOAN_INSIDER
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.insider.InsiderEnd
import com.finaxis.platform.lending.application.insider.InsiderFilter
import com.finaxis.platform.lending.application.insider.InsiderLookup
import com.finaxis.platform.lending.application.insider.InsiderTerms
import com.finaxis.platform.lending.application.insider.LoanInsider
import com.finaxis.platform.lending.application.insider.LoanInsiderStore
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.InsiderCapacity
import com.finaxis.platform.lending.domain.InsiderRelationship
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `loan_insider` (`V138`), always within one tenant. */
@Component
class JooqLoanInsiderStore(
    private val dsl: DSLContext,
) : LoanInsiderStore,
    InsiderLookup {
    override fun insert(
        organisationId: UUID,
        terms: InsiderTerms,
        proposedBy: UUID,
    ): LoanInsider {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(LOAN_INSIDER)
            .set(LOAN_INSIDER.ORGANISATION_ID, organisationId)
            .set(LOAN_INSIDER.MEMBER_ID, terms.memberId)
            .set(LOAN_INSIDER.CAPACITY, terms.capacity.name)
            .set(LOAN_INSIDER.RELATED_TO_MEMBER_ID, terms.relatedToMemberId)
            .set(LOAN_INSIDER.RELATIONSHIP, terms.relationship?.name)
            .set(LOAN_INSIDER.USER_ACCOUNT_ID, terms.userAccountId)
            .set(LOAN_INSIDER.EFFECTIVE_FROM, terms.effectiveFrom)
            .set(LOAN_INSIDER.STATUS, DecisionStatus.PENDING.name)
            .set(LOAN_INSIDER.PROPOSED_BY, proposedBy)
            .set(LOAN_INSIDER.PROPOSED_AT, now)
            .set(LOAN_INSIDER.CREATED_AT, now)
            .set(LOAN_INSIDER.CREATED_BY, proposedBy)
            .set(LOAN_INSIDER.UPDATED_AT, now)
            .set(LOAN_INSIDER.UPDATED_BY, proposedBy)
            .returning()
            .fetchSingle(::toEntry)
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): LoanInsider? {
        val select =
            dsl
                .selectFrom(LOAN_INSIDER)
                .where(LOAN_INSIDER.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_INSIDER.ID.eq(id))
        return (if (forUpdate) select.forUpdate() else select).fetchOne(::toEntry)
    }

    override fun loginOfAnother(
        organisationId: UUID,
        userAccountId: UUID,
        memberId: UUID,
        today: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            LOAN_INSIDER,
            LOAN_INSIDER.ORGANISATION_ID
                .eq(organisationId)
                .and(LOAN_INSIDER.USER_ACCOUNT_ID.eq(userAccountId))
                .and(LOAN_INSIDER.MEMBER_ID.ne(memberId))
                .and(LOAN_INSIDER.STATUS.`in`(LIVE))
                .and(LOAN_INSIDER.ENDED_BY.isNull.or(LOAN_INSIDER.ENDS_ON.ge(today))),
        )

    override fun isLoginOfOrRelatedTo(
        organisationId: UUID,
        userAccountId: UUID,
        memberIds: Set<UUID>,
        today: LocalDate,
    ): Boolean {
        val live =
            LOAN_INSIDER.ORGANISATION_ID
                .eq(organisationId)
                .and(LOAN_INSIDER.STATUS.`in`(LIVE))
                .and(LOAN_INSIDER.ENDED_BY.isNull.or(LOAN_INSIDER.ENDS_ON.ge(today)))
        val people =
            dsl
                .selectDistinct(LOAN_INSIDER.MEMBER_ID)
                .from(LOAN_INSIDER)
                .where(live)
                .and(LOAN_INSIDER.USER_ACCOUNT_ID.eq(userAccountId))
                .fetch { checkNotNull(it.value1()) }
        val related =
            LOAN_INSIDER.MEMBER_ID
                .`in`(people)
                .and(LOAN_INSIDER.RELATED_TO_MEMBER_ID.`in`(memberIds))
                .or(
                    LOAN_INSIDER.MEMBER_ID
                        .`in`(memberIds)
                        .and(LOAN_INSIDER.RELATED_TO_MEMBER_ID.`in`(people)),
                )
        return people.isNotEmpty() &&
            (people.any { it in memberIds } || dsl.fetchExists(LOAN_INSIDER, live.and(related)))
    }

    override fun isCurrent(
        organisationId: UUID,
        memberId: UUID,
        date: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            LOAN_INSIDER,
            LOAN_INSIDER.ORGANISATION_ID
                .eq(organisationId)
                .and(LOAN_INSIDER.MEMBER_ID.eq(memberId))
                .and(LOAN_INSIDER.STATUS.eq(DecisionStatus.APPROVED.name))
                .and(LOAN_INSIDER.EFFECTIVE_FROM.le(date))
                .and(LOAN_INSIDER.ENDED_BY.isNull.or(LOAN_INSIDER.ENDS_ON.ge(date))),
        )

    override fun decide(
        entry: LoanInsider,
        to: DecisionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean =
        updateBy(actorId)
            .set(LOAN_INSIDER.STATUS, to.name)
            .set(LOAN_INSIDER.DECIDED_BY, actorId)
            .set(LOAN_INSIDER.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_INSIDER.DECISION_REASON, reason)
            .set(LOAN_INSIDER.SELF_APPROVED, entry.decision.approvedByProposer(to, actorId))
            .where(theOne(entry))
            .and(LOAN_INSIDER.STATUS.eq(DecisionStatus.PENDING.name))
            .execute() == 1

    override fun proposeEnd(
        entry: LoanInsider,
        endsOn: LocalDate,
        actorId: UUID,
    ): Boolean =
        updateBy(actorId)
            .set(LOAN_INSIDER.END_PROPOSED_BY, actorId)
            .set(LOAN_INSIDER.END_PROPOSED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_INSIDER.ENDS_ON, endsOn)
            .where(theOne(entry))
            .and(LOAN_INSIDER.STATUS.eq(DecisionStatus.APPROVED.name))
            .and(LOAN_INSIDER.END_PROPOSED_BY.isNull)
            .execute() == 1

    override fun agreeEnd(
        entry: LoanInsider,
        actorId: UUID,
    ): Boolean =
        updateBy(actorId)
            .set(LOAN_INSIDER.ENDED_BY, actorId)
            .set(LOAN_INSIDER.ENDED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_INSIDER.END_SELF_APPROVED, entry.end?.proposedBy == actorId)
            .where(theOne(entry))
            .and(endWaits())
            .execute() == 1

    override fun dropEnd(
        entry: LoanInsider,
        actorId: UUID,
    ): Boolean =
        updateBy(actorId)
            .setNull(LOAN_INSIDER.END_PROPOSED_BY)
            .setNull(LOAN_INSIDER.END_PROPOSED_AT)
            .setNull(LOAN_INSIDER.ENDS_ON)
            .where(theOne(entry))
            .and(endWaits())
            .execute() == 1

    override fun list(
        organisationId: UUID,
        filter: InsiderFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanInsider> {
        val shown =
            DSL.and(
                listOfNotNull(
                    LOAN_INSIDER.ORGANISATION_ID.eq(organisationId),
                    filter.memberId?.let(LOAN_INSIDER.MEMBER_ID::eq),
                    filter.status?.let { LOAN_INSIDER.STATUS.eq(it.name) },
                ),
            )
        return LendingPage(
            items =
                dsl
                    .selectFrom(LOAN_INSIDER)
                    .where(shown)
                    .orderBy(LOAN_INSIDER.CREATED_AT.desc(), LOAN_INSIDER.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toEntry),
            totalItems = dsl.fetchCount(LOAN_INSIDER, shown).toLong(),
        )
    }

    private fun updateBy(actorId: UUID): UpdateSetMoreStep<LoanInsiderRecord> =
        dsl
            .update(LOAN_INSIDER)
            .set(LOAN_INSIDER.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_INSIDER.UPDATED_BY, actorId)
            .set(LOAN_INSIDER.ROW_VERSION, LOAN_INSIDER.ROW_VERSION.plus(1))

    private fun theOne(entry: LoanInsider): Condition =
        LOAN_INSIDER.ORGANISATION_ID.eq(entry.organisationId).and(LOAN_INSIDER.ID.eq(entry.id))

    private fun endWaits(): Condition =
        LOAN_INSIDER.END_PROPOSED_BY.isNotNull.and(LOAN_INSIDER.ENDED_BY.isNull)

    private fun toEntry(row: LoanInsiderRecord) =
        LoanInsider(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            terms =
                InsiderTerms(
                    memberId = checkNotNull(row.memberId),
                    capacity = InsiderCapacity.valueOf(checkNotNull(row.capacity)),
                    relatedToMemberId = row.relatedToMemberId,
                    relationship = row.relationship?.let(InsiderRelationship::valueOf),
                    userAccountId = row.userAccountId,
                    effectiveFrom = checkNotNull(row.effectiveFrom),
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
            end = row.endProposedBy?.let { toEnd(row, it) },
            rowVersion = checkNotNull(row.rowVersion),
        )

    private fun toEnd(
        row: LoanInsiderRecord,
        proposedBy: UUID,
    ) = InsiderEnd(
        endsOn = checkNotNull(row.endsOn),
        proposedBy = proposedBy,
        proposedAt = checkNotNull(row.endProposedAt).toInstant(),
        agreedBy = row.endedBy,
        agreedAt = row.endedAt?.toInstant(),
        selfApproved = checkNotNull(row.endSelfApproved),
    )

    private companion object {
        val LIVE = listOf(DecisionStatus.PENDING.name, DecisionStatus.APPROVED.name)
    }
}
