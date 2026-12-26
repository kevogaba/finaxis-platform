package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.member.application.MemberRelatedPartyStore
import com.finaxis.platform.member.application.OwnedRelatedParty
import com.finaxis.platform.member.application.StoredRelatedParty
import com.finaxis.platform.member.domain.IdentificationType
import com.finaxis.platform.member.domain.PartyShare
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelationKind
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.TableField
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import com.finaxis.platform.jooq.tables.records.MemberRelatedPartyRecord as PartyRow

/**
 * `member_related_party` in PostgreSQL. Contacts, dates of birth and identification numbers are
 * written and read only as tenant-data envelopes bound to their row; every statement is restricted
 * to one tenant.
 */
@Component
class JooqMemberRelatedPartyStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : MemberRelatedPartyStore {
    override fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<StoredRelatedParty> =
        dsl
            .selectFrom(MEMBER_RELATED_PARTY)
            .where(currentOf(organisationId, memberId))
            // Ids are time-ordered (uuidv7): the order in which they were added.
            .orderBy(MEMBER_RELATED_PARTY.ID)
            .fetch { StoredRelatedParty(checkNotNull(it.id), open(organisationId, it)) }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): OwnedRelatedParty? =
        dsl
            .selectFrom(MEMBER_RELATED_PARTY)
            .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_RELATED_PARTY.ID.eq(id))
            .and(MEMBER_RELATED_PARTY.ENDED_AT.isNull)
            .fetchOne()
            ?.let { OwnedRelatedParty(checkNotNull(it.memberId), open(organisationId, it)) }

    override fun currentShares(
        organisationId: UUID,
        memberId: UUID,
    ): List<PartyShare> =
        dsl
            .select(
                MEMBER_RELATED_PARTY.RELATION_KIND,
                MEMBER_RELATED_PARTY.ALLOCATION_PERCENT,
            ).from(MEMBER_RELATED_PARTY)
            .where(currentOf(organisationId, memberId))
            .fetch { PartyShare(RelationKind.valueOf(checkNotNull(it.value1())), it.value2()) }

    override fun end(
        organisationId: UUID,
        ids: List<UUID>,
        actorId: UUID,
    ) {
        if (ids.isEmpty()) return
        val now = OffsetDateTime.now()
        dsl
            .update(MEMBER_RELATED_PARTY)
            .set(MEMBER_RELATED_PARTY.ENDED_AT, now)
            .set(MEMBER_RELATED_PARTY.UPDATED_AT, now)
            .set(MEMBER_RELATED_PARTY.UPDATED_BY, actorId)
            .set(MEMBER_RELATED_PARTY.ROW_VERSION, MEMBER_RELATED_PARTY.ROW_VERSION.plus(1))
            .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_RELATED_PARTY.ID.`in`(ids))
            .execute()
    }

    override fun insert(
        organisationId: UUID,
        memberId: UUID,
        party: RelatedParty,
        actorId: UUID,
    ): UUID {
        // The id is needed before the insert: each envelope's context binds it.
        val id = uuidV7()
        val now = OffsetDateTime.now()

        fun seal(
            column: TableField<PartyRow, String?>,
            value: String?,
        ) = value?.let {
            cipher.encryptText(
                organisationId,
                MemberRelatedPartyCiphertextSource.context(column.name, id),
                it,
            )
        }
        dsl
            .insertInto(MEMBER_RELATED_PARTY)
            .set(MEMBER_RELATED_PARTY.ID, id)
            .set(MEMBER_RELATED_PARTY.ORGANISATION_ID, organisationId)
            .set(MEMBER_RELATED_PARTY.MEMBER_ID, memberId)
            .set(MEMBER_RELATED_PARTY.RELATION_KIND, party.kind.name)
            .set(MEMBER_RELATED_PARTY.FULL_NAME, party.fullName)
            .set(MEMBER_RELATED_PARTY.RELATIONSHIP, party.relationship)
            .set(
                MEMBER_RELATED_PARTY.CONTACT_ENC,
                seal(MEMBER_RELATED_PARTY.CONTACT_ENC, party.contact),
            ).set(MEMBER_RELATED_PARTY.ALLOCATION_PERCENT, party.allocationPercent)
            .set(
                MEMBER_RELATED_PARTY.DATE_OF_BIRTH_ENC,
                seal(MEMBER_RELATED_PARTY.DATE_OF_BIRTH_ENC, party.dateOfBirth?.toString()),
            ).set(MEMBER_RELATED_PARTY.GUARDIAN_NAME, party.guardianName)
            .set(
                MEMBER_RELATED_PARTY.GUARDIAN_CONTACT_ENC,
                seal(MEMBER_RELATED_PARTY.GUARDIAN_CONTACT_ENC, party.guardianContact),
            ).set(MEMBER_RELATED_PARTY.IDENTIFICATION_TYPE, party.identificationType?.name)
            .set(
                MEMBER_RELATED_PARTY.IDENTIFICATION_NUMBER_ENC,
                seal(
                    MEMBER_RELATED_PARTY.IDENTIFICATION_NUMBER_ENC,
                    party.identificationNumber,
                ),
            ).set(MEMBER_RELATED_PARTY.CREATED_AT, now)
            .set(MEMBER_RELATED_PARTY.CREATED_BY, actorId)
            .set(MEMBER_RELATED_PARTY.UPDATED_AT, now)
            .set(MEMBER_RELATED_PARTY.UPDATED_BY, actorId)
            .execute()
        return id
    }

    internal fun open(
        organisationId: UUID,
        row: PartyRow,
    ): RelatedParty {
        val id = checkNotNull(row.id)

        fun open(column: TableField<PartyRow, String?>) =
            row.get(column)?.let {
                cipher.decryptText(
                    organisationId,
                    MemberRelatedPartyCiphertextSource.context(column.name, id),
                    it,
                )
            }
        return RelatedParty(
            kind = RelationKind.valueOf(checkNotNull(row.relationKind)),
            fullName = checkNotNull(row.fullName),
            relationship = checkNotNull(row.relationship),
            contact = open(MEMBER_RELATED_PARTY.CONTACT_ENC),
            allocationPercent = row.allocationPercent,
            dateOfBirth = open(MEMBER_RELATED_PARTY.DATE_OF_BIRTH_ENC)?.let(LocalDate::parse),
            guardianName = row.guardianName,
            guardianContact = open(MEMBER_RELATED_PARTY.GUARDIAN_CONTACT_ENC),
            identificationType = row.identificationType?.let(IdentificationType::valueOf),
            identificationNumber = open(MEMBER_RELATED_PARTY.IDENTIFICATION_NUMBER_ENC),
        )
    }

    private fun currentOf(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_RELATED_PARTY.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_RELATED_PARTY.MEMBER_ID.eq(memberId))
            .and(MEMBER_RELATED_PARTY.ENDED_AT.isNull)
}
