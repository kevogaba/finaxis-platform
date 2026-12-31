package com.finaxis.platform.lending.application.message

import com.finaxis.platform.common.messaging.MessageWords
import com.finaxis.platform.common.messaging.MessageWordsQuery
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.principalAndInterest
import com.finaxis.platform.lending.application.accounts.runningSchedule
import com.finaxis.platform.lending.application.applications.LoanApplicationStore
import com.finaxis.platform.lending.domain.LoanRefusalCode
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Component
import java.time.format.DateTimeFormatter

/**
 * Why a loan was refused, in the words of a closed list, so that nothing an approver typed is ever
 * sent (ADR 0069 N4). Kiswahili for a Kiswahili text, English for any other.
 */
@Component
class LoanRefusalWords(
    private val applications: LoanApplicationStore,
) : MessageWords {
    override val eventCode = LoanMessageEvents.REFUSED

    override val placeholders = setOf("reason")

    override fun of(query: MessageWordsQuery): Map<String, String>? =
        query.subjectId
            ?.let { applications.find(query.organisationId, it) }
            ?.review
            ?.refusalCode
            ?.let { mapOf("reason" to inWords(it, query.language)) }

    /** The words of the list. */
    companion object {
        /** [code] as a message in [language] says it. */
        fun inWords(
            code: LoanRefusalCode,
            language: String,
        ): String = (if (language == "sw") KISWAHILI else ENGLISH).getValue(code)

        private val ENGLISH =
            mapOf(
                LoanRefusalCode.INCOME_TOO_LOW to "your income does not cover the instalments",
                LoanRefusalCode.DEPOSITS_TOO_LOW to "your deposits are too low for this loan",
                LoanRefusalCode.SHARES_TOO_LOW to "your share capital is too low",
                LoanRefusalCode.MEMBERSHIP_TOO_SHORT to "you have not been a member long enough",
                LoanRefusalCode.TOO_MUCH_DEBT to "you already owe too much",
                LoanRefusalCode.REPAYMENT_HISTORY to "a loan of yours was or is paid late",
                LoanRefusalCode.SECURITY_INSUFFICIENT to "the security for the loan is not enough",
                LoanRefusalCode.INFORMATION_NOT_PROVEN to
                    "some of what the application says is not proven",
                LoanRefusalCode.PURPOSE_NOT_FINANCED to "we do not lend for this purpose",
                LoanRefusalCode.FUNDS_NOT_AVAILABLE to "we have no funds for this loan now",
                LoanRefusalCode.OTHER to "our office will explain it to you",
            )

        // The wording needs a fluent reader, as the templates' does.
        private val KISWAHILI =
            mapOf(
                LoanRefusalCode.INCOME_TOO_LOW to "kipato chako hakitoshi kulipa marejesho",
                LoanRefusalCode.DEPOSITS_TOO_LOW to "amana zako hazitoshi kwa mkopo huu",
                LoanRefusalCode.SHARES_TOO_LOW to "hisa zako hazitoshi",
                LoanRefusalCode.MEMBERSHIP_TOO_SHORT to "muda wako wa uanachama bado ni mfupi",
                LoanRefusalCode.TOO_MUCH_DEBT to "tayari una madeni makubwa",
                LoanRefusalCode.REPAYMENT_HISTORY to "mkopo wako ulicheleweshwa au umechelewa",
                LoanRefusalCode.SECURITY_INSUFFICIENT to "dhamana ya mkopo haitoshi",
                LoanRefusalCode.INFORMATION_NOT_PROVEN to
                    "baadhi ya taarifa za maombi hazijathibitishwa",
                LoanRefusalCode.PURPOSE_NOT_FINANCED to "hatutoi mikopo kwa kusudi hili",
                LoanRefusalCode.FUNDS_NOT_AVAILABLE to "kwa sasa hatuna fedha za mkopo huu",
                LoanRefusalCode.OTHER to "ofisi yetu itakueleza",
            )
    }
}

/**
 * The day of the instalment a reminder was asked for. Nothing, so that the message is not sent,
 * once that instalment is paid, its day is over or another schedule has replaced it.
 */
@Component
class LoanDueDateWords(
    private val loans: LoanAccountStore,
    private val tenants: LendingTenantLookup,
) : MessageWords {
    override val eventCode = LoanMessageEvents.DUE_SOON

    override val placeholders = setOf("due_date")

    override fun of(query: MessageWordsQuery): Map<String, String>? {
        val today = tenants.currentBusinessDate(query.organisationId) ?: return null
        return query.subjectId
            ?.let { loans.find(query.organisationId, it) }
            ?.takeIf { it.status == LoanStatus.ACTIVE }
            ?.let { announced(it, query.dedupeKey) }
            ?.takeIf { it.dueOn >= today }
            ?.let { mapOf("due_date" to DATE.format(it.dueOn)) }
    }

    private fun announced(
        loan: LoanAccount,
        key: String,
    ): LoanInstalment? {
        val schedule = loans.runningSchedule(loan)
        val line = schedule.firstOrNull { LoanMessages.dueKey(loan.id, it.dueOn) == key }
        val asked =
            schedule
                .filter { line != null && it.dueOn <= line.dueOn }
                .sumOf { it.principalAndInterest }
        return line?.takeIf { asked > loan.position.scheduledPaid }
    }

    private companion object {
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}
