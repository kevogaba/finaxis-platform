package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.AppropriatedDividend
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.invalid
import com.finaxis.platform.shares.application.product.ShareProductErrors
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * What a dividend must meet before it is posted (#562, ADR 0064 S6): judged when it is submitted
 * and again when it is approved, both under the locks of the appropriation and the declaration.
 */
@Component
class DividendGates(
    private val bylaws: SocietyPolicy,
    private val regulations: RegulatoryPolicy,
    private val rules: DividendRules,
    private val declarations: DividendDeclarationStore,
    private val mapping: DividendMapping,
    private val tenants: ShareTenantLookup,
) {
    /**
     * Requires every gate of [declaration], paid out of [source], with the regulator's
     * [approvalReference]; returns what the approval fixes for the posting.
     */
    fun require(
        declaration: DividendDeclaration,
        source: AppropriatedDividend,
        approvalReference: String?,
    ): DividendApprovalTerms {
        val organisationId = declaration.organisationId
        val today =
            tenants.currentBusinessDate(organisationId)
                ?: conflict(
                    ShareProductErrors.BUSINESS_DATE_MISSING,
                    "The organisation has no business date.",
                )
        requireFigures(declaration, source)
        if (declaration.decision.capitalEvidenceDocumentId == null) {
            conflict(
                DividendErrors.EVIDENCE_MISSING,
                "Attach the statement of the society's capital first.",
            )
        }
        val pack = regulations.forTenant(organisationId, today)
        requireReference(approvalReference, pack.shares.dividendRequiresRegulatorApproval())
        val tax = pack.shares.dividendWithholdingTaxPercent()
        declarations
            .rates(organisationId, setOf(declaration.id))
            .getValue(declaration.id)
            .filter { it.ratePercent.signum() > 0 }
            .forEach {
                mapping.setFor(source, organisationId, it.shareProductId, tax.signum() > 0)
            }
        return DividendApprovalTerms(
            taxPercent = tax,
            packVersionId = pack.packVersionId,
            deductsShareArrears =
                bylaws.forTenant(organisationId, today).dividendDeductsShareArrears,
        )
    }

    /** The figures are done, follow the by-laws of today and fit what was appropriated. */
    private fun requireFigures(
        declaration: DividendDeclaration,
        source: AppropriatedDividend,
    ) {
        val total = declaration.totalDeclared ?: BigDecimal.ZERO
        if (declaration.computationRun < declaration.requestedRun || total.signum() == 0) {
            conflict(
                DividendErrors.NOT_COMPUTED,
                "The dividend is still being worked out, or no account earns any.",
            )
        }
        val terms = rules.termsFor(declaration.organisationId, source.yearEndDate)
        val worked = declaration.terms
        if (terms.basis != worked.basis || terms.eligibility != worked.eligibility) {
            conflict(
                DividendErrors.TERMS_CHANGED,
                "The by-laws share a dividend out differently now; compute it again.",
            )
        }
        if (total > source.amount) {
            conflict(
                DividendErrors.EXCEEDS_APPROPRIATION,
                "The dividend comes to more than the appropriation set aside for it.",
            )
        }
    }

    private fun requireReference(
        reference: String?,
        required: Boolean,
    ) {
        if (reference == null) {
            if (required) {
                invalid(
                    DividendErrors.REGULATOR_APPROVAL_REQUIRED,
                    "The regulator has to approve this dividend; name its approval.",
                )
            }
            return
        }
        if (reference.isBlank() || reference.length > MAX_REFERENCE_LENGTH) {
            invalid(
                DividendErrors.REGULATOR_REFERENCE_INVALID,
                "The regulator's reference has 1 to $MAX_REFERENCE_LENGTH characters.",
            )
        }
    }

    private companion object {
        const val MAX_REFERENCE_LENGTH = 200
    }
}
