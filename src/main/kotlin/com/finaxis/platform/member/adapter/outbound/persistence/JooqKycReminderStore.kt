package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.member.application.kyc.ExpiringEvidence
import com.finaxis.platform.member.application.kyc.KycReminderStore
import com.finaxis.platform.member.application.kyc.ReviewToRemind
import com.finaxis.platform.member.domain.KycReminderStage
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.REVIEWABLE_STATUSES
import com.finaxis.platform.member.domain.evidencesIdentity
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The reads and the one write of the KYC reminders, in PostgreSQL. */
@Component
class JooqKycReminderStore(
    private val dsl: DSLContext,
) : KycReminderStore {
    override fun lockReviewsToRemind(
        organisationId: UUID,
        stage: KycReminderStage,
        today: LocalDate,
        limit: Int,
    ): List<ReviewToRemind> {
        var condition: Condition =
            KYC_REVIEW.ORGANISATION_ID
                .eq(organisationId)
                // Inlined, so the partial index over the open reviews serves a generic plan too.
                .and(KYC_REVIEW.STATUS.eq(DSL.inline(KycReviewStatus.DUE.name)))
                .and(KYC_REVIEW.DUE_ON.le(stage.latestDate(today)))
                .and(
                    KYC_REVIEW.LAST_REMINDER.isNull.or(
                        KYC_REVIEW.LAST_REMINDER.`in`(
                            KycReminderStage.entries.filter { it < stage }.map { it.name },
                        ),
                    ),
                ).and(reviewedMember())
        stage.earliestDate(today)?.let { condition = condition.and(KYC_REVIEW.DUE_ON.ge(it)) }
        return dsl
            .select(KYC_REVIEW.ID, KYC_REVIEW.MEMBER_ID, KYC_REVIEW.DUE_ON)
            .from(KYC_REVIEW)
            .join(MEMBER)
            .on(MEMBER.ORGANISATION_ID.eq(KYC_REVIEW.ORGANISATION_ID))
            .and(MEMBER.ID.eq(KYC_REVIEW.MEMBER_ID))
            .where(condition)
            .orderBy(KYC_REVIEW.DUE_ON, KYC_REVIEW.ID)
            .limit(limit)
            .forNoKeyUpdate()
            .of(KYC_REVIEW)
            .skipLocked()
            .fetch {
                ReviewToRemind(
                    checkNotNull(it.value1()),
                    checkNotNull(it.value2()),
                    checkNotNull(it.value3()),
                )
            }
    }

    override fun markReminded(
        organisationId: UUID,
        reviewId: UUID,
        stage: KycReminderStage,
        actorId: UUID,
    ) {
        dsl
            .update(KYC_REVIEW)
            .set(KYC_REVIEW.LAST_REMINDER, stage.name)
            .set(KYC_REVIEW.UPDATED_AT, OffsetDateTime.now())
            .set(KYC_REVIEW.UPDATED_BY, actorId)
            .where(KYC_REVIEW.ORGANISATION_ID.eq(organisationId))
            .and(KYC_REVIEW.ID.eq(reviewId))
            .execute()
    }

    override fun membersWithExpiring(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID> {
        val identifier =
            DSL.exists(
                DSL
                    .selectOne()
                    .from(MEMBER_IDENTIFIER)
                    .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(MEMBER.ID))
                    .and(expiringIdentifier(organisationId, from, to)),
            )
        val document =
            DSL.exists(
                DSL
                    .selectOne()
                    .from(MEMBER_DOCUMENT)
                    .where(MEMBER_DOCUMENT.MEMBER_ID.eq(MEMBER.ID))
                    .and(expiringDocument(organisationId, from, to)),
            )
        var condition: Condition =
            MEMBER.ORGANISATION_ID
                .eq(organisationId)
                .and(reviewedMember())
                .and(identifier.or(document))
        after?.let { condition = condition.and(MEMBER.ID.gt(it)) }
        return dsl
            .select(MEMBER.ID)
            .from(MEMBER)
            .where(condition)
            .orderBy(MEMBER.ID)
            .limit(limit)
            .fetch { checkNotNull(it.value1()) }
    }

    override fun expiring(
        organisationId: UUID,
        memberIds: List<UUID>,
        from: LocalDate,
        to: LocalDate,
    ): List<ExpiringEvidence> {
        val identifiers =
            dsl
                .select(
                    MEMBER_IDENTIFIER.ID,
                    MEMBER_IDENTIFIER.MEMBER_ID,
                    MEMBER_IDENTIFIER.EXPIRES_ON,
                ).from(MEMBER_IDENTIFIER)
                .where(expiringIdentifier(organisationId, from, to))
                .and(MEMBER_IDENTIFIER.MEMBER_ID.`in`(memberIds))
                .fetch { evidence(it.value1(), it.value2(), it.value3(), identifier = true) }
        val documents =
            dsl
                .select(
                    MEMBER_DOCUMENT.ID,
                    MEMBER_DOCUMENT.MEMBER_ID,
                    MEMBER_DOCUMENT.EXPIRES_ON,
                ).from(MEMBER_DOCUMENT)
                .where(expiringDocument(organisationId, from, to))
                .and(MEMBER_DOCUMENT.MEMBER_ID.`in`(memberIds))
                .fetch { evidence(it.value1(), it.value2(), it.value3(), identifier = false) }
        return identifiers + documents
    }

    private fun evidence(
        subjectId: UUID?,
        memberId: UUID?,
        expiresOn: LocalDate?,
        identifier: Boolean,
    ) = ExpiringEvidence(
        checkNotNull(subjectId),
        checkNotNull(memberId),
        checkNotNull(expiresOn),
        identifier,
    )

    private fun reviewedMember(): Condition =
        MEMBER.STATUS
            .`in`(REVIEWABLE_STATUSES.map { it.name })
            .and(MEMBER.ERASED_AT.isNull)

    /** What standing reads as an expired number: any current identifier. */
    private fun expiringIdentifier(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): Condition =
        MEMBER_IDENTIFIER.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_IDENTIFIER.SUPERSEDED_AT.isNull)
            .and(MEMBER_IDENTIFIER.EXPIRES_ON.between(from, to))

    /** What standing reads as an expired document: a current one that evidences identity. */
    private fun expiringDocument(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): Condition =
        MEMBER_DOCUMENT.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_DOCUMENT.STATUS.eq(MemberDocumentStatus.CURRENT.name))
            .and(
                MEMBER_DOCUMENT.DOCUMENT_TYPE.`in`(
                    MemberDocumentType.entries.filter { it.evidencesIdentity }.map { it.name },
                ),
            ).and(MEMBER_DOCUMENT.EXPIRES_ON.between(from, to))
}
