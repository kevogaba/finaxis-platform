package com.finaxis.platform.shares.application.product

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.ShareTermsPolicy
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.SharePostingEvent
import com.finaxis.platform.shares.domain.ShareRefundRule
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.Currency
import java.util.UUID

/**
 * What a version's terms must satisfy (ADR 0064 S3, S4, S10, S11), checked at proposal and again
 * at approval, since the pack, the by-laws and the business date may all have moved between them.
 */
@Component
class ShareTermsPolicyChecks(
    private val regulations: RegulatoryPolicy,
    private val bylaws: SocietyPolicy,
    private val mappingSets: AccountMappingSets,
    private val tenants: ShareTenantLookup,
) {
    /**
     * Requires [from] from the business date to one year after it, so that a mistyped year cannot
     * block later versions for long. The date is locked `FOR SHARE` until the transaction ends
     * when [lock] is set.
     */
    fun requireStartInWindow(
        organisationId: UUID,
        from: LocalDate,
        lock: Boolean,
    ) {
        val today =
            if (lock) {
                tenants.lockCurrentBusinessDate(organisationId)
            } else {
                tenants.currentBusinessDate(organisationId)
            }
        val date =
            today ?: throw ConflictException(
                code = ShareProductErrors.BUSINESS_DATE_MISSING,
                safeDetail = "The organisation has no business date.",
            )
        if (from.isBefore(date)) {
            refuse(
                ShareProductErrors.EFFECTIVE_FROM_PAST,
                "The terms must start on or after the business date.",
            )
        }
        if (from.isAfter(date.plusYears(1))) {
            refuse(
                ShareProductErrors.EFFECTIVE_FROM_TOO_FAR,
                "The terms must start within one year of the business date.",
            )
        }
    }

    /**
     * Requires [terms] of [product] to follow [predecessor], the approved version, and to be
     * inside the pack's bounds and the by-laws' minimum on their start date, with an account for
     * every role their events post through.
     */
    fun requireAdmissible(
        product: ShareProduct,
        terms: ShareTerms,
        predecessor: ShareProductVersion?,
    ) {
        requireStorable(terms, product.currencyCode)
        if (predecessor != null && !terms.effectiveFrom.isAfter(predecessor.terms.effectiveFrom)) {
            refuse(
                ShareProductErrors.STARTS_BEFORE_PREDECESSOR,
                "The terms must start after the version they follow.",
            )
        }
        requirePackBounds(product, terms, predecessor)
        requireBylawMinimum(product, terms)
        mappingSets.requireCovers(
            organisationId = product.organisationId,
            mappingSetId = terms.mappingSetId,
            eventCodes =
                SharePostingEvent
                    .neededBy(terms.transferable, terms.refundRule)
                    .map { it.name }
                    .toSet(),
            productClass = product.shareClass.name,
            date = terms.effectiveFrom,
        )
    }

    /** The pack is read only for a term it bounds, so a key it lacks refuses nothing else. */
    private fun requirePackBounds(
        product: ShareProduct,
        terms: ShareTerms,
        predecessor: ShareProductVersion?,
    ) {
        val pack: ShareTermsPolicy by lazy {
            regulations.forTenant(product.organisationId, terms.effectiveFrom).shares
        }
        if (terms.refundRule == ShareRefundRule.AT_EXIT && !pack.shareRefundAllowed()) {
            refuse(
                ShareProductErrors.REFUND_NOT_ALLOWED,
                "The regulatory pack does not allow shares to be refunded.",
            )
        }
        val compulsory = product.shareClass == ShareClass.COMPULSORY
        if (terms.seizableOnDefault && compulsory && !pack.compulsorySharesSeizable()) {
            refuse(
                ShareProductErrors.SEIZURE_NOT_ALLOWED,
                "The regulatory pack does not allow compulsory shares to be seized.",
            )
        }
        val unreferencedIncrease =
            predecessor != null &&
                raises(predecessor.terms, terms) &&
                terms.regulatorApprovalReference == null
        if (unreferencedIncrease && pack.shareTermsIncreaseRequiresApproval()) {
            refuse(
                ShareProductErrors.APPROVAL_REFERENCE_REQUIRED,
                "A higher par value or minimum needs the regulator's approval reference.",
            )
        }
    }

    private fun raises(
        before: ShareTerms,
        after: ShareTerms,
    ): Boolean = after.parValue > before.parValue || after.minimumPaid > before.minimumPaid

    private fun requireBylawMinimum(
        product: ShareProduct,
        terms: ShareTerms,
    ) {
        if (product.shareClass != ShareClass.COMPULSORY) return
        val minimum =
            bylaws.forTenant(product.organisationId, terms.effectiveFrom).minimumShareCapital
        if (terms.minimumPaid < minimum.amount) {
            refuse(
                ShareProductErrors.MINIMUM_BELOW_BYLAWS,
                "The minimum is below the share capital the by-laws require.",
            )
        }
    }

    private fun requireStorable(
        terms: ShareTerms,
        currencyCode: String,
    ) {
        val scale = Currency.getInstance(currencyCode).defaultFractionDigits
        val amountsFit = listOf(terms.parValue, terms.minimumPaid).all { fits(it, scale) }
        val reference = terms.regulatorApprovalReference
        val referenceFits =
            reference == null ||
                (
                    reference.isNotBlank() &&
                        reference.codePointCount(0, reference.length) <= MAX_REFERENCE_LENGTH
                )
        if (!amountsFit || terms.parValue.signum() == 0 || !referenceFits) {
            refuse(
                ShareProductErrors.TERMS_INVALID,
                "The par value is positive, the minimum is not negative, both fit the currency, " +
                    "and an approval reference is 1 to 200 characters.",
            )
        }
    }

    private fun fits(
        amount: BigDecimal,
        scale: Int,
    ): Boolean {
        val plain = amount.stripTrailingZeros()
        return plain.signum() >= 0 &&
            plain.scale() <= scale &&
            plain.precision() - plain.scale() <= MAX_INTEGER_DIGITS
    }

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)

    private companion object {
        const val MAX_INTEGER_DIGITS = 17
        const val MAX_REFERENCE_LENGTH = 200
    }
}
