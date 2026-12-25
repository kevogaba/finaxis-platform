package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberEvents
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
 * also gets `due_date`, its date. No related party yet.
 */
@Component
class JooqMemberRecipientDirectory(
    private val dsl: DSLContext,
    private val identifiers: MemberIdentifierStore,
) : RecipientDirectory {
    override fun resolve(query: RecipientQuery): Recipient? {
        val (organisationId, recipientKind, recipientId) = query
        if (recipientKind != RecipientKind.MEMBER) return null
        return dsl
            .select(MEMBER.PREFERRED_LANGUAGE, MEMBER.DISPLAY_NAME, MEMBER.MEMBER_NUMBER)
            .from(MEMBER)
            .where(MEMBER.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER.ID.eq(recipientId))
            // Nothing is sent to an erased member.
            .and(MEMBER.ERASED_AT.isNull)
            .fetchOne()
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
