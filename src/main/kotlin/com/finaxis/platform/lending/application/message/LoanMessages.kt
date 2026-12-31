package com.finaxis.platform.lending.application.message

import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** The events a member is told of about a loan (`V147`). */
object LoanMessageEvents {
    /** The application was handed in. */
    const val RECEIVED = "member.loan.received"

    /** The application was refused. */
    const val REFUSED = "member.loan.refused"

    /** The application was agreed to, and the offer waits. */
    const val OFFERED = "member.loan.offered"

    /** The loan runs. */
    const val PAID_OUT = "member.loan.paid_out"

    /** An instalment falls due soon. */
    const val DUE_SOON = "member.loan.due_soon"

    /** The member is late. */
    const val IN_ARREARS = "member.loan.in_arrears"
}

/** A loan somebody is to be written to about; [dueOn] is the instalment, when it is about one. */
data class LoanReminder(
    val loanId: UUID,
    val memberId: UUID,
    val dueOn: LocalDate? = null,
)

/**
 * Asks for the messages about loans (#617, ADR 0069 N4), in the transaction of what they tell of.
 * They hold ids and codes only; the texts name no amount.
 */
@Component
class LoanMessages(
    private val messaging: MemberMessaging,
) {
    /** Tells the member that [application] made [transition], when that is something to hear of. */
    fun moved(
        application: LoanApplication,
        transition: LoanApplicationTransition,
    ) {
        val event = eventOf(application, transition) ?: return
        request(
            application.organisationId,
            application.memberId,
            event,
            application.id,
            "$event:${application.id}:${application.rowVersion}",
        )
    }

    /** Asks once for the reminder of one instalment; false when it was asked for before. */
    fun dueSoon(
        organisationId: UUID,
        reminder: LoanReminder,
    ): Boolean =
        request(
            organisationId,
            reminder.memberId,
            LoanMessageEvents.DUE_SOON,
            reminder.loanId,
            dueKey(reminder.loanId, checkNotNull(reminder.dueOn)),
        )

    /** Asks for the message that a loan is late, once in the month of [today]. */
    fun inArrears(
        organisationId: UUID,
        reminder: LoanReminder,
        today: LocalDate,
    ): Boolean =
        request(
            organisationId,
            reminder.memberId,
            LoanMessageEvents.IN_ARREARS,
            reminder.loanId,
            "loan-arrears:${reminder.loanId}:${YearMonth.from(today)}",
        )

    private fun request(
        organisationId: UUID,
        memberId: UUID,
        event: String,
        subjectId: UUID,
        dedupeKey: String,
    ): Boolean =
        messaging.request(
            MemberMessage(
                organisationId = organisationId,
                eventCode = event,
                recipientKind = RecipientKind.MEMBER,
                recipientId = memberId,
                dedupeKey = dedupeKey,
                subjectId = subjectId,
            ),
        )

    private fun eventOf(
        application: LoanApplication,
        transition: LoanApplicationTransition,
    ): String? =
        when (transition) {
            LoanApplicationTransition.SUBMIT -> {
                LoanMessageEvents.RECEIVED
            }

            LoanApplicationTransition.REJECT -> {
                LoanMessageEvents.REFUSED
            }

            LoanApplicationTransition.OFFER -> {
                LoanMessageEvents.OFFERED
            }

            // Another schedule for a loan that runs already pays nothing out.
            LoanApplicationTransition.DISBURSE -> {
                LoanMessageEvents.PAID_OUT.takeUnless { application.kind.reschedules }
            }

            else -> {
                null
            }
        }

    /** The key of a reminder, by which its text finds the instalment it is about. */
    companion object {
        /** The dedupe key of the reminder of what [loanId] has to pay on [dueOn]. */
        fun dueKey(
            loanId: UUID,
            dueOn: LocalDate,
        ): String = "loan-due:$loanId:$dueOn"
    }
}
