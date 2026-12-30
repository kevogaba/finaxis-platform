package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * Whether money for a deposit account is taken out of the account receipts put it in (#589, ADR
 * 0067 M16), and money out of one goes where payouts take it from (#595). A tenant whose rule names
 * another account would count the money twice.
 */
@Component
class DepositClearing(
    private val mappingSets: AccountMappingSets,
) {
    /** Whether a credit under [version] on [date] debits the receipts clearing account only. */
    fun takesFromReceipts(
        version: DepositProductVersion,
        date: LocalDate,
    ): Boolean =
        mappingSets.postsOnly(
            version.organisationId,
            ProductPosting(
                eventCode = FamilyPolicy.of(version.family).creditEvent.name,
                productClass = version.type.name,
                mappingSetId = version.terms.mappingSetId,
                side = PostingSide.DEBIT,
            ),
            date,
            GlAccountDesignation.RECEIPTS_CLEARING,
        )

    /** Whether [event] under [version] on [date] credits the payouts clearing account only. */
    fun givesToPayouts(
        version: DepositProductVersion,
        event: DepositPostingEvent,
        date: LocalDate,
    ): Boolean = creditsOnly(version, event, date, GlAccountDesignation.PAYOUTS_CLEARING)

    /** Whether [event] under [version] on [date] credits the receipts clearing account only. */
    fun givesToReceipts(
        version: DepositProductVersion,
        event: DepositPostingEvent,
        date: LocalDate,
    ): Boolean = creditsOnly(version, event, date, GlAccountDesignation.RECEIPTS_CLEARING)

    private fun creditsOnly(
        version: DepositProductVersion,
        event: DepositPostingEvent,
        date: LocalDate,
        account: GlAccountDesignation,
    ): Boolean =
        mappingSets.postsOnly(
            version.organisationId,
            ProductPosting(
                eventCode = event.name,
                productClass = version.type.name,
                mappingSetId = version.terms.mappingSetId,
                side = PostingSide.CREDIT,
            ),
            date,
            account,
        )
}
