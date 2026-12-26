package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.invalid
import com.finaxis.platform.shares.application.product.ShareProductErrors
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.domain.DividendBasis
import com.finaxis.platform.shares.domain.DividendEligibility
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What the by-laws, the law and the register ask of a dividend (ADR 0064 S6, S21). */
@Component
class DividendRules(
    private val bylaws: SocietyPolicy,
    private val regulations: RegulatoryPolicy,
    private val products: ShareProductStore,
    private val allocations: DividendAllocationStore,
    private val tenants: ShareTenantLookup,
) {
    /**
     * How the by-laws in force on the business date share out the dividend of the year that ended
     * on [yearEnd]. The pack has to allow their basis, and every balance it needs has to be in the
     * system.
     */
    fun termsFor(
        organisationId: UUID,
        yearEnd: LocalDate,
    ): DividendTerms {
        val today =
            tenants.currentBusinessDate(organisationId)
                ?: conflict(
                    ShareProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        val inForce = bylaws.forTenant(organisationId, today)
        val basis = DividendBasis.valueOf(inForce.dividendBasis)
        val allowed = regulations.forTenant(organisationId, today).shares.dividendAllowedBases()
        if (basis.name !in allowed) {
            conflict(
                DividendErrors.BASIS_NOT_ALLOWED,
                "The regulatory pack does not allow the dividend basis the by-laws name.",
            )
        }
        if (allocations.openedAfter(organisationId, basis.balanceDates(yearEnd).first())) {
            conflict(
                DividendErrors.YEAR_INCOMPLETE,
                "Shares were brought over after a day this dividend basis needs a balance of.",
            )
        }
        return DividendTerms(
            basis,
            DividendEligibility.valueOf(inForce.dividendEligibility),
            inForce.policyVersionId,
        )
    }

    /** Requires one percentage from 0 to 100, of at most 4 decimals, for each known product. */
    fun requireRates(
        organisationId: UUID,
        rates: List<DividendRate>,
    ) {
        val distinct = rates.map { it.shareProductId }.toSet()
        if (rates.size !in 1..MAX_RATES || distinct.size != rates.size || !rates.all(::fits)) {
            invalid(
                DividendErrors.RATES_INVALID,
                "State 1 to $MAX_RATES rates, one for each product, from 0 to 100 percent " +
                    "with at most $RATE_SCALE decimals.",
            )
        }
        if (distinct.any { products.find(organisationId, it) == null }) {
            invalid(DividendErrors.PRODUCT_UNKNOWN, "A rate names an unknown share product.")
        }
    }

    private fun fits(rate: DividendRate): Boolean =
        rate.ratePercent in BigDecimal.ZERO..MAX_PERCENT &&
            rate.ratePercent.stripTrailingZeros().scale() <= RATE_SCALE

    private companion object {
        const val MAX_RATES = 50
        const val RATE_SCALE = 4
        val MAX_PERCENT = BigDecimal(100)
    }
}
