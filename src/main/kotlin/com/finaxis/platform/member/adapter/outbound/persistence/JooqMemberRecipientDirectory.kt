package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberCountryLookup
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberRelatedPartyStore
import com.finaxis.platform.member.application.OwnedRelatedParty
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberExitStatus
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.nomineeAddress
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * A member as a message's recipient: their language, name, number, and current phone number and
 * email address, opened here inside the tenant's data scope when the message is sent. The notice
 * of a changed contact goes to the replaced phone number instead, named by the message's subject.
 * A message about one of the member's dated records (a KYC review, an identifier or a document)
 * also gets `due_date`, its date. No message reaches a member recorded as dead. A related party is
 * resolved only as the nominee of a death.
 */
@Component
class JooqMemberRecipientDirectory(
    private val dsl: DSLContext,
    private val identifiers: MemberIdentifierStore,
    private val relatedParties: MemberRelatedPartyStore,
    private val countries: MemberCountryLookup,
    private val businessDates: MemberBusinessDateLookup,
) : RecipientDirectory {
    override fun resolve(query: RecipientQuery): Recipient? =
        when (query.recipientKind) {
            RecipientKind.MEMBER -> member(query)
            RecipientKind.RELATED_PARTY -> nominee(query)
        }

    private fun member(query: RecipientQuery): Recipient? {
        val (organisationId, _, recipientId) = query
        return dsl
            .select(MEMBER.PREFERRED_LANGUAGE, MEMBER.DISPLAY_NAME, MEMBER.MEMBER_NUMBER)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.ID.eq(recipientId))
            // Nothing is sent to an erased member.
            .and(MEMBER.ERASED_AT.isNull)
            // Nor to one a legacy import recorded as dead.
            .and(MEMBER.IMPORTED_EXIT_REASON.isDistinctFrom(MemberExitKind.DECEASED.name))
            // Nor to one an exit recorded as dead, unless that exit was cancelled.
            .andNotExists(
                DSL
                    .selectOne()
                    .from(MEMBER_EXIT)
                    .where(MEMBER_EXIT.ORGANISATION_ID.eq(organisationId))
                    .and(MEMBER_EXIT.MEMBER_ID.eq(MEMBER.ID))
                    .and(MEMBER_EXIT.EXIT_KIND.eq(MemberExitKind.DECEASED.name))
                    .and(MEMBER_EXIT.STATUS.ne(MemberExitStatus.WITHDRAWN.name)),
            ).fetchOne()
            ?.let { (language, name, number) ->
                val contacts = contactsOf(query)
                Recipient(
                    language = language,
                    values =
                        listOfNotNull(
                            name?.let { "member_name" to it },
                            number?.let { "member_number" to it },
                            query.subjectId
                                ?.let { dateOf(organisationId, recipientId, it) }
                                ?.let { "due_date" to DATE.format(it) },
                        ).toMap(),
                    phoneNumber = contacts[IdentifierType.PHONE],
                    email = contacts[IdentifierType.EMAIL],
                )
            }
    }

    /**
     * A nominee of a member who died, told of it and nothing else. `member_name` is the member who
     * died, in that member's language; the address is read from the nominee's contact, or the
     * guardian's for a nominee under 18.
     */
    private fun nominee(query: RecipientQuery): Recipient? {
        val organisationId = query.organisationId
        val today =
            businessDates
                .currentBusinessDate(organisationId)
                .takeIf { query.eventCode == MemberEvents.DECEASED_NOMINEE }
        return today?.let {
            TenantDataScope
                .within(organisationId) {
                    relatedParties.find(organisationId, query.recipientId)
                }?.takeIf { owned -> owned.party.kind == RelationKind.NOMINEE }
                ?.let { owned -> toNominee(organisationId, owned, today) }
        }
    }

    private fun toNominee(
        organisationId: UUID,
        owned: OwnedRelatedParty,
        today: LocalDate,
    ): Recipient? =
        dsl
            .select(MEMBER.PREFERRED_LANGUAGE, MEMBER.DISPLAY_NAME)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.ID.eq(owned.memberId))
            .and(MEMBER.ERASED_AT.isNull)
            .fetchOne()
            ?.let { (language, name) ->
                val country = countries.countryCode(organisationId)
                val address = nomineeAddress(owned.party, today, country)
                Recipient(
                    language = language,
                    values = listOfNotNull(name?.let { "member_name" to it }).toMap(),
                    phoneNumber = address.phoneNumber,
                    email = address.email,
                    displayName = owned.party.fullName,
                )
            }

    /** The date of the member's review, identifier or document [subjectId], if it has one. */
    private fun dateOf(
        organisationId: UUID,
        memberId: UUID,
        subjectId: UUID,
    ): LocalDate? =
        dsl
            .select(KYC_REVIEW.DUE_ON)
            .from(KYC_REVIEW)
            .where(KYC_REVIEW.ORGANISATION_ID.eq(organisationId))
            .and(KYC_REVIEW.MEMBER_ID.eq(memberId))
            .and(KYC_REVIEW.ID.eq(subjectId))
            .unionAll(
                DSL
                    .select(MEMBER_IDENTIFIER.EXPIRES_ON)
                    .from(MEMBER_IDENTIFIER)
                    .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
                    .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(memberId))
                    .and(MEMBER_IDENTIFIER.ID.eq(subjectId)),
            ).unionAll(
                DSL
                    .select(MEMBER_DOCUMENT.EXPIRES_ON)
                    .from(MEMBER_DOCUMENT)
                    .where(MEMBER_DOCUMENT.ORGANISATION_ID.eq(organisationId))
                    .and(MEMBER_DOCUMENT.MEMBER_ID.eq(memberId))
                    .and(MEMBER_DOCUMENT.ID.eq(subjectId)),
            ).fetchOne()
            ?.value1()

    /**
     * The current phone and email, but for a changed contact only the number the member held
     * before, never the current one.
     */
    private fun contactsOf(query: RecipientQuery): Map<IdentifierType, String> =
        TenantDataScope.within(query.organisationId) {
            val found =
                if (query.eventCode == MemberEvents.CONTACT_CHANGED) {
                    listOfNotNull(
                        query.subjectId?.let {
                            identifiers.find(query.organisationId, query.recipientId, it)
                        },
                    )
                } else {
                    identifiers.current(query.organisationId, query.recipientId)
                }
            found
                .filter { it.type == IdentifierType.PHONE || it.type == IdentifierType.EMAIL }
                .associate { it.type to it.value }
        }

    private companion object {
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}
