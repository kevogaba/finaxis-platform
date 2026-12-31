package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.product.LoanProductStores
import com.finaxis.platform.lending.domain.LoanPostingEvent
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Whether a repayment takes its money out of the account receipts put it in (ADR 0067 M16). A
 * tenant whose rule still debits another account would count the money twice.
 */
@Component
class LoanClearing(
    private val products: LoanProductStores,
    private val loans: LoanAccountStore,
    private val mappingSets: AccountMappingSets,
) {
    /** Whether a repayment under the product version [versionId] does on [date]. */
    fun takesFromReceipts(
        organisationId: UUID,
        versionId: UUID,
        date: LocalDate,
    ): Boolean {
        val version = checkNotNull(products.versions.find(organisationId, versionId))
        return mappingSets.postsOnly(
            organisationId,
            ProductPosting(
                eventCode = LoanPostingEvent.LOAN_REPAID.name,
                productClass = null,
                mappingSetId = version.terms.mappingSetId,
                side = PostingSide.DEBIT,
            ),
            date,
            GlAccountDesignation.RECEIPTS_CLEARING,
        )
    }

    /** Whether all repayments do on [date]: of products on offer and of loans that still run. */
    fun takesAllFromReceipts(
        organisationId: UUID,
        date: LocalDate,
    ): Boolean {
        val offered =
            generateSequence(0) { it + 1 }
                .map { products.products.list(organisationId, date, it, PAGE_SIZE).items }
                .takeWhile { it.isNotEmpty() }
                .flatten()
                .mapNotNull { it.versionInForceId }
        return (offered + loans.runningVersions(organisationId))
            .distinct()
            .all { takesFromReceipts(organisationId, it, date) }
    }

    private companion object {
        const val PAGE_SIZE = 100
    }
}
