package com.finaxis.platform.member.application.kyc

import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.member.domain.KycReminderStage
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** How many reviews, or members, one transaction of the reminders takes. */
const val KYC_REMINDER_BATCH = 500

/**
 * How long after a number or document expired its reminder is still asked for, so that a job that
 * did not run for a while catches up without writing to everyone with an old date.
 */
const val KYC_EXPIRY_CATCH_UP_DAYS = 30L

/** What one batch of expiring numbers and documents did, and where the next one starts. */
data class EvidenceBatch(
    val requested: Int,
    val next: UUID?,
)

/**
 * Asks for the reminders of one tenant (ADR 0062 W4), a batch to a transaction, so that what was
 * asked and what records it commit together. A repeat asks for nothing: the dedupe key holds the
 * record and the stage.
 */
@Component
class KycReminders(
    private val store: KycReminderStore,
    private val messaging: MemberMessaging,
) {
    /**
     * Up to [KYC_REMINDER_BATCH] reviews at [stage] on [today], each marked with the stage so
     * that the next call takes others; answers how many.
     */
    @Transactional
    fun remindReviews(
        organisationId: UUID,
        stage: KycReminderStage,
        today: LocalDate,
    ): Int {
        val due = store.lockReviewsToRemind(organisationId, stage, today, KYC_REMINDER_BATCH)
        due.forEach {
            request(organisationId, stage, it.memberId, it.reviewId)
            store.markReminded(organisationId, it.reviewId, stage, SystemActor.ID)
        }
        return due.size
    }

    /**
     * The expiring identity numbers and documents of the next [KYC_REMINDER_BATCH] members after
     * [after]. A number and a scan of one member that expire on one day are one reminder, about
     * the number.
     */
    @Transactional
    fun remindEvidence(
        organisationId: UUID,
        today: LocalDate,
        after: UUID?,
    ): EvidenceBatch {
        val from = today.minusDays(KYC_EXPIRY_CATCH_UP_DAYS)
        val to = KycReminderStage.DUE_30.latestDate(today)
        val members =
            store.membersWithExpiring(organisationId, from, to, after, KYC_REMINDER_BATCH)
        if (members.isEmpty()) return EvidenceBatch(0, null)
        val requested =
            store
                .expiring(organisationId, members, from, to)
                .groupBy { it.memberId to it.expiresOn }
                .values
                .count { sameDay ->
                    val about =
                        sameDay.minWith(
                            compareByDescending<ExpiringEvidence> { it.identifier }
                                .thenBy { it.subjectId },
                        )
                    val stage = checkNotNull(KycReminderStage.of(about.expiresOn, today))
                    request(organisationId, stage, about.memberId, about.subjectId)
                }
        return EvidenceBatch(
            requested,
            members.last().takeIf { members.size == KYC_REMINDER_BATCH },
        )
    }

    private fun request(
        organisationId: UUID,
        stage: KycReminderStage,
        memberId: UUID,
        subjectId: UUID,
    ): Boolean =
        messaging.request(
            MemberMessage(
                organisationId = organisationId,
                eventCode = stage.eventCode,
                recipientKind = RecipientKind.MEMBER,
                recipientId = memberId,
                dedupeKey = stage.dedupeKey(subjectId),
                subjectId = subjectId,
            ),
        )
}
