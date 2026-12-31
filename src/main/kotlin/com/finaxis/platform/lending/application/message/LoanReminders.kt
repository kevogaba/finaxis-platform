package com.finaxis.platform.lending.application.message

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** How many loans one transaction of the reminders looks at. */
const val LOAN_REMINDER_BATCH = 500

/** How many days before an instalment falls due the member is told. */
const val DAYS_BEFORE_DUE = 3L

/** What a loan is written about in the night. */
enum class LoanReminderKind {
    /** An instalment falls due within [DAYS_BEFORE_DUE] days. */
    DUE_SOON,

    /** Something that was due is not paid. */
    IN_ARREARS,
}

/** Finds the loans to write about, always within one tenant and in the order of their ids. */
interface LoanReminderStore {
    /**
     * Up to [limit] running loans after [after] whose next instalment falls due from [today]
     * until [until] and is not paid yet, with that instalment's day.
     */
    fun dueSoon(
        organisationId: UUID,
        today: LocalDate,
        until: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<LoanReminder>

    /** Up to [limit] running loans after [after] that are late. */
    fun late(
        organisationId: UUID,
        after: UUID?,
        limit: Int,
    ): List<LoanReminder>
}

/** What one batch asked for, and where the next one starts; null when there is none. */
data class LoanReminderBatch(
    val requested: Int,
    val next: UUID?,
)

/**
 * Asks for the nightly messages about loans (#617), a batch to a transaction. An instalment is
 * announced once and a late loan is told of at once and then once a month, because the dedupe key
 * holds the day or the month: a repeat asks for nothing.
 */
@Component
class LoanReminders(
    private val loans: LoanReminderStore,
    private val messages: LoanMessages,
) {
    /** The next [LOAN_REMINDER_BATCH] loans after [after]. */
    @Transactional
    fun remind(
        organisationId: UUID,
        kind: LoanReminderKind,
        today: LocalDate,
        after: UUID?,
    ): LoanReminderBatch {
        val found =
            when (kind) {
                LoanReminderKind.DUE_SOON -> {
                    loans.dueSoon(
                        organisationId,
                        today,
                        today.plusDays(DAYS_BEFORE_DUE),
                        after,
                        LOAN_REMINDER_BATCH,
                    )
                }

                LoanReminderKind.IN_ARREARS -> {
                    loans.late(organisationId, after, LOAN_REMINDER_BATCH)
                }
            }
        val requested =
            found.count {
                when (kind) {
                    LoanReminderKind.DUE_SOON -> messages.dueSoon(organisationId, it)
                    LoanReminderKind.IN_ARREARS -> messages.inArrears(organisationId, it, today)
                }
            }
        return LoanReminderBatch(
            requested,
            found.lastOrNull()?.loanId?.takeIf { found.size == LOAN_REMINDER_BATCH },
        )
    }
}
