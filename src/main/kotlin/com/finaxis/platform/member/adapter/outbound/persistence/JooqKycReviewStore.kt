package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.KycReviewRecord
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.application.kyc.KycCandidate
import com.finaxis.platform.member.application.kyc.KycReview
import com.finaxis.platform.member.application.kyc.KycReviewPage
import com.finaxis.platform.member.application.kyc.KycReviewSearch
import com.finaxis.platform.member.application.kyc.KycReviewStore
import com.finaxis.platform.member.application.kyc.NewKycReview
import com.finaxis.platform.member.application.kyc.QueuedKycReview
import com.finaxis.platform.member.application.kyc.QueuedKycReviewPage
import com.finaxis.platform.member.domain.KycReviewOutcome
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.REVIEWABLE_STATUSES
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** KYC reviews in PostgreSQL. Every statement is restricted to one tenant. */
@Component
class JooqKycReviewStore(
    private val dsl: DSLContext,
) : KycReviewStore {
    override fun open(review: NewKycReview): Boolean {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(KYC_REVIEW)
            .set(KYC_REVIEW.ORGANISATION_ID, review.organisationId)
            .set(KYC_REVIEW.MEMBER_ID, review.memberId)
            .set(KYC_REVIEW.DUE_ON, review.dueOn)
            .set(KYC_REVIEW.STATUS, KycReviewStatus.DUE.name)
            .set(KYC_REVIEW.CREATED_AT, now)
            .set(KYC_REVIEW.CREATED_BY, review.actorId)
            .set(KYC_REVIEW.UPDATED_AT, now)
            .set(KYC_REVIEW.UPDATED_BY, review.actorId)
            .onConflictDoNothing()
            .execute() == 1
    }

    override fun cancelOpen(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(KYC_REVIEW)
            .set(KYC_REVIEW.STATUS, KycReviewStatus.CANCELLED.name)
            .set(KYC_REVIEW.UPDATED_AT, OffsetDateTime.now())
            .set(KYC_REVIEW.UPDATED_BY, actorId)
            .set(KYC_REVIEW.ROW_VERSION, KYC_REVIEW.ROW_VERSION.plus(1))
            .where(ofMemberCondition(organisationId, memberId))
            .and(statusIn(OPEN))
            .execute()
    }

    override fun openDueOn(
        organisationId: UUID,
        memberId: UUID,
    ): LocalDate? =
        dsl
            .select(KYC_REVIEW.DUE_ON)
            .from(KYC_REVIEW)
            .where(ofMemberCondition(organisationId, memberId))
            .and(statusIn(OPEN))
            .fetchOne(KYC_REVIEW.DUE_ON)

    override fun lock(
        organisationId: UUID,
        memberId: UUID,
        reviewId: UUID,
    ): KycReview? =
        dsl
            .selectFrom(KYC_REVIEW)
            .where(ofMemberCondition(organisationId, memberId))
            .and(KYC_REVIEW.ID.eq(reviewId))
            .forUpdate()
            .fetchOne { it.toReview() }

    override fun lastCompletedAt(
        organisationId: UUID,
        memberId: UUID,
    ): Instant? =
        dsl
            .select(DSL.max(KYC_REVIEW.DECIDED_AT))
            .from(KYC_REVIEW)
            .where(ofMemberCondition(organisationId, memberId))
            .and(KYC_REVIEW.STATUS.eq(KycReviewStatus.COMPLETED.name))
            .fetchOne()
            ?.value1()
            ?.toInstant()

    override fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): KycReviewPage {
        val condition = ofMemberCondition(organisationId, memberId)
        val items =
            dsl
                .selectFrom(KYC_REVIEW)
                .where(condition)
                .orderBy(KYC_REVIEW.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch { it.toReview() }
        return KycReviewPage(items, dsl.fetchCount(KYC_REVIEW, condition).toLong())
    }

    override fun search(search: KycReviewSearch): QueuedKycReviewPage {
        var condition: Condition =
            KYC_REVIEW.ORGANISATION_ID
                .eq(search.organisationId)
                .and(statusIn(search.statuses))
                .and(MEMBER.ERASED_AT.isNull)
        search.visibleBranchIds?.let { condition = condition.and(MEMBER.HOME_BRANCH_ID.`in`(it)) }
        search.dueBefore?.let { condition = condition.and(KYC_REVIEW.DUE_ON.lt(it)) }
        search.dueFrom?.let { condition = condition.and(KYC_REVIEW.DUE_ON.ge(it)) }
        val joined =
            KYC_REVIEW
                .join(MEMBER)
                .on(MEMBER.ORGANISATION_ID.eq(KYC_REVIEW.ORGANISATION_ID))
                .and(MEMBER.ID.eq(KYC_REVIEW.MEMBER_ID))
        val items =
            dsl
                .select(KYC_REVIEW.asterisk(), MEMBER.MEMBER_NUMBER, MEMBER.DISPLAY_NAME)
                .from(joined)
                .where(condition)
                .orderBy(KYC_REVIEW.DUE_ON, KYC_REVIEW.ID)
                .limit(search.size)
                .offset(search.page.toLong() * search.size)
                .fetch { row ->
                    QueuedKycReview(
                        row.into(KYC_REVIEW).toReview(),
                        row[MEMBER.MEMBER_NUMBER],
                        checkNotNull(row[MEMBER.DISPLAY_NAME]),
                    )
                }
        val total =
            dsl
                .selectCount()
                .from(joined)
                .where(condition)
                .fetchSingle()
                .value1()
        return QueuedKycReviewPage(items, total.toLong())
    }

    override fun update(
        before: KycReview,
        after: KycReview,
        actorId: UUID,
    ): KycReview =
        checkNotNull(
            dsl
                .update(KYC_REVIEW)
                .set(KYC_REVIEW.STATUS, after.status.name)
                .set(KYC_REVIEW.COMPLETED_ON, after.completedOn)
                .set(KYC_REVIEW.OUTCOME, after.outcome?.name)
                .set(KYC_REVIEW.SUBMITTED_BY, after.submittedBy)
                .set(KYC_REVIEW.SUBMITTED_AT, after.submittedAt?.atOffset(ZoneOffset.UTC))
                .set(KYC_REVIEW.DECIDED_BY, after.decidedBy)
                .set(KYC_REVIEW.DECIDED_AT, after.decidedAt?.atOffset(ZoneOffset.UTC))
                .set(KYC_REVIEW.RETURN_REASON, after.returnReason)
                .set(KYC_REVIEW.UPDATED_AT, OffsetDateTime.now())
                .set(KYC_REVIEW.UPDATED_BY, actorId)
                .set(KYC_REVIEW.ROW_VERSION, KYC_REVIEW.ROW_VERSION.plus(1))
                .where(KYC_REVIEW.ORGANISATION_ID.eq(before.organisationId))
                .and(KYC_REVIEW.ID.eq(before.id))
                .and(KYC_REVIEW.ROW_VERSION.eq(before.rowVersion))
                .returning()
                .fetchOne(),
        ) { "The locked review ${before.id} was not written." }
            .toReview()

    override fun lockWithoutOpenReview(
        organisationId: UUID,
        limit: Int,
    ): List<KycCandidate> {
        val lastCompleted =
            DSL.field(
                DSL
                    .select(DSL.max(KYC_REVIEW.COMPLETED_ON))
                    .from(KYC_REVIEW)
                    .where(KYC_REVIEW.ORGANISATION_ID.eq(MEMBER.ORGANISATION_ID))
                    .and(KYC_REVIEW.MEMBER_ID.eq(MEMBER.ID)),
            )
        return dsl
            .select(MEMBER.ID, MEMBER.ADMITTED_ON, lastCompleted)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.STATUS.`in`(REVIEWABLE_STATUSES.map { it.name }))
            .and(MEMBER.ERASED_AT.isNull)
            .and(MEMBER.ADMITTED_ON.isNotNull)
            .andNotExists(
                DSL
                    .selectOne()
                    .from(KYC_REVIEW)
                    .where(KYC_REVIEW.ORGANISATION_ID.eq(MEMBER.ORGANISATION_ID))
                    .and(KYC_REVIEW.MEMBER_ID.eq(MEMBER.ID))
                    .and(statusIn(OPEN)),
            ).orderBy(MEMBER.ID)
            .limit(limit)
            .forNoKeyUpdate()
            .of(MEMBER)
            .skipLocked()
            .fetch { row ->
                KycCandidate(
                    checkNotNull(row.value1()),
                    checkNotNull(row.value2()),
                    row.value3(),
                )
            }
    }

    private fun ofMemberCondition(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        KYC_REVIEW.ORGANISATION_ID.eq(organisationId).and(KYC_REVIEW.MEMBER_ID.eq(memberId))

    /** Inlined, so the partial indexes over the open reviews serve a generic plan too. */
    private fun statusIn(statuses: Set<KycReviewStatus>): Condition =
        KYC_REVIEW.STATUS.`in`(statuses.map { DSL.inline(it.name) })

    private fun KycReviewRecord.toReview(): KycReview =
        KycReview(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            memberId = checkNotNull(memberId),
            dueOn = checkNotNull(dueOn),
            status = KycReviewStatus.valueOf(checkNotNull(status)),
            rowVersion = checkNotNull(rowVersion),
            completedOn = completedOn,
            outcome = outcome?.let(KycReviewOutcome::valueOf),
            submittedBy = submittedBy,
            submittedAt = submittedAt?.toInstant(),
            decidedBy = decidedBy,
            decidedAt = decidedAt?.toInstant(),
            returnReason = returnReason,
        )

    private companion object {
        val OPEN: Set<KycReviewStatus> = KycReviewStatus.entries.filter { it.open }.toSet()
    }
}
