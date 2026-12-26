package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.AppropriatedDividend
import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.product.ShareProductErrors
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.application.product.ShareProductVersionStore
import com.finaxis.platform.shares.domain.SharePostingEvent
import org.springframework.stereotype.Component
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
) {
    /** The set of [productId] for a dividend out of [source], [taxed] or not. */
    fun setFor(
        source: AppropriatedDividend,
        organisationId: UUID,
        productId: UUID,
        taxed: Boolean,
    ): UUID {
        val today =
            tenants.currentBusinessDate(organisationId)
                ?: conflict(
                    ShareProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        val product = checkNotNull(products.find(organisationId, productId))
        val terms =
            versions.inForce(organisationId, setOf(productId), today)[productId]?.terms
                ?: conflict(
                    DividendErrors.PRODUCT_NOT_IN_FORCE,
                    "A share product that earns the dividend has no approved terms in force.",
                )
        mappingSets.requireCovers(
            organisationId,
            terms.mappingSetId,
            SharePostingEvent.ofDividend(taxed).map { it.name }.toSet(),
            product.shareClass.name,
            today,
        )
        val reserve =
            mappingSets.accountOf(
                organisationId,
                terms.mappingSetId,
                AccountRole.DIVIDEND_RESERVE,
            )
        if (reserve != source.glAccountId) {
            conflict(
                DividendErrors.RESERVE_NOT_MAPPED,
                "A share product's mapping set names another dividend reserve than the one the " +
                    "appropriation filled.",
            )
        }
        return terms.mappingSetId
    }
}
