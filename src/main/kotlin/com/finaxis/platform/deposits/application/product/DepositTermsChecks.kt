package com.finaxis.platform.deposits.application.product

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.common.payments.ReceiptsOnly
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * What a version's terms must satisfy (ADR 0068 N1 to N3), checked at proposal and again at
 * approval, since the pack, the accounts and the business date may all have moved between them.
 */
@Component
class DepositTermsChecks(
    private val regulations: RegulatoryPolicy,
    private val receiptsOnly: ReceiptsOnly,
    private val mappingSets: AccountMappingSets,
    private val tenants: DepositTenantLookup,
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
            today ?: conflict(
                DepositProductErrors.BUSINESS_DATE_MISSING,
                "The organisation has no business date.",
            )
        if (from.isBefore(date)) {
            invalid(
                DepositProductErrors.EFFECTIVE_FROM_PAST,
                "The terms must start on or after the business date.",
            )
        }
        if (from.isAfter(date.plusYears(1))) {
            invalid(
                DepositProductErrors.EFFECTIVE_FROM_TOO_FAR,
                "The terms must start within one year of the business date.",
            )
        }
    }

    /**
     * Requires [terms] of [product] to be what its family and type allow, to follow
     * [predecessor], the approved version, and to be admitted by the pack on their start date;
     * the tenant to take its money through receipts; and the mapping set to post the balances to
     * the family's own control account, and to the other family's where money moves there, and to
     * have an account for every role of the events.
     */
    fun requireAdmissible(
        product: DepositProduct,
        terms: DepositTerms,
        predecessor: DepositProductVersion?,
    ) {
        val policy = FamilyPolicy.of(product.family)
        policy.problemWith(product.type, terms, product.currencyCode)?.let {
            invalid(DepositProductErrors.TERMS_INVALID, it)
        }
        if (predecessor != null && !terms.effectiveFrom.isAfter(predecessor.terms.effectiveFrom)) {
            invalid(
                DepositProductErrors.STARTS_BEFORE_PREDECESSOR,
                "The terms must start after the version they follow.",
            )
        }
        val allowed =
            regulations
                .forTenant(product.organisationId, terms.effectiveFrom)
                .deposits
                .depositProductTypesAllowed()
        if (product.type.name !in allowed) {
            invalid(
                DepositProductErrors.TYPE_NOT_ALLOWED,
                "The regulatory pack does not allow products of this type.",
            )
        }
        if (!receiptsOnly.isOn(product.organisationId)) {
            conflict(
                DepositProductErrors.RECEIPTS_REQUIRED,
                "Deposits are taken through receipts, which the organisation has not switched to.",
            )
        }
        requireAccounts(product, terms, policy)
    }

    private fun requireAccounts(
        product: DepositProduct,
        terms: DepositTerms,
        policy: FamilyPolicy,
    ) {
        val events = policy.events(product.type, terms)
        mappingSets.requireCovers(
            organisationId = product.organisationId,
            mappingSetId = terms.mappingSetId,
            eventCodes = events.map { it.name }.toSet(),
            productClass = product.type.name,
            date = terms.effectiveFrom,
        )
        val roles = events.flatMap { it.debits + it.credits }.toSet() + policy.controlRole
        FamilyPolicy.all.filter { it.controlRole in roles }.forEach {
            val controlled =
                mappingSets.mapsControl(
                    product.organisationId,
                    terms.mappingSetId,
                    it.controlRole,
                    it.controlKind,
                )
            if (!controlled) {
                invalid(
                    DepositProductErrors.CONTROL_ACCOUNT_WRONG,
                    "The mapping set must map ${it.controlRole.name} to the " +
                        "${it.controlKind.name} control account.",
                )
            }
        }
    }
}
