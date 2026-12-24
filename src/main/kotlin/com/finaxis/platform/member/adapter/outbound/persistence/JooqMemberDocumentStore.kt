package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.MemberDocumentRecord
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.NewMemberDocument
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.UUID

/** Member documents in PostgreSQL. Every statement is restricted to one tenant. */
@Component
class JooqMemberDocumentStore(
    private val dsl: DSLContext,
) : MemberDocumentStore {
    override fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberDocument> =
        dsl
            .selectFrom(MEMBER_DOCUMENT)
            .where(MEMBER_DOCUMENT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_DOCUMENT.MEMBER_ID.eq(memberId))
            .and(MEMBER_DOCUMENT.STATUS.eq(MemberDocumentStatus.CURRENT.name))
            .orderBy(MEMBER_DOCUMENT.DOCUMENT_TYPE, MEMBER_DOCUMENT.ID)
            .fetch()
            .map { it.toDocument() }

    override fun insert(
        organisationId: UUID,
        memberId: UUID,
        document: NewMemberDocument,
        actorId: UUID,
    ): MemberDocument {
        val now = OffsetDateTime.now()
        return checkNotNull(
            dsl
                .insertInto(MEMBER_DOCUMENT)
                .set(MEMBER_DOCUMENT.ORGANISATION_ID, organisationId)
                .set(MEMBER_DOCUMENT.MEMBER_ID, memberId)
                .set(MEMBER_DOCUMENT.DOCUMENT_TYPE, document.type.name)
                .set(MEMBER_DOCUMENT.STORED_OBJECT_ID, document.storedObjectId)
                .set(MEMBER_DOCUMENT.EXPIRES_ON, document.expiresOn)
                .set(MEMBER_DOCUMENT.STATUS, MemberDocumentStatus.CURRENT.name)
                .set(MEMBER_DOCUMENT.CREATED_AT, now)
                .set(MEMBER_DOCUMENT.CREATED_BY, actorId)
                .set(MEMBER_DOCUMENT.UPDATED_AT, now)
                .set(MEMBER_DOCUMENT.UPDATED_BY, actorId)
                .returning()
                .fetchOne(),
        ).toDocument()
    }

    override fun end(
        organisationId: UUID,
        ids: List<UUID>,
        status: MemberDocumentStatus,
        actorId: UUID,
    ) {
        if (ids.isEmpty()) return
        dsl
            .update(MEMBER_DOCUMENT)
            .set(MEMBER_DOCUMENT.STATUS, status.name)
            .set(MEMBER_DOCUMENT.UPDATED_AT, OffsetDateTime.now())
            .set(MEMBER_DOCUMENT.UPDATED_BY, actorId)
            .set(MEMBER_DOCUMENT.ROW_VERSION, MEMBER_DOCUMENT.ROW_VERSION.plus(1))
            .where(MEMBER_DOCUMENT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_DOCUMENT.ID.`in`(ids))
            .and(MEMBER_DOCUMENT.STATUS.eq(MemberDocumentStatus.CURRENT.name))
            .execute()
    }

    override fun update(
        organisationId: UUID,
        document: MemberDocument,
        actorId: UUID,
    ) {
        dsl
            .update(MEMBER_DOCUMENT)
            .set(MEMBER_DOCUMENT.EXPIRES_ON, document.expiresOn)
            .set(MEMBER_DOCUMENT.PAYMENT_REFERENCE, document.paymentReference)
            .set(MEMBER_DOCUMENT.UPDATED_AT, OffsetDateTime.now())
            .set(MEMBER_DOCUMENT.UPDATED_BY, actorId)
            .set(MEMBER_DOCUMENT.ROW_VERSION, MEMBER_DOCUMENT.ROW_VERSION.plus(1))
            .where(MEMBER_DOCUMENT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_DOCUMENT.ID.eq(document.id))
            .execute()
    }

    override fun storedObjectIds(
        organisationId: UUID,
        memberId: UUID,
    ): List<UUID> =
        dsl
            .select(MEMBER_DOCUMENT.STORED_OBJECT_ID)
            .from(MEMBER_DOCUMENT)
            .where(MEMBER_DOCUMENT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_DOCUMENT.MEMBER_ID.eq(memberId))
            .orderBy(MEMBER_DOCUMENT.ID)
            .fetch(MEMBER_DOCUMENT.STORED_OBJECT_ID)
            .filterNotNull()

    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(MEMBER_DOCUMENT)
            .set(MEMBER_DOCUMENT.STATUS, MemberDocumentStatus.REMOVED.name)
            .setNull(MEMBER_DOCUMENT.PAYMENT_REFERENCE)
            .setNull(MEMBER_DOCUMENT.EXPIRES_ON)
            .set(MEMBER_DOCUMENT.UPDATED_AT, OffsetDateTime.now())
            .set(MEMBER_DOCUMENT.UPDATED_BY, actorId)
            .set(MEMBER_DOCUMENT.ROW_VERSION, MEMBER_DOCUMENT.ROW_VERSION.plus(1))
            .where(MEMBER_DOCUMENT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_DOCUMENT.MEMBER_ID.eq(memberId))
            .execute()
    }

    private fun MemberDocumentRecord.toDocument() =
        MemberDocument(
            id = checkNotNull(id),
            type = MemberDocumentType.valueOf(checkNotNull(documentType)),
            storedObjectId = checkNotNull(storedObjectId),
            paymentReference = paymentReference,
            expiresOn = expiresOn,
            createdAt = checkNotNull(createdAt).toInstant(),
        )
}
