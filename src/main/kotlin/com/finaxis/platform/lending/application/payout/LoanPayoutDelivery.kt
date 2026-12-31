package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.deposits.SavingsCredit
import com.finaxis.platform.deposits.SavingsCredits
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanLedgerPosting
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.domain.LoanPayoutChannel
import com.finaxis.platform.lending.domain.LoanReferences
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Money of a loan that a journal already set aside for the member. */
data class MoneyOnItsWay(
    val disbursementId: UUID,
    val loan: LoanAccount,
    val amount: BigDecimal,
    val journalId: UUID,
    val actorId: UUID,
) {
    override fun toString(): String = "MoneyOnItsWay(disbursementId=$disbursementId)"
}

/** Gets the money of a loan to the member: into their savings at once, or by a payout. */
@Component
class LoanPayoutDelivery(
    private val savings: SavingsCredits,
    private val payouts: PayoutDispatcher,
    private val mapping: LoanPayoutMapping,
) {
    /** Requires the accounts of [version] to lead a payout by [channel] to the member. */
    fun requireWay(
        version: LoanProductVersion,
        channel: LoanPayoutChannel,
        today: LocalDate,
    ) = mapping.requireClearing(version, channel, today)

    /** Sends [money] by [channel]. */
    fun send(
        money: MoneyOnItsWay,
        channel: LoanPayoutChannel,
    ): PayoutRoute =
        when (channel) {
            LoanPayoutChannel.SAVINGS -> toSavings(money)
            LoanPayoutChannel.BANK -> payOut(money, channel, PayoutChannel.BANK)
            LoanPayoutChannel.MOBILE_MONEY -> payOut(money, channel, PayoutChannel.MOBILE_MONEY)
            LoanPayoutChannel.CHEQUE -> payOut(money, channel, PayoutChannel.CHEQUE)
        }

    private fun toSavings(money: MoneyOnItsWay): PayoutRoute {
        val loan = money.loan
        val credited =
            savings.credit(
                SavingsCredit(
                    organisationId = loan.organisationId,
                    actorId = money.actorId,
                    memberId = loan.memberId,
                    fromBranchId = loan.branchId,
                    amount = money.amount,
                    currencyCode = loan.currencyCode,
                    sourceJournalId = money.journalId,
                    sourceId = money.disbursementId,
                ),
            ) ?: conflict(
                LoanPayoutErrors.SAVINGS_UNAVAILABLE,
                "The member has no open savings account that takes the money of this loan.",
            )
        return PayoutRoute(LoanPayoutChannel.SAVINGS, credited.depositAccountId, null)
    }

    private fun payOut(
        money: MoneyOnItsWay,
        channel: LoanPayoutChannel,
        by: PayoutChannel,
    ): PayoutRoute {
        val loan = money.loan
        val ticket =
            payouts.dispatch(
                PayoutRequest(
                    organisationId = loan.organisationId,
                    actorId = money.actorId,
                    sourceModule = LoanLedgerPosting.SOURCE_MODULE,
                    sourceReference = LoanReferences.payout(money.disbursementId),
                    memberId = loan.memberId,
                    branchId = loan.branchId,
                    amount = money.amount,
                    currencyCode = loan.currencyCode,
                    channel = by,
                    sourceJournalId = money.journalId,
                ),
            )
        return PayoutRoute(channel, null, ticket.payoutId)
    }
}
