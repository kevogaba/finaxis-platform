package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberEvents
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * A member as a message's recipient: their language, name, number, and current phone number and
 * email address, opened here inside the tenant's data scope when the message is sent. The notice
 * of a changed contact goes to the replaced phone number instead, named by the message's subject.
 * No related party yet.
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
                        ).toMap(),
                    phoneNumber = contacts[IdentifierType.PHONE],
                    email = contacts[IdentifierType.EMAIL],
                )
            }
    }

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
}
