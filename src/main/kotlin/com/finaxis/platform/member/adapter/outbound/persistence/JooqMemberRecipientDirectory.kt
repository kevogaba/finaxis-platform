package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.jooq.tables.references.MEMBER
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * A member as a message's recipient: their language, name and number. The register holds no phone
 * number or email address until #537, and no related party until then either.
 */
@Component
class JooqMemberRecipientDirectory(
    private val dsl: DSLContext,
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
                Recipient(
                    language = language,
                    values =
                        listOfNotNull(
                            name?.let { "member_name" to it },
                            number?.let { "member_number" to it },
                        ).toMap(),
                    phoneNumber = null,
                    email = null,
                )
            }
    }
}
