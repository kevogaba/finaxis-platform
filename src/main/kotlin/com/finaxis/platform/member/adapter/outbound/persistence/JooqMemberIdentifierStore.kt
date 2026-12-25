package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.MemberIdentifierRecord
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.member.application.MemberIdentifier
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.NewMemberIdentifier
import com.finaxis.platform.member.application.StoredIdentifierIndex
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.VerificationStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.UUID

/**
 * `member_identifier` in PostgreSQL. A value is written and read only as a tenant-data envelope
 * bound to its row; every statement is restricted to one tenant.
 */
@Component
class JooqMemberIdentifierStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : MemberIdentifierStore {
    override fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberIdentifier> =
        dsl
            .selectFrom(MEMBER_IDENTIFIER)
            .where(currentOf(organisationId, memberId))
            .orderBy(MEMBER_IDENTIFIER.IDENTIFIER_TYPE)
            .fetch { opened(organisationId, it) }

    override fun find(
        organisationId: UUID,
        memberId: UUID,
        identifierId: UUID,
    ): MemberIdentifier? =
        dsl
            .selectFrom(MEMBER_IDENTIFIER)
            .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(memberId))
            .and(MEMBER_IDENTIFIER.ID.eq(identifierId))
            .fetchOne { opened(organisationId, it) }

    private fun opened(
        organisationId: UUID,
        row: MemberIdentifierRecord,
    ): MemberIdentifier {
        val id = checkNotNull(row.id)
        return MemberIdentifier(
            id = id,
            type = IdentifierType.valueOf(checkNotNull(row.identifierType)),
            value =
                cipher.decryptText(
                    organisationId,
                    MemberIdentifierCiphertextSource.valueContext(id),
                    checkNotNull(row.valueEnc),
                ),
            verificationStatus = VerificationStatus.valueOf(checkNotNull(row.verificationStatus)),
            expiresOn = row.expiresOn,
        )
    }

    override fun currentIndexes(
        organisationId: UUID,
        memberId: UUID,
    ): List<StoredIdentifierIndex> =
        dsl
            .selectFrom(MEMBER_IDENTIFIER)
            .where(currentOf(organisationId, memberId))
            .fetch { row ->
                StoredIdentifierIndex(
                    id = checkNotNull(row.id),
                    type = IdentifierType.valueOf(checkNotNull(row.identifierType)),
                    blindIndex = checkNotNull(row.blindIndex),
                    expiresOn = row.expiresOn,
                    verificationStatus =
                        VerificationStatus.valueOf(checkNotNull(row.verificationStatus)),
                )
            }

    override fun supersede(
        organisationId: UUID,
        ids: List<UUID>,
        actorId: UUID,
    ) {
        if (ids.isEmpty()) return
        val now = OffsetDateTime.now()
        dsl
            .update(MEMBER_IDENTIFIER)
            .set(MEMBER_IDENTIFIER.IS_LIVE, false)
            .set(MEMBER_IDENTIFIER.SUPERSEDED_AT, now)
            .set(MEMBER_IDENTIFIER.UPDATED_AT, now)
            .set(MEMBER_IDENTIFIER.UPDATED_BY, actorId)
            .set(MEMBER_IDENTIFIER.ROW_VERSION, MEMBER_IDENTIFIER.ROW_VERSION.plus(1))
            .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_IDENTIFIER.ID.`in`(ids))
            .execute()
    }

    override fun insert(
        organisationId: UUID,
        memberId: UUID,
        identifier: NewMemberIdentifier,
        actorId: UUID,
    ): UUID {
        // The id is needed before the insert: the envelope's context binds it.
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_IDENTIFIER)
            .set(MEMBER_IDENTIFIER.ID, id)
            .set(MEMBER_IDENTIFIER.ORGANISATION_ID, organisationId)
            .set(MEMBER_IDENTIFIER.MEMBER_ID, memberId)
            .set(MEMBER_IDENTIFIER.IDENTIFIER_TYPE, identifier.type.name)
            .set(
                MEMBER_IDENTIFIER.VALUE_ENC,
                cipher.encryptText(
                    organisationId,
                    MemberIdentifierCiphertextSource.valueContext(id),
                    identifier.value,
                ),
            ).set(MEMBER_IDENTIFIER.BLIND_INDEX, identifier.blindIndex)
            .set(MEMBER_IDENTIFIER.VERIFICATION_STATUS, VerificationStatus.UNVERIFIED.name)
            .set(MEMBER_IDENTIFIER.EXPIRES_ON, identifier.expiresOn)
            .set(MEMBER_IDENTIFIER.CREATED_AT, now)
            .set(MEMBER_IDENTIFIER.CREATED_BY, actorId)
            .set(MEMBER_IDENTIFIER.UPDATED_AT, now)
            .set(MEMBER_IDENTIFIER.UPDATED_BY, actorId)
            .execute()
        return id
    }

    override fun setVerificationStatus(
        organisationId: UUID,
        identifierId: UUID,
        status: VerificationStatus,
        actorId: UUID,
    ) {
        dsl
            .update(MEMBER_IDENTIFIER)
            .set(MEMBER_IDENTIFIER.VERIFICATION_STATUS, status.name)
            .set(MEMBER_IDENTIFIER.UPDATED_AT, OffsetDateTime.now())
            .set(MEMBER_IDENTIFIER.UPDATED_BY, actorId)
            .set(MEMBER_IDENTIFIER.ROW_VERSION, MEMBER_IDENTIFIER.ROW_VERSION.plus(1))
            .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_IDENTIFIER.ID.eq(identifierId))
            .execute()
    }

    override fun setLive(
        organisationId: UUID,
        memberId: UUID,
        live: Boolean,
        actorId: UUID,
    ) {
        val ids =
            dsl
                .select(MEMBER_IDENTIFIER.ID)
                .from(MEMBER_IDENTIFIER)
                .where(currentOf(organisationId, memberId))
                .and(MEMBER_IDENTIFIER.IS_LIVE.ne(live))
                .orderBy(MEMBER_IDENTIFIER.IDENTIFIER_TYPE)
                .fetch(MEMBER_IDENTIFIER.ID)
        val now = OffsetDateTime.now()
        // One row per statement: the order in which the live index is claimed is then fixed.
        ids.forEach { id ->
            dsl
                .update(MEMBER_IDENTIFIER)
                .set(MEMBER_IDENTIFIER.IS_LIVE, live)
                .set(MEMBER_IDENTIFIER.UPDATED_AT, now)
                .set(MEMBER_IDENTIFIER.UPDATED_BY, actorId)
                .set(MEMBER_IDENTIFIER.ROW_VERSION, MEMBER_IDENTIFIER.ROW_VERSION.plus(1))
                .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_IDENTIFIER.ID.eq(id))
                .execute()
        }
    }

    private fun currentOf(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_IDENTIFIER.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(memberId))
            .and(MEMBER_IDENTIFIER.SUPERSEDED_AT.isNull)
}
