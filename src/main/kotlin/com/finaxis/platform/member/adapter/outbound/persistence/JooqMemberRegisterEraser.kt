package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.jooq.tables.references.DATA_SUBJECT_REQUEST
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ADDRESS
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT_DROPPED_CANCELLATION
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_PERSON
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.jooq.tables.references.MEMBER_STATUS_REQUEST
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_REASON
import com.finaxis.platform.member.application.privacy.MemberDataEraser
import com.finaxis.platform.member.domain.ERASED_TEXT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Pseudonymises what the register holds of one member (ADR 0062 P15; ERD "Erasure"): required
 * text is overwritten with [ERASED_TEXT], optional personal columns and envelopes are nulled, an
 * identifier's envelope becomes a sealed empty string under a random index, and current rows are
 * ended. Rows are kept, so ids, the history and every financial record stay whole. Consents hold
 * no personal data and verification evidence holds an opaque provider id only.
 */
@Component
class JooqMemberRegisterEraser(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : MemberDataEraser {
    private val random = SecureRandom()

    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        val write = Write(organisationId, memberId, actorId, OffsetDateTime.now())
        member(write)
        person(write)
        addresses(write)
        identifiers(write)
        relatedParties(write)
        employments(write)
        signatories(write)
        requestReasons(write)
        reviewReasons(write)
        historyReasons(write)
        statusRequestReasons(write)
        exitTexts(write)
    }

    private data class Write(
        val organisationId: UUID,
        val memberId: UUID,
        val actorId: UUID,
        val now: OffsetDateTime,
    )

    private fun statusRequestReasons(write: Write) {
        dsl
            .update(MEMBER_STATUS_REQUEST)
            .set(MEMBER_STATUS_REQUEST.REASON, ERASED_TEXT)
            .set(
                MEMBER_STATUS_REQUEST.DECISION_REASON,
                DSL
                    .`when`(MEMBER_STATUS_REQUEST.DECISION_REASON.isNotNull, ERASED_TEXT),
            ).set(MEMBER_STATUS_REQUEST.UPDATED_AT, write.now)
            .set(MEMBER_STATUS_REQUEST.UPDATED_BY, write.actorId)
            .where(MEMBER_STATUS_REQUEST.ORGANISATION_ID.eq(write.organisationId))
            .and(MEMBER_STATUS_REQUEST.MEMBER_ID.eq(write.memberId))
            .execute()
    }

    /** A completed expulsion keeps a constant, which its `CHECK` requires. */
    private fun exitTexts(write: Write) {
        dsl
            .update(MEMBER_EXIT)
            .set(
                MEMBER_EXIT.RESOLUTION_REFERENCE,
                DSL.`when`(MEMBER_EXIT.RESOLUTION_REFERENCE.isNotNull, ERASED_TEXT),
            ).setNull(MEMBER_EXIT.WITHDRAWAL_REASON)
            .set(MEMBER_EXIT.UPDATED_AT, write.now)
            .set(MEMBER_EXIT.UPDATED_BY, write.actorId)
            .where(MEMBER_EXIT.ORGANISATION_ID.eq(write.organisationId))
            .and(MEMBER_EXIT.MEMBER_ID.eq(write.memberId))
            .execute()
        val dropped = MEMBER_EXIT_DROPPED_CANCELLATION
        dsl
            .update(dropped)
            .set(
                dropped.REQUEST_REASON,
                DSL.`when`(dropped.REQUEST_REASON.isNotNull, ERASED_TEXT),
            ).set(
                dropped.REJECTION_REASON,
                DSL.`when`(dropped.REJECTION_REASON.isNotNull, ERASED_TEXT),
            ).set(dropped.UPDATED_AT, write.now)
            .set(dropped.UPDATED_BY, write.actorId)
            .where(dropped.ORGANISATION_ID.eq(write.organisationId))
            .and(dropped.MEMBER_ID.eq(write.memberId))
            .execute()
    }

    private fun reviewReasons(write: Write) {
        dsl
            .update(KYC_REVIEW)
            .setNull(KYC_REVIEW.RETURN_REASON)
            .set(KYC_REVIEW.UPDATED_AT, write.now)
            .set(KYC_REVIEW.UPDATED_BY, write.actorId)
            .where(KYC_REVIEW.ORGANISATION_ID.eq(write.organisationId))
            .and(KYC_REVIEW.MEMBER_ID.eq(write.memberId))
            .and(KYC_REVIEW.RETURN_REASON.isNotNull)
            .execute()
    }

    private fun historyReasons(write: Write) {
        dsl
            .update(MEMBER_TRANSITION_REASON)
            .setNull(MEMBER_TRANSITION_REASON.REASON)
            .set(MEMBER_TRANSITION_REASON.UPDATED_AT, write.now)
            .set(MEMBER_TRANSITION_REASON.UPDATED_BY, write.actorId)
            .where(MEMBER_TRANSITION_REASON.ORGANISATION_ID.eq(write.organisationId))
            .and(MEMBER_TRANSITION_REASON.MEMBER_ID.eq(write.memberId))
            .and(MEMBER_TRANSITION_REASON.REASON.isNotNull)
            .execute()
    }

    private fun member(write: Write) {
        dsl
            .update(MEMBER)
            .set(MEMBER.DISPLAY_NAME, ERASED_TEXT)
            .setNull(MEMBER.STATUS_REASON)
            .setNull(MEMBER.IMPORTED_EXIT_REASON)
            .set(MEMBER.ERASED_AT, write.now)
            .set(MEMBER.UPDATED_AT, write.now)
            .set(MEMBER.UPDATED_BY, write.actorId)
            .set(MEMBER.ROW_VERSION, MEMBER.ROW_VERSION.plus(1))
            .where(MEMBER.ORGANISATION_ID.eq(write.organisationId))
            .and(MEMBER.ID.eq(write.memberId))
            .execute()
    }

    private fun person(write: Write) {
        dsl
            .update(MEMBER_PERSON)
            .set(MEMBER_PERSON.FIRST_NAME, ERASED_TEXT)
            .set(MEMBER_PERSON.LAST_NAME, ERASED_TEXT)
            .setNull(MEMBER_PERSON.MIDDLE_NAME)
            .setNull(MEMBER_PERSON.DATE_OF_BIRTH_ENC)
            .setNull(MEMBER_PERSON.PLACE_OF_BIRTH)
            .setNull(MEMBER_PERSON.OCCUPATION)
            .setNull(MEMBER_PERSON.GENDER)
            .setNull(MEMBER_PERSON.MARITAL_STATUS)
            .setNull(MEMBER_PERSON.NATIONALITY)
            .set(MEMBER_PERSON.UPDATED_AT, write.now)
            .set(MEMBER_PERSON.UPDATED_BY, write.actorId)
            .where(MEMBER_PERSON.ORGANISATION_ID.eq(write.organisationId))
            .and(MEMBER_PERSON.MEMBER_ID.eq(write.memberId))
            .execute()
    }

    private fun addresses(write: Write) {
        dsl
            .update(MEMBER_ADDRESS)
            .set(MEMBER_ADDRESS.LINE_1, ERASED_TEXT)
            .setNull(MEMBER_ADDRESS.LINE_2)
            .setNull(MEMBER_ADDRESS.LOCALITY)
            .setNull(MEMBER_ADDRESS.REGION)
            .setNull(MEMBER_ADDRESS.POSTAL_CODE)
            .set(MEMBER_ADDRESS.COUNTRY_CODE, UNKNOWN_COUNTRY)
            .set(MEMBER_ADDRESS.ENDED_AT, DSL.coalesce(MEMBER_ADDRESS.ENDED_AT, write.now))
            .set(MEMBER_ADDRESS.UPDATED_AT, write.now)
            .set(MEMBER_ADDRESS.UPDATED_BY, write.actorId)
            .where(MEMBER_ADDRESS.ORGANISATION_ID.eq(write.organisationId))
            .and(MEMBER_ADDRESS.MEMBER_ID.eq(write.memberId))
            .execute()
    }

    private fun identifiers(write: Write) {
        val ids =
            dsl
                .select(MEMBER_IDENTIFIER.ID)
                .from(MEMBER_IDENTIFIER)
                .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(write.organisationId))
                .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(write.memberId))
                .fetch(MEMBER_IDENTIFIER.ID)
                .filterNotNull()
        ids.forEach { id ->
            val index = ByteArray(INDEX_BYTES).also(random::nextBytes)
            dsl
                .update(MEMBER_IDENTIFIER)
                .set(
                    MEMBER_IDENTIFIER.VALUE_ENC,
                    cipher.encryptText(
                        write.organisationId,
                        MemberIdentifierCiphertextSource.valueContext(id),
                        "",
                    ),
                ).set(MEMBER_IDENTIFIER.BLIND_INDEX, index)
                .set(MEMBER_IDENTIFIER.IS_LIVE, false)
                .setNull(MEMBER_IDENTIFIER.EXPIRES_ON)
                .set(
                    MEMBER_IDENTIFIER.SUPERSEDED_AT,
                    DSL.coalesce(MEMBER_IDENTIFIER.SUPERSEDED_AT, write.now),
                ).set(MEMBER_IDENTIFIER.UPDATED_AT, write.now)
                .set(MEMBER_IDENTIFIER.UPDATED_BY, write.actorId)
                .set(MEMBER_IDENTIFIER.ROW_VERSION, MEMBER_IDENTIFIER.ROW_VERSION.plus(1))
                .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(write.organisationId))
                .and(MEMBER_IDENTIFIER.ID.eq(id))
                .execute()
        }
    }

    private fun relatedParties(write: Write) {
        dsl
            .update(MEMBER_RELATED_PARTY)
            .set(MEMBER_RELATED_PARTY.FULL_NAME, ERASED_TEXT)
            .set(MEMBER_RELATED_PARTY.RELATIONSHIP, ERASED_TEXT)
            .setNull(MEMBER_RELATED_PARTY.CONTACT_ENC)
            .setNull(MEMBER_RELATED_PARTY.DATE_OF_BIRTH_ENC)
            .setNull(MEMBER_RELATED_PARTY.GUARDIAN_NAME)
            .setNull(MEMBER_RELATED_PARTY.GUARDIAN_CONTACT_ENC)
            .setNull(MEMBER_RELATED_PARTY.IDENTIFICATION_TYPE)
            .setNull(MEMBER_RELATED_PARTY.IDENTIFICATION_NUMBER_ENC)
            .set(
                MEMBER_RELATED_PARTY.ENDED_AT,
                DSL.coalesce(MEMBER_RELATED_PARTY.ENDED_AT, write.now),
            ).set(MEMBER_RELATED_PARTY.UPDATED_AT, write.now)
            .set(MEMBER_RELATED_PARTY.UPDATED_BY, write.actorId)
            .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(write.organisationId))
            .and(MEMBER_RELATED_PARTY.MEMBER_ID.eq(write.memberId))
            .execute()
    }

    private fun employments(write: Write) {
        dsl
            .update(MEMBER_EMPLOYMENT)
            .setNull(MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC)
            .setNull(MEMBER_EMPLOYMENT.PAYROLL_BLIND_INDEX)
            .set(MEMBER_EMPLOYMENT.ENDED_AT, DSL.coalesce(MEMBER_EMPLOYMENT.ENDED_AT, write.now))
            .set(MEMBER_EMPLOYMENT.UPDATED_AT, write.now)
            .set(MEMBER_EMPLOYMENT.UPDATED_BY, write.actorId)
            .where(MEMBER_EMPLOYMENT.ORGANISATION_ID.eq(write.organisationId))
            .and(MEMBER_EMPLOYMENT.MEMBER_ID.eq(write.memberId))
            .execute()
    }

    private fun signatories(write: Write) {
        dsl
            .update(MEMBER_SIGNATORY)
            .set(MEMBER_SIGNATORY.ROLE, ERASED_TEXT)
            .set(MEMBER_SIGNATORY.ENDED_AT, DSL.coalesce(MEMBER_SIGNATORY.ENDED_AT, write.now))
            .set(MEMBER_SIGNATORY.UPDATED_AT, write.now)
            .set(MEMBER_SIGNATORY.UPDATED_BY, write.actorId)
            .where(MEMBER_SIGNATORY.ORGANISATION_ID.eq(write.organisationId))
            .and(
                MEMBER_SIGNATORY.MEMBER_ID
                    .eq(write.memberId)
                    .or(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID.eq(write.memberId)),
            ).execute()
    }

    private fun requestReasons(write: Write) {
        dsl
            .update(DATA_SUBJECT_REQUEST)
            .set(DATA_SUBJECT_REQUEST.REFUSAL_REASON, ERASED_TEXT)
            .set(DATA_SUBJECT_REQUEST.UPDATED_AT, write.now)
            .where(DATA_SUBJECT_REQUEST.ORGANISATION_ID.eq(write.organisationId))
            .and(DATA_SUBJECT_REQUEST.MEMBER_ID.eq(write.memberId))
            .and(DATA_SUBJECT_REQUEST.REFUSAL_REASON.isNotNull)
            .execute()
    }

    private companion object {
        /** A user-assigned ISO 3166 code: no country. */
        const val UNKNOWN_COUNTRY = "ZZ"
        const val INDEX_BYTES = 32
    }
}
