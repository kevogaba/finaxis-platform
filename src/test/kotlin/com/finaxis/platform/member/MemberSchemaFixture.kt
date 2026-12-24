package com.finaxis.platform.member

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.IDENTITY_VERIFICATION
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Writes the tenant, branch and member rows the member tests need. */
class MemberSchemaFixture(
    private val dsl: DSLContext,
) {
    fun organisation(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(ORGANISATION)
            .set(ORGANISATION.ID, id)
            .set(ORGANISATION.TENANT_CODE, "MB-" + id.toString().takeLast(12))
            .set(ORGANISATION.DISPLAY_NAME, "Member test")
            .set(ORGANISATION.COUNTRY_CODE, "KE")
            .set(ORGANISATION.BASE_CURRENCY_CODE, "KES")
            .set(ORGANISATION.TIMEZONE, "UTC")
            .set(ORGANISATION.STATUS, "ACTIVE")
            .set(ORGANISATION.ACTIVATED_AT, now)
            .set(ORGANISATION.CREATED_AT, now)
            .set(ORGANISATION.UPDATED_AT, now)
            .execute()
        return id
    }

    fun branch(
        organisationId: UUID,
        code: String = "HQ",
    ): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(BRANCH)
            .set(BRANCH.ID, id)
            .set(BRANCH.ORGANISATION_ID, organisationId)
            .set(BRANCH.BRANCH_CODE, code)
            .set(BRANCH.BRANCH_NAME, "Branch $code")
            .set(BRANCH.BRANCH_TYPE, "BRANCH")
            .set(BRANCH.STATUS, "ACTIVE")
            .set(BRANCH.TIMEZONE, "UTC")
            .set(BRANCH.CREATED_AT, now)
            .set(BRANCH.UPDATED_AT, now)
            .execute()
        return id
    }

    /** What a member row varies in; a numbered one is `ACTIVE` with an admission date. */
    data class Row(
        val number: String? = null,
        val status: String = if (number == null) "DRAFT" else "ACTIVE",
        val type: String = "INDIVIDUAL",
        val admittedOn: LocalDate? = number?.let { LocalDate.parse("2027-01-01") },
        val submittedBy: UUID? = null,
    )

    /** Inserts [row] as a member of the tenant at its home branch. */
    fun member(
        organisationId: UUID,
        branchId: UUID,
        row: Row = Row(),
    ): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER)
            .set(MEMBER.ID, id)
            .set(MEMBER.ORGANISATION_ID, organisationId)
            .set(MEMBER.MEMBER_NUMBER, row.number)
            .set(MEMBER.MEMBER_TYPE, row.type)
            .set(MEMBER.STATUS, row.status)
            .set(MEMBER.HOME_BRANCH_ID, branchId)
            .set(MEMBER.DISPLAY_NAME, "Test Member")
            .set(MEMBER.ADMITTED_ON, row.admittedOn)
            .set(MEMBER.SUBMITTED_BY, row.submittedBy)
            .set(MEMBER.SUBMITTED_AT, row.submittedBy?.let { now })
            .set(MEMBER.CREATED_AT, now)
            .set(MEMBER.UPDATED_AT, now)
            .execute()
        return id
    }

    /** What an identifier row varies in. The envelope is stored as given. */
    data class Identifier(
        val type: String = "NATIONAL_ID",
        val index: ByteArray = ByteArray(32) { 1 },
        val envelope: String = "not-read",
        val live: Boolean = false,
        val supersededAt: OffsetDateTime? = null,
        val verification: String = "UNVERIFIED",
        val expiresOn: LocalDate? = null,
    )

    /** Inserts [identifier] for the member under the row id [id]. */
    fun identifier(
        organisationId: UUID,
        memberId: UUID,
        identifier: Identifier = Identifier(),
        id: UUID = uuidV7(),
    ): UUID {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_IDENTIFIER)
            .set(MEMBER_IDENTIFIER.ID, id)
            .set(MEMBER_IDENTIFIER.ORGANISATION_ID, organisationId)
            .set(MEMBER_IDENTIFIER.MEMBER_ID, memberId)
            .set(MEMBER_IDENTIFIER.IDENTIFIER_TYPE, identifier.type)
            .set(MEMBER_IDENTIFIER.VALUE_ENC, identifier.envelope)
            .set(MEMBER_IDENTIFIER.BLIND_INDEX, identifier.index)
            .set(MEMBER_IDENTIFIER.IS_LIVE, identifier.live)
            .set(MEMBER_IDENTIFIER.SUPERSEDED_AT, identifier.supersededAt)
            .set(MEMBER_IDENTIFIER.VERIFICATION_STATUS, identifier.verification)
            .set(MEMBER_IDENTIFIER.EXPIRES_ON, identifier.expiresOn)
            .set(MEMBER_IDENTIFIER.CREATED_AT, now)
            .set(MEMBER_IDENTIFIER.UPDATED_AT, now)
            .execute()
        return id
    }

    /** What an identity verification row varies in. */
    data class Verification(
        val source: String = "MANUAL",
        val outcome: String = "VERIFIED",
        val documentSeen: String? = "NATIONAL_ID_CARD",
        val reference: String? = null,
        val fallbackReason: String? = null,
    )

    /** Inserts [verification] of the identifier. */
    fun verification(
        organisationId: UUID,
        identifierId: UUID,
        verification: Verification = Verification(),
    ): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(IDENTITY_VERIFICATION)
            .set(IDENTITY_VERIFICATION.ID, id)
            .set(IDENTITY_VERIFICATION.ORGANISATION_ID, organisationId)
            .set(IDENTITY_VERIFICATION.MEMBER_IDENTIFIER_ID, identifierId)
            .set(IDENTITY_VERIFICATION.SOURCE, verification.source)
            .set(IDENTITY_VERIFICATION.OUTCOME, verification.outcome)
            .set(IDENTITY_VERIFICATION.DOCUMENT_SEEN, verification.documentSeen)
            .set(IDENTITY_VERIFICATION.EXTERNAL_REFERENCE, verification.reference)
            .set(IDENTITY_VERIFICATION.FALLBACK_REASON, verification.fallbackReason)
            .set(IDENTITY_VERIFICATION.VERIFIED_BY, uuidV7())
            .set(IDENTITY_VERIFICATION.VERIFIED_AT, now)
            .set(IDENTITY_VERIFICATION.CREATED_AT, now)
            .execute()
        return id
    }

    /** What a related-party row varies in. Envelopes are stored as given. */
    data class Party(
        val kind: String = "NEXT_OF_KIN",
        val name: String = "Related Person",
        val relationship: String = "Sibling",
        val percent: BigDecimal? = null,
        val guardianName: String? = null,
        val identificationType: String? = null,
        val identificationNumber: String? = null,
    )

    /** Inserts [party] for the member. */
    fun relatedParty(
        organisationId: UUID,
        memberId: UUID,
        party: Party = Party(),
    ): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_RELATED_PARTY)
            .set(MEMBER_RELATED_PARTY.ID, id)
            .set(MEMBER_RELATED_PARTY.ORGANISATION_ID, organisationId)
            .set(MEMBER_RELATED_PARTY.MEMBER_ID, memberId)
            .set(MEMBER_RELATED_PARTY.RELATION_KIND, party.kind)
            .set(MEMBER_RELATED_PARTY.FULL_NAME, party.name)
            .set(MEMBER_RELATED_PARTY.RELATIONSHIP, party.relationship)
            .set(MEMBER_RELATED_PARTY.ALLOCATION_PERCENT, party.percent)
            .set(MEMBER_RELATED_PARTY.GUARDIAN_NAME, party.guardianName)
            .set(MEMBER_RELATED_PARTY.IDENTIFICATION_TYPE, party.identificationType)
            .set(MEMBER_RELATED_PARTY.IDENTIFICATION_NUMBER_ENC, party.identificationNumber)
            .set(MEMBER_RELATED_PARTY.CREATED_AT, now)
            .set(MEMBER_RELATED_PARTY.UPDATED_AT, now)
            .execute()
        return id
    }
}
