package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.payments.NOMINEE_CHANNELS
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.common.payments.PayoutTicket
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.domain.PaymentAmounts
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Takes on what the products owe their members (#572, ADR 0067 M1, M7). It joins the product's
 * posting transaction, so the payout and the money behind it exist together or not at all. What it
 * checks with `check` is a product's own mistake, never a person's.
 */
@Service
class PayoutDispatching(
    private val sources: PayoutSources,
    private val tenants: PaymentTenantLookup,
    private val standings: MemberStandings,
    private val accounts: MemberPayoutAccountStore,
    private val payouts: PayoutStore,
) : PayoutDispatcher {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun dispatch(request: PayoutRequest): PayoutTicket {
        val organisation = request.organisationId
        payouts.findBySource(organisation, request.sourceModule, request.sourceReference)?.let {
            if (!it.isFor(request)) {
                conflict(
                    PaymentErrors.PAYOUT_SOURCE_CONFLICT,
                    "This reference was used for another payout.",
                )
            }
            return it.ticket()
        }
        sources.requireKnown(request.sourceModule)
        check(request.currencyCode == tenants.functionalCurrency(organisation)) {
            "A payout is in the functional currency."
        }
        check(
            request.amount.signum() > 0 &&
                PaymentAmounts.fits(request.amount, request.currencyCode),
        ) { "The amount of a payout is not one that can be paid." }
        // An applicant who was refused is paid back what they had paid (M6), so anyone on the
        // register will do.
        checkNotNull(standings.of(organisation, request.memberId)) {
            "A payout is for a member of this tenant."
        }
        return payouts.insert(request, channelOf(request)).ticket()
    }

    private fun channelOf(request: PayoutRequest): PayoutChannel {
        val asked = request.channel
        if (request.nomineeId != null) {
            check(asked == null || asked in NOMINEE_CHANNELS) {
                "A nominee is paid in cash or by cheque."
            }
            return asked ?: PayoutChannel.CASH
        }
        return asked
            ?: accounts.preferredChannel(request.organisationId, request.memberId)
            ?: PayoutChannel.CASH
    }

    /** Its channel is left out, because staff may have chosen another since. */
    private fun Payout.isFor(request: PayoutRequest): Boolean =
        memberId == request.memberId &&
            nominee?.relatedPartyId == request.nomineeId &&
            branchId == request.branchId &&
            amount.compareTo(request.amount) == 0 &&
            currencyCode == request.currencyCode &&
            source.journalId == request.sourceJournalId

    private fun Payout.ticket() = PayoutTicket(id, number, channel)
}
