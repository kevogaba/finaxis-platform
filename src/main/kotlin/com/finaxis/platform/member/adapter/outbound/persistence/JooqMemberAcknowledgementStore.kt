package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.MemberAcknowledgementRecord
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ACKNOWLEDGEMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.member.AcknowledgementMethod
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.RequestAcknowledgement
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementCodeState
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementPage
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementRecord
import com.finaxis.platform.member.application.acknowledgement.MemberAcknowledgementStore
import com.finaxis.platform.member.application.acknowledgement.WaitingAcknowledgement
import com.finaxis.platform.member.application.acknowledgement.WaitingAcknowledgementPage
import com.finaxis.platform.member.domain.IdentifierType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Acknowledgement requests in PostgreSQL. Every statement is restricted to one tenant. */
@Component
class JooqMemberAcknowledgementStore(
    private val dsl: DSLContext,
) : MemberAcknowledgementStore {
    override fun insert(request: RequestAcknowledgement): AcknowledgementRecord {
        val now = OffsetDateTime.now()
        return checkNotNull(
            dsl
                .insertInto(MEMBER_ACKNOWLEDGEMENT)
                .set(MEMBER_ACKNOWLEDGEMENT.ORGANISATION_ID, request.organisationId)
                .set(MEMBER_ACKNOWLEDGEMENT.MEMBER_ID, request.memberId)
                .set(MEMBER_ACKNOWLEDGEMENT.PURPOSE, request.purpose.name)
                .set(MEMBER_ACKNOWLEDGEMENT.SUBJECT_REF, request.subjectRef)
                .set(MEMBER_ACKNOWLEDGEMENT.STATUS, AcknowledgementStatus.PENDING.name)
                .set(MEMBER_ACKNOWLEDGEMENT.EXPIRES_AT, request.expiresAt.utc())
                .set(MEMBER_ACKNOWLEDGEMENT.CREATED_AT, now)
                .set(MEMBER_ACKNOWLEDGEMENT.CREATED_BY, request.actorId)
                .set(MEMBER_ACKNOWLEDGEMENT.UPDATED_AT, now)
                .set(MEMBER_ACKNOWLEDGEMENT.UPDATED_BY, request.actorId)
                .returning()
                .fetchOne(),
        ).toAcknowledgement()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): AcknowledgementRecord? =
        dsl
            .selectFrom(MEMBER_ACKNOWLEDGEMENT)
            .where(own(organisationId, id))
            .fetchOne()
            ?.toAcknowledgement()

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): AcknowledgementRecord? =
        dsl
            .selectFrom(MEMBER_ACKNOWLEDGEMENT)
            .where(own(organisationId, id))
            .forUpdate()
            .fetchOne()
            ?.toAcknowledgement()

    override fun lockPending(
        organisationId: UUID,
        memberId: UUID,
        purpose: AcknowledgementPurpose,
        subjectRef: UUID,
    ): AcknowledgementRecord? =
        dsl
            .selectFrom(MEMBER_ACKNOWLEDGEMENT)
            .where(ofMemberRows(organisationId, memberId))
            .and(MEMBER_ACKNOWLEDGEMENT.PURPOSE.eq(purpose.name))
            .and(MEMBER_ACKNOWLEDGEMENT.SUBJECT_REF.eq(subjectRef))
            .and(pending())
            .forUpdate()
            .fetchOne()
            ?.toAcknowledgement()

    override fun update(
        before: AcknowledgementRecord,
        after: AcknowledgementRecord,
        actorId: UUID,
    ): AcknowledgementRecord =
        checkNotNull(
            dsl
                .update(MEMBER_ACKNOWLEDGEMENT)
                .set(MEMBER_ACKNOWLEDGEMENT.STATUS, after.status.name)
                .set(MEMBER_ACKNOWLEDGEMENT.METHOD, after.method?.name)
                .set(
                    MEMBER_ACKNOWLEDGEMENT.SIGNED_FORM_DOCUMENT_ID,
                    after.signedFormDocumentId,
                ).set(MEMBER_ACKNOWLEDGEMENT.RECORDED_BY, after.recordedBy)
                .set(MEMBER_ACKNOWLEDGEMENT.RECORDED_AT, after.recordedAt?.utc())
                .set(MEMBER_ACKNOWLEDGEMENT.CONFIRMED_BY, after.confirmedBy)
                .set(MEMBER_ACKNOWLEDGEMENT.CONFIRMED_AT, after.confirmedAt?.utc())
                .set(MEMBER_ACKNOWLEDGEMENT.DECIDED_AT, after.decidedAt?.utc())
                .set(MEMBER_ACKNOWLEDGEMENT.UPDATED_AT, OffsetDateTime.now())
                .set(MEMBER_ACKNOWLEDGEMENT.UPDATED_BY, actorId)
                .set(
                    MEMBER_ACKNOWLEDGEMENT.ROW_VERSION,
                    MEMBER_ACKNOWLEDGEMENT.ROW_VERSION.plus(1),
                ).where(own(before.organisationId, before.id))
                .returning()
                .fetchOne(),
        ).toAcknowledgement()

    override fun codeState(
        organisationId: UUID,
        id: UUID,
    ): AcknowledgementCodeState =
        checkNotNull(
            dsl
                .select(
                    MEMBER_ACKNOWLEDGEMENT.CODE_HMAC,
                    MEMBER_ACKNOWLEDGEMENT.CODE_EXPIRES_AT,
                    MEMBER_ACKNOWLEDGEMENT.CODES_SENT,
                ).from(MEMBER_ACKNOWLEDGEMENT)
                .where(own(organisationId, id))
                .fetchOne { (hmac, expiresAt, sent) ->
                    AcknowledgementCodeState(hmac, expiresAt?.toInstant(), checkNotNull(sent))
                },
        )

    override fun startCode(
        organisationId: UUID,
        id: UUID,
    ): Int =
        checkNotNull(
            dsl
                .update(MEMBER_ACKNOWLEDGEMENT)
                .set(MEMBER_ACKNOWLEDGEMENT.CODES_SENT, MEMBER_ACKNOWLEDGEMENT.CODES_SENT.plus(1))
                .set(MEMBER_ACKNOWLEDGEMENT.FAILED_ATTEMPTS, 0)
                .setNull(MEMBER_ACKNOWLEDGEMENT.CODE_HMAC)
                .setNull(MEMBER_ACKNOWLEDGEMENT.CODE_EXPIRES_AT)
                .set(MEMBER_ACKNOWLEDGEMENT.UPDATED_AT, OffsetDateTime.now())
                .where(own(organisationId, id))
                .returningResult(MEMBER_ACKNOWLEDGEMENT.CODES_SENT)
                .fetchOne()
                ?.value1(),
        )

    override fun holdCode(
        organisationId: UUID,
        id: UUID,
        hmac: ByteArray?,
        expiresAt: Instant?,
    ) {
        dsl
            .update(MEMBER_ACKNOWLEDGEMENT)
            .set(MEMBER_ACKNOWLEDGEMENT.CODE_HMAC, hmac)
            .set(
                MEMBER_ACKNOWLEDGEMENT.CODE_EXPIRES_AT,
                expiresAt?.atOffset(ZoneOffset.UTC),
            ).set(MEMBER_ACKNOWLEDGEMENT.UPDATED_AT, OffsetDateTime.now())
            .where(own(organisationId, id))
            .execute()
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    override fun reserveAttempt(
        organisationId: UUID,
        id: UUID,
        limit: Int,
    ): Boolean =
        dsl
            .update(MEMBER_ACKNOWLEDGEMENT)
            .set(
                MEMBER_ACKNOWLEDGEMENT.FAILED_ATTEMPTS,
                MEMBER_ACKNOWLEDGEMENT.FAILED_ATTEMPTS.plus(1),
            ).where(own(organisationId, id))
            .and(MEMBER_ACKNOWLEDGEMENT.STATUS.eq(AcknowledgementStatus.PENDING.name))
            .and(MEMBER_ACKNOWLEDGEMENT.FAILED_ATTEMPTS.lt(limit))
            .execute() == 1

    override fun releaseAttempt(
        organisationId: UUID,
        id: UUID,
    ) {
        dsl
            .update(MEMBER_ACKNOWLEDGEMENT)
            .set(
                MEMBER_ACKNOWLEDGEMENT.FAILED_ATTEMPTS,
                MEMBER_ACKNOWLEDGEMENT.FAILED_ATTEMPTS.minus(1),
            ).where(own(organisationId, id))
            .execute()
    }

    override fun hasPhone(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean =
        dsl.fetchExists(
            MEMBER_IDENTIFIER,
            MEMBER_IDENTIFIER.ORGANISATION_ID
                .eq(organisationId)
                .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(memberId))
                .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq(IdentifierType.PHONE.name))
                .and(MEMBER_IDENTIFIER.SUPERSEDED_AT.isNull),
        )

    override fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): AcknowledgementPage {
        val condition = ofMemberRows(organisationId, memberId)
        val items =
            dsl
                .selectFrom(MEMBER_ACKNOWLEDGEMENT)
                .where(condition)
                .orderBy(MEMBER_ACKNOWLEDGEMENT.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch()
                .map { it.toAcknowledgement() }
        val total = dsl.fetchCount(MEMBER_ACKNOWLEDGEMENT, condition)
        return AcknowledgementPage(items, total.toLong())
    }

    override fun waiting(
        organisationId: UUID,
        visibleBranchIds: Set<UUID>?,
        now: Instant,
        page: Int,
        size: Int,
    ): WaitingAcknowledgementPage {
        val condition =
            DSL.and(
                MEMBER_ACKNOWLEDGEMENT.ORGANISATION_ID.eq(organisationId),
                pending(),
                MEMBER_ACKNOWLEDGEMENT.SIGNED_FORM_DOCUMENT_ID.isNotNull,
                MEMBER_ACKNOWLEDGEMENT.EXPIRES_AT.gt(now.utc()),
                visibleBranchIds?.let { MEMBER.HOME_BRANCH_ID.`in`(it) } ?: DSL.noCondition(),
            )
        val joined =
            MEMBER_ACKNOWLEDGEMENT
                .join(MEMBER)
                .on(
                    MEMBER.ORGANISATION_ID.eq(MEMBER_ACKNOWLEDGEMENT.ORGANISATION_ID),
                    MEMBER.ID.eq(MEMBER_ACKNOWLEDGEMENT.MEMBER_ID),
                )
        val items =
            dsl
                .select(
                    MEMBER_ACKNOWLEDGEMENT.asterisk(),
                    MEMBER.MEMBER_NUMBER,
                    MEMBER.DISPLAY_NAME,
                ).from(joined)
                .where(condition)
                .orderBy(MEMBER_ACKNOWLEDGEMENT.RECORDED_AT, MEMBER_ACKNOWLEDGEMENT.ID)
                .limit(size)
                .offset(page.toLong() * size)
                .fetch { row ->
                    WaitingAcknowledgement(
                        row.into(MEMBER_ACKNOWLEDGEMENT).toAcknowledgement(),
                        row[MEMBER.MEMBER_NUMBER],
                        checkNotNull(row[MEMBER.DISPLAY_NAME]),
                    )
                }
        val total =
            dsl
                .selectCount()
                .from(joined)
                .where(condition)
                .fetchOne(0, Long::class.java)
        return WaitingAcknowledgementPage(items, checkNotNull(total))
    }

    override fun allOfMember(
        organisationId: UUID,
        memberId: UUID,
    ): List<AcknowledgementRecord> =
        dsl
            .selectFrom(MEMBER_ACKNOWLEDGEMENT)
            .where(ofMemberRows(organisationId, memberId))
            .orderBy(MEMBER_ACKNOWLEDGEMENT.ID)
            .fetch()
            .map { it.toAcknowledgement() }

    override fun cancelPending(
        organisationId: UUID,
        memberId: UUID,
        at: Instant,
        actorId: UUID,
    ) {
        dsl
            .update(MEMBER_ACKNOWLEDGEMENT)
            .set(MEMBER_ACKNOWLEDGEMENT.STATUS, AcknowledgementStatus.CANCELLED.name)
            .set(MEMBER_ACKNOWLEDGEMENT.DECIDED_AT, at.utc())
            .set(MEMBER_ACKNOWLEDGEMENT.UPDATED_AT, OffsetDateTime.now())
            .set(MEMBER_ACKNOWLEDGEMENT.UPDATED_BY, actorId)
            .set(
                MEMBER_ACKNOWLEDGEMENT.ROW_VERSION,
                MEMBER_ACKNOWLEDGEMENT.ROW_VERSION.plus(1),
            ).where(ofMemberRows(organisationId, memberId))
            .and(pending())
            .execute()
    }

    private fun own(
        organisationId: UUID,
        id: UUID,
    ): Condition =
        MEMBER_ACKNOWLEDGEMENT.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_ACKNOWLEDGEMENT.ID.eq(id))

    private fun ofMemberRows(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_ACKNOWLEDGEMENT.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_ACKNOWLEDGEMENT.MEMBER_ID.eq(memberId))

    private fun pending(): Condition =
        MEMBER_ACKNOWLEDGEMENT.STATUS.eq(AcknowledgementStatus.PENDING.name)

    private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    private fun MemberAcknowledgementRecord.toAcknowledgement() =
        AcknowledgementRecord(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            memberId = checkNotNull(memberId),
            purpose = AcknowledgementPurpose.valueOf(checkNotNull(purpose)),
            subjectRef = checkNotNull(subjectRef),
            status = AcknowledgementStatus.valueOf(checkNotNull(status)),
            expiresAt = checkNotNull(expiresAt).toInstant(),
            method = method?.let(AcknowledgementMethod::valueOf),
            signedFormDocumentId = signedFormDocumentId,
            requestedBy = createdBy,
            requestedAt = checkNotNull(createdAt).toInstant(),
            recordedBy = recordedBy,
            recordedAt = recordedAt?.toInstant(),
            confirmedBy = confirmedBy,
            confirmedAt = confirmedAt?.toInstant(),
            decidedAt = decidedAt?.toInstant(),
            rowVersion = checkNotNull(rowVersion),
        )
}
