package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.application.product.ShareProductVersionStore
import com.finaxis.platform.shares.application.product.ShareTerms
import com.finaxis.platform.shares.domain.SharePostingEvent
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** A share product and the terms it is under. */
data class ProductInForce(
    val product: ShareProduct,
    val terms: ShareTerms,
)

/**
 * Whether a payment for shares takes its money out of the account receipts put it in (#583, ADR
 * 0067 M16). A tenant whose rule still debits a bank account would count the money twice.
 */
@Component
class ShareClearing(
    private val products: ShareProductStore,
    private val versions: ShareProductVersionStore,
    private val mappingSets: AccountMappingSets,
) {
    /** The products of [organisationId] whose terms are in force on [date], by code. */
    fun productsOn(
        organisationId: UUID,
        date: LocalDate,
    ): List<ProductInForce> {
        val known =
            generateSequence(0) { it + 1 }
                .map { products.list(organisationId, it, PAGE_SIZE).items }
                .takeWhile { it.isNotEmpty() }
                .flatten()
                .toList()
        val terms = versions.inForce(organisationId, known.map { it.id }.toSet(), date)
        return known.mapNotNull { product ->
            terms[product.id]?.let { ProductInForce(product, it.terms) }
        }
    }

    /** Whether paying for [productId] on [date] debits the receipts clearing account only. */
    fun takesFromReceipts(
        organisationId: UUID,
        productId: UUID,
        date: LocalDate,
    ): Boolean {
        val product = products.find(organisationId, productId) ?: return false
        val terms =
            versions.inForce(organisationId, setOf(productId), date)[productId]?.terms
                ?: return false
        return takesFromReceipts(ProductInForce(product, terms), date)
    }

    /** Whether paying for the product of [sold] on [date] does. */
    fun takesFromReceipts(
        sold: ProductInForce,
        date: LocalDate,
    ): Boolean =
        mappingSets.postsOnly(
            sold.product.organisationId,
            ProductPosting(
                eventCode = SharePostingEvent.SHARE_CONTRIBUTION.name,
                productClass = sold.product.shareClass.name,
                mappingSetId = sold.terms.mappingSetId,
                side = PostingSide.DEBIT,
            ),
            date,
            GlAccountDesignation.RECEIPTS_CLEARING,
        )

    private companion object {
        const val PAGE_SIZE = 100
    }
}
