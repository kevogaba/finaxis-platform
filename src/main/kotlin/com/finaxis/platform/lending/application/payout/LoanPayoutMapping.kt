package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.domain.LoanPayoutChannel
import com.finaxis.platform.lending.domain.LoanPostingEvent
import org.springframework.stereotype.Component
import java.time.LocalDate

/** Whether the postings of a payout go where payouts are taken from. */
@Component
class LoanPayoutMapping(
    private val mappingSets: AccountMappingSets,
) {
    /** Requires a payout under [version] by [channel] to credit the payouts clearing account. */
    fun requireClearing(
        version: LoanProductVersion,
        channel: LoanPayoutChannel,
        today: LocalDate,
    ) {
        // What goes into savings is checked by deposits, against the very account it came from.
        if (channel == LoanPayoutChannel.SAVINGS) return
        val clears =
            mappingSets.postsOnly(
                version.organisationId,
                ProductPosting(
                    eventCode = LoanPostingEvent.LOAN_PAID_OUT.name,
                    productClass = null,
                    mappingSetId = version.terms.mappingSetId,
                    side = PostingSide.CREDIT,
                ),
                today,
                GlAccountDesignation.PAYOUTS_CLEARING,
            )
        if (!clears) {
            conflict(
                LoanPayoutErrors.MAPPING_INVALID,
                "The product's accounts do not send a payout to the payouts clearing account.",
            )
        }
    }
}
