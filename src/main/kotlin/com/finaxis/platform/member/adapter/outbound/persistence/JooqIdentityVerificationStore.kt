package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.IDENTITY_VERIFICATION
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.member.application.IdentityVerificationPage
import com.finaxis.platform.member.application.IdentityVerificationRecord
import com.finaxis.platform.member.application.IdentityVerificationStore
import com.finaxis.platform.member.application.NewIdentityVerification
import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.FallbackReason
import com.finaxis.platform.member.domain.MemberTransition
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.UUID

/** `identity_verification` in PostgreSQL, append-only; every statement is one tenant's. */
@Component
class JooqIdentityVerificationStore(
    private val dsl: DSLContext,
) : IdentityVerificationStore {
    override fun append(verification: NewIdentityVerification) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(IDENTITY_VERIFICATION)
            .set(IDENTITY_VERIFICATION.ORGANISATION_ID, verification.organisationId)
            .set(IDENTITY_VERIFICATION.MEMBER_IDENTIFIER_ID, verification.identifierId)
            .set(IDENTITY_VERIFICATION.SOURCE, verification.source.name)
            .set(IDENTITY_VERIFICATION.OUTCOME, verification.evidence.outcome.name)
            .set(IDENTITY_VERIFICATION.DOCUMENT_SEEN, verification.evidence.documentSeen?.name)
            .set(IDENTITY_VERIFICATION.EXTERNAL_REFERENCE, verification.evidence.externalReference)
            .set(IDENTITY_VERIFICATION.FALLBACK_REASON, verification.fallbackReason?.name)
            .set(IDENTITY_VERIFICATION.VERIFIED_BY, verification.verifiedBy)
            .set(IDENTITY_VERIFICATION.VERIFIED_AT, now)
            .set(IDENTITY_VERIFICATION.CREATED_AT, now)
            .set(IDENTITY_VERIFICATION.CREATED_BY, verification.verifiedBy)
            .execute()
    }

    override fun hasSubmitted(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(MEMBER)
                .where(MEMBER.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER.ID.eq(memberId))
                .and(MEMBER.SUBMITTED_BY.eq(actorId)),
        ) ||
            dsl.fetchExists(
                dsl
                    .selectOne()
                    .from(MEMBER_TRANSITION_LOG)
                    .where(MEMBER_TRANSITION_LOG.ORGANISATION_ID.eq(organisationId))
                    .and(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(memberId))
                    .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq(MemberTransition.SUBMIT.name))
                    .and(MEMBER_TRANSITION_LOG.CREATED_BY.eq(actorId)),
            )

    override fun page(
        organisationId: UUID,
        memberId: UUID,
        identifierId: UUID,
        page: Int,
        size: Int,
    ): IdentityVerificationPage? {
        val known =
            dsl.fetchExists(
                dsl
                    .selectOne()
                    .from(MEMBER_IDENTIFIER)
                    .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
                    .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(memberId))
                    .and(MEMBER_IDENTIFIER.ID.eq(identifierId)),
            )
        if (!known) return null
        val matching =
            IDENTITY_VERIFICATION.ORGANISATION_ID
                .eq(organisationId)
                .and(IDENTITY_VERIFICATION.MEMBER_IDENTIFIER_ID.eq(identifierId))
        val items =
            dsl
                .selectFrom(IDENTITY_VERIFICATION)
                .where(matching)
                .orderBy(IDENTITY_VERIFICATION.VERIFIED_AT.desc(), IDENTITY_VERIFICATION.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch { row ->
                    IdentityVerificationRecord(
                        id = checkNotNull(row.id),
                        source = IdentityVerificationSource.valueOf(checkNotNull(row.source)),
                        outcome = VerificationOutcome.valueOf(checkNotNull(row.outcome)),
                        documentSeen = row.documentSeen?.let(DocumentSeen::valueOf),
                        externalReference = row.externalReference,
                        fallbackReason = row.fallbackReason?.let(FallbackReason::valueOf),
                        verifiedBy = checkNotNull(row.verifiedBy),
                        verifiedAt = checkNotNull(row.verifiedAt).toInstant(),
                    )
                }
        return IdentityVerificationPage(
            items,
            dsl.fetchCount(IDENTITY_VERIFICATION, matching).toLong(),
        )
    }
}
