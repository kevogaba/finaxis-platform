package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.AppropriatedDividend
import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.shares.DividendPayment
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.buildup.ShareBuildupStore
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.product.ShareProductErrors
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.application.product.ShareProductVersionStore
import com.finaxis.platform.shares.domain.SharePostingEvent
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Which mapping set a dividend posts a product through (ADR 0064 S6): that of its terms in force,
 * as long as it covers the dividend's events and draws on the very reserve the appropriation
 * filled. It is asked by the gates and again for each batch, since terms may change in between.
 */
@Component
class DividendMapping(
    private val products: ShareProductStore,
    private val versions: ShareProductVersionStore,
    private val mappingSets: AccountMappingSets,
    private val tenants: ShareTenantLookup,
    private val buildup: ShareBuildupStore,
) {
    /** The set of [productId] for a dividend out of [source], [taxed] or not. */
    fun setFor(
        source: AppropriatedDividend,
        organisationId: UUID,
        productId: UUID,
        taxed: Boolean,
    ): UUID {
        val today = today(organisationId)
        val set = covering(organisationId, productId, SharePostingEvent.ofDividend(taxed), today)
        val reserve =
            mappingSets.accountOf(
                organisationId,
                set,
                AccountRole.DIVIDEND_RESERVE,
            )
        if (reserve != source.glAccountId) {
            conflict(
                DividendErrors.RESERVE_NOT_MAPPED,
                "A share product's mapping set names another dividend reserve than the one the " +
                    "appropriation filled.",
            )
        }
        return set
    }

    /**
     * The product whose shares [purchase] buys, once a dividend may become shares of it today and
     * its mapping set draws on the very account the dividend was credited to. Another one would
     * leave the society owing what it has paid.
     */
    fun productToBuy(
        organisationId: UUID,
        purchase: DividendPurchase,
    ): UUID {
        val today = today(organisationId)
        val product =
            purchase.shareProductId
                ?: buildup.compulsoryMinimum(organisationId, today)?.shareProductId
                ?: notInForce()
        val set =
            covering(
                organisationId,
                product,
                setOf(SharePostingEvent.DIVIDEND_REINVESTMENT),
                today,
            )
        val payable = AccountRole.MEMBER_PAYABLE
        val credited =
            mappingSets.accountPosted(organisationId, purchase.journalEntryId, payable)
        if (credited == null ||
            mappingSets.accountOf(organisationId, set, payable) != credited
        ) {
            conflict(
                DividendErrors.PAYABLE_NOT_MAPPED,
                "A share product's mapping set names another account for what members are owed " +
                    "than the one the dividend was credited to.",
            )
        }
        return product
    }

    /**
     * The set through which [payment] leaves in money, or null when the terms' rule does not take
     * it from the very account the dividend was credited to, or does not leave it where payouts
     * are paid from. Money sent then could never be accounted for, so it stays payable.
     */
    fun setToPay(payment: DividendPayment): UUID? {
        val organisation = payment.organisationId
        val product = products.find(organisation, payment.shareProductId) ?: return null
        val today = today(organisation)
        val set =
            versions
                .inForce(organisation, setOf(product.id), today)[product.id]
                ?.terms
                ?.mappingSetId ?: return null
        val payable = AccountRole.MEMBER_PAYABLE
        val credited =
            mappingSets.accountPosted(organisation, payment.dividendJournalId, payable)
        val arrives =
            mappingSets.postsOnly(
                organisation,
                ProductPosting(
                    eventCode = SharePostingEvent.DIVIDEND_PAYOUT.name,
                    productClass = product.shareClass.name,
                    mappingSetId = set,
                    side = PostingSide.CREDIT,
                ),
                today,
                GlAccountDesignation.PAYOUTS_CLEARING,
            )
        return set.takeIf {
            arrives &&
                credited != null &&
                mappingSets.accountOf(organisation, set, payable) == credited
        }
    }

    private fun today(organisationId: UUID): LocalDate =
        tenants.currentBusinessDate(organisationId)
            ?: conflict(
                ShareProductErrors.BUSINESS_DATE_MISSING,
                "The organisation has no business date.",
            )

    /** The set of the terms of [productId] in force on [today], which covers [events]. */
    private fun covering(
        organisationId: UUID,
        productId: UUID,
        events: Set<SharePostingEvent>,
        today: LocalDate,
    ): UUID {
        val product = checkNotNull(products.find(organisationId, productId))
        val terms =
            versions.inForce(organisationId, setOf(productId), today)[productId]?.terms
                ?: notInForce()
        mappingSets.requireCovers(
            organisationId,
            terms.mappingSetId,
            events.map { it.name }.toSet(),
            product.shareClass.name,
            today,
        )
        return terms.mappingSetId
    }

    private fun notInForce(): Nothing =
        conflict(
            DividendErrors.PRODUCT_NOT_IN_FORCE,
            "A share product of the dividend has no approved terms in force.",
        )
}
