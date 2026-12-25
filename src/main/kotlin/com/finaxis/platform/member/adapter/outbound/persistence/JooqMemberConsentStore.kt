package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_CONSENT
import com.finaxis.platform.member.ConsentChannel
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.application.privacy.MemberConsent
import com.finaxis.platform.member.application.privacy.MemberConsentPage
import com.finaxis.platform.member.application.privacy.MemberConsentStore
import com.finaxis.platform.member.application.privacy.NewMemberConsent
import com.finaxis.platform.member.domain.ConsentMethod
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID
import com.finaxis.platform.jooq.tables.records.MemberConsentRecord as ConsentRow

/** `member_consent` in PostgreSQL: inserts and tenant-restricted reads only. */
@Component
class JooqMemberConsentStore(
    private val dsl: DSLContext,
) : MemberConsentStore {
    override fun insert(consent: NewMemberConsent): UUID =
        checkNotNull(
            dsl
                .insertInto(MEMBER_CONSENT)
                .set(MEMBER_CONSENT.ORGANISATION_ID, consent.organisationId)
                .set(MEMBER_CONSENT.MEMBER_ID, consent.memberId)
                .set(MEMBER_CONSENT.PURPOSE, consent.purpose.name)
                .set(MEMBER_CONSENT.CHANNEL, consent.channel?.name)
                .set(MEMBER_CONSENT.GRANTED, consent.granted)
                .set(MEMBER_CONSENT.METHOD, consent.method.name)
                .set(MEMBER_CONSENT.WORDING_VERSION, consent.wordingVersion)
                // recorded_at is the database clock's (the column default).
                .set(MEMBER_CONSENT.RECORDED_BY, consent.recordedBy)
                .set(MEMBER_CONSENT.GIVEN_ON, consent.givenOn)
                .returning(MEMBER_CONSENT.ID)
                .fetchOne()
                ?.id,
        )

    override fun history(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberConsentPage =
        MemberConsentPage(
            items =
                dsl
                    .selectFrom(MEMBER_CONSENT)
                    .where(of(organisationId, memberId))
                    .orderBy(MEMBER_CONSENT.RECORDED_AT.desc(), MEMBER_CONSENT.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::consent),
            totalItems = dsl.fetchCount(MEMBER_CONSENT, of(organisationId, memberId)).toLong(),
        )

    override fun all(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberConsent> =
        dsl
            .selectFrom(MEMBER_CONSENT)
            .where(of(organisationId, memberId))
            .orderBy(MEMBER_CONSENT.RECORDED_AT.desc(), MEMBER_CONSENT.ID.desc())
            .fetch(::consent)

    override fun latest(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberConsent> =
        dsl
            .select(MEMBER_CONSENT.asterisk())
            .distinctOn(MEMBER_CONSENT.PURPOSE, MEMBER_CONSENT.CHANNEL)
            .from(MEMBER_CONSENT)
            .where(of(organisationId, memberId))
            .orderBy(
                MEMBER_CONSENT.PURPOSE,
                MEMBER_CONSENT.CHANNEL,
                MEMBER_CONSENT.RECORDED_AT.desc(),
                MEMBER_CONSENT.ID.desc(),
            ).fetch { consent(it.into(MEMBER_CONSENT)) }

    override fun memberErased(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean =
        dsl.fetchExists(
            MEMBER,
            MEMBER.ORGANISATION_ID
                .eq(organisationId)
                .and(MEMBER.ID.eq(memberId))
                .and(MEMBER.ERASED_AT.isNotNull),
        )

    private fun of(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_CONSENT.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_CONSENT.MEMBER_ID.eq(memberId))

    private fun consent(row: ConsentRow) =
        MemberConsent(
            id = checkNotNull(row.id),
            purpose = ConsentPurpose.valueOf(checkNotNull(row.purpose)),
            channel = row.channel?.let(ConsentChannel::valueOf),
            granted = checkNotNull(row.granted),
            method = ConsentMethod.valueOf(checkNotNull(row.method)),
            wordingVersion = checkNotNull(row.wordingVersion),
            recordedAt = checkNotNull(row.recordedAt).toInstant(),
            recordedBy = checkNotNull(row.recordedBy),
            givenOn = row.givenOn,
        )
}
