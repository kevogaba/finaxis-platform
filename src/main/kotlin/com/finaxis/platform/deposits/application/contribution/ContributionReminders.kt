package com.finaxis.platform.deposits.application.contribution

import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.deposits.application.account.DepositDues
import com.finaxis.platform.member.AdmittedMembers
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** How many members one transaction of the reminders looks at. */
const val CONTRIBUTION_REMINDER_BATCH = 500

/** What one batch asked for, and where the next one starts; null when there is none. */
data class ContributionReminderBatch(
    val requested: Int,
    val next: UUID?,
)

/**
 * Asks for the message to members who are behind with their monthly deposits (#598, ADR 0068 N4),
 * a batch to a transaction. A member is written to once a month: the dedupe key holds both, so a
 * repeat asks for nothing.
 */
@Component
class ContributionReminders(
    private val members: AdmittedMembers,
    private val dues: DepositDues,
    private val messaging: MemberMessaging,
) {
    /** The next [CONTRIBUTION_REMINDER_BATCH] members after [after]. */
    @Transactional
    fun remind(
        organisationId: UUID,
        today: LocalDate,
        after: UUID?,
    ): ContributionReminderBatch {
        val batch = members.page(organisationId, null, after, CONTRIBUTION_REMINDER_BATCH)
        val requested =
            dues.behind(organisationId, batch, today).count {
                val memberId = it.member.memberId
                messaging.request(
                    MemberMessage(
                        organisationId = organisationId,
                        eventCode = EVENT,
                        recipientKind = RecipientKind.MEMBER,
                        recipientId = memberId,
                        dedupeKey = "bosa-contribution:$memberId:${YearMonth.from(today)}",
                    ),
                )
            }
        return ContributionReminderBatch(
            requested,
            batch.lastOrNull()?.memberId?.takeIf { batch.size == CONTRIBUTION_REMINDER_BATCH },
        )
    }

    private companion object {
        const val EVENT = "member.deposits.behind"
    }
}
