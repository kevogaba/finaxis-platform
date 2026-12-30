package com.finaxis.platform.lending.application.product

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.payments.ReceiptsOnly
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicyStore
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.requireStart
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.LoanTermsRules
import org.springframework.stereotype.Component

/**
 * What a version's terms have to satisfy (ADR 0069 N1), checked at proposal and again at approval,
 * since the law, the by-laws, the accounts and the date may all have moved between them.
 */
@Component
class LoanTermsChecks(
    private val tenants: LendingTenantLookup,
    private val legal: LoanTermsLegalChecks,
    private val policies: LoanApprovalPolicyStore,
    private val receiptsOnly: ReceiptsOnly,
    private val mappingSets: AccountMappingSets,
) {
    /**
     * Requires [terms] to be ones [product] can have from their start on, and to follow
     * [predecessor]. With [lock] the business date is held until the transaction ends.
     */
    fun requireAdmissible(
        product: LoanProduct,
        terms: LoanTerms,
        predecessor: LoanProductVersion?,
        lock: Boolean,
    ) {
        requireStart(
            terms.effectiveFrom,
            tenants.requireBusinessDate(product.organisationId, lock),
            predecessor?.terms?.effectiveFrom,
        )
        LoanTermsRules.problemWith(terms, product.currencyCode)?.let {
            invalid(LoanProductErrors.TERMS_INVALID, it.detail, it.field)
        }
        legal.requireLawful(product.organisationId, terms)
        requirePolicy(product, terms)
        if (!receiptsOnly.isOn(product.organisationId)) {
            conflict(
                LoanProductErrors.RECEIPTS_REQUIRED,
                "Loans are repaid through receipts, which the organisation has not switched to.",
            )
        }
        requireAccounts(product, terms)
    }

    private fun requirePolicy(
        product: LoanProduct,
        terms: LoanTerms,
    ) {
        val organisation = product.organisationId
        val inForce =
            policies.find(organisation, terms.approvalPolicyId)?.let {
                policies.inForce(organisation, it.terms.code, terms.effectiveFrom)
            }
        if (inForce == null) {
            invalid(
                LoanProductErrors.POLICY_NOT_IN_FORCE,
                "No approved version of this approval policy applies when the terms start.",
                "approval_policy_id",
            )
        }
    }

    private fun requireAccounts(
        product: LoanProduct,
        terms: LoanTerms,
    ) {
        mappingSets.requireCovers(
            organisationId = product.organisationId,
            mappingSetId = terms.mappingSetId,
            eventCodes = LoanPostingEvent.neededBy(terms).map { it.name }.toSet(),
            productClass = null,
            date = terms.effectiveFrom,
        )
        CONTROLS.forEach { (role, kind) ->
            val proven =
                mappingSets.mapsControl(
                    product.organisationId,
                    terms.mappingSetId,
                    role,
                    kind,
                )
            if (!proven) {
                invalid(
                    LoanProductErrors.CONTROL_ACCOUNT_WRONG,
                    "The mapping set must map ${role.name} to the ${kind.name} control account.",
                    "mapping_set_id",
                )
            }
        }
    }

    private companion object {
        val CONTROLS =
            mapOf(
                AccountRole.PRINCIPAL to ControlSubledgerKind.LOAN_PRINCIPAL,
                AccountRole.INTEREST_RECEIVABLE to
                    ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
            )
    }
}
