package com.finaxis.platform.shares.application.buildup

import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.member.AdmittedMembers
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** How many members one transaction of the reminders looks at. */
const val BUILDUP_REMINDER_BATCH = 500

/** What one batch asked for, and where the next one starts; null when there is none. */
data class BuildupReminderBatch(
    val requested: Int,
    val next: UUID?,
)

/**
 * Asks for the message to members who are behind with their shares (#560, ADR 0064 S8), a batch to
 * a transaction. A member is written to once for each milestone: the dedupe key holds both, so a
 * repeat asks for nothing.
 */
@Component
class ShareBuildupReminders(
    private val members: AdmittedMembers,
    private val rules: ShareBuildupRules,
    private val messaging: MemberMessaging,
) {
    /** The next [BUILDUP_REMINDER_BATCH] members after [after]. */
    @Transactional
    fun remind(
        organisationId: UUID,
        today: LocalDate,
        after: UUID?,
    ): BuildupReminderBatch {
        val rule = rules.on(organisationId, today) ?: return BuildupReminderBatch(0, null)
        val batch = members.page(organisationId, null, after, BUILDUP_REMINDER_BATCH)
        val requested =
            rules.behind(organisationId, batch, rule, today).count {
                messaging.request(
                    MemberMessage(
                        organisationId = organisationId,
                        eventCode = EVENT,
                        recipientKind = RecipientKind.MEMBER,
                        recipientId = it.memberId,
                        dedupeKey = "share-buildup:${it.memberId}:${it.arrears.milestone}",
                    ),
                )
            }
        return BuildupReminderBatch(
            requested,
            batch.lastOrNull()?.memberId?.takeIf { batch.size == BUILDUP_REMINDER_BATCH },
        )
    }

    private companion object {
        const val EVENT = "member.shares.overdue"
    }
}
