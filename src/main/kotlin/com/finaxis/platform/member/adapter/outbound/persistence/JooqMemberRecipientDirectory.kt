package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.domain.IdentifierType
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * A member as a message's recipient: their language, name, number, and current phone number and
 * email address, opened here inside the tenant's data scope when the message is sent. No related
 * party yet.
 */
@Component
class JooqMemberRecipientDirectory(
    private val dsl: DSLContext,
    private val identifiers: MemberIdentifierStore,
) : RecipientDirectory {
    override fun resolve(
        organisationId: UUID,
        recipientKind: RecipientKind,
        recipientId: UUID,
    ): Recipient? {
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
                val contacts = contactsOf(organisationId, recipientId)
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

    private fun contactsOf(
        organisationId: UUID,
        memberId: UUID,
    ): Map<IdentifierType, String> =
        TenantDataScope.within(organisationId) {
            identifiers
                .current(organisationId, memberId)
                .filter { it.type == IdentifierType.PHONE || it.type == IdentifierType.EMAIL }
                .associate { it.type to it.value }
        }
}
