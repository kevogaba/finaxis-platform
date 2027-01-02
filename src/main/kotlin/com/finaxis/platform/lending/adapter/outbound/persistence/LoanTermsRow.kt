package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.lending.GuaranteeReleaseRule
import com.finaxis.platform.lending.domain.AcceptanceMethod
import com.finaxis.platform.lending.domain.AppraisalTerms
import com.finaxis.platform.lending.domain.DayCount
import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.InterestTerms
import com.finaxis.platform.lending.domain.LateInterest
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanComponent
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.OfferTerms
import com.finaxis.platform.lending.domain.PrepaymentMode
import com.finaxis.platform.lending.domain.ProductStage
import com.finaxis.platform.lending.domain.RepaymentFrequency
import com.finaxis.platform.lending.domain.RepaymentTerms
import org.jooq.Field

/** The terms of a product as the columns of `loan_product_version`, both ways. */
internal object LoanTermsRow {
    /** The columns that hold [terms]; its charges are rows of their own. */
    fun of(terms: LoanTerms): Map<Field<*>, Any?> =
        with(LOAN_PRODUCT_VERSION) {
            mapOf(
                EFFECTIVE_FROM to terms.effectiveFrom,
                AMOUNT_MIN to terms.amountMin,
                AMOUNT_MAX to terms.amountMax,
                INTEREST_METHOD to terms.interest.method.name,
                ANNUAL_RATE to terms.interest.annualRate,
                LATE_INTEREST to terms.interest.late.name,
                DAY_COUNT to terms.interest.dayCount.name,
                FREQUENCY to terms.repayment.frequency.name,
                INSTALMENTS_MIN to terms.repayment.instalmentsMin.toShort(),
                INSTALMENTS_MAX to terms.repayment.instalmentsMax.toShort(),
                PRINCIPAL_GRACE to terms.repayment.principalGrace.toShort(),
                INTEREST_GRACE to terms.repayment.interestGrace.toShort(),
                DUE_DAY to
                    terms.repayment.dueDay
                        ?.toShort(),
                FIRST_INSTALMENT_DAYS to terms.repayment.firstInstalmentDays.toShort(),
                ROUNDING_STEP to terms.repayment.roundingStep,
                ALLOCATION_ORDER to names(terms.repayment.allocationOrder),
                PREPAYMENT_MODE to terms.repayment.prepaymentMode.name,
                ROUTE to names(terms.appraisal.route),
                APPRAISAL_RULES to LoanTermsJson.encodeRules(terms.appraisal.rules),
                NEW_MEMBER_MONTHS to
                    terms.appraisal.newMemberMonths
                        ?.toShort(),
                SECURITY to LoanTermsJson.encodeSecurity(terms.security),
                PENALTY_RULE to terms.penalty?.let(LoanTermsJson::encodePenalty),
                ACCEPTANCE_METHODS to names(terms.offer.acceptanceMethods),
                OFFER_DAYS to terms.offer.days.toShort(),
                TOP_UP_ALLOWED to terms.topUpAllowed,
                TRANCHES_ALLOWED to terms.tranchesAllowed,
                AUTHORITY_APPROVAL_REFERENCE to terms.authorityApprovalReference,
                MAPPING_SET_ID to terms.mappingSetId,
                APPROVAL_POLICY_ID to terms.approvalPolicyId,
                GUARANTEE_RELEASE_RULE to terms.guaranteeReleaseRule.name,
            )
        }

    /** The terms of [row] with its [charges]. */
    fun toTerms(
        row: LoanProductVersionRecord,
        charges: List<LoanCharge>,
    ) = LoanTerms(
        effectiveFrom = checkNotNull(row.effectiveFrom),
        amountMin = checkNotNull(row.amountMin),
        amountMax = checkNotNull(row.amountMax),
        interest =
            InterestTerms(
                method = InterestMethod.valueOf(checkNotNull(row.interestMethod)),
                annualRate = checkNotNull(row.annualRate),
                late = LateInterest.valueOf(checkNotNull(row.lateInterest)),
                dayCount = DayCount.valueOf(checkNotNull(row.dayCount)),
            ),
        repayment = repaymentOf(row),
        appraisal =
            AppraisalTerms(
                rules = LoanTermsJson.decodeRules(checkNotNull(row.appraisalRules)),
                route = values(row.route, ProductStage::valueOf),
                newMemberMonths = row.newMemberMonths?.toInt(),
            ),
        security = LoanTermsJson.decodeSecurity(checkNotNull(row.security)),
        charges = charges,
        penalty = row.penaltyRule?.let(LoanTermsJson::decodePenalty),
        offer =
            OfferTerms(
                acceptanceMethods = values(row.acceptanceMethods, AcceptanceMethod::valueOf),
                days = checkNotNull(row.offerDays).toInt(),
            ),
        topUpAllowed = checkNotNull(row.topUpAllowed),
        tranchesAllowed = checkNotNull(row.tranchesAllowed),
        authorityApprovalReference = row.authorityApprovalReference,
        mappingSetId = checkNotNull(row.mappingSetId),
        approvalPolicyId = checkNotNull(row.approvalPolicyId),
        guaranteeReleaseRule =
            GuaranteeReleaseRule.valueOf(checkNotNull(row.guaranteeReleaseRule)),
    )

    private fun repaymentOf(row: LoanProductVersionRecord) =
        RepaymentTerms(
            frequency = RepaymentFrequency.valueOf(checkNotNull(row.frequency)),
            instalmentsMin = checkNotNull(row.instalmentsMin).toInt(),
            instalmentsMax = checkNotNull(row.instalmentsMax).toInt(),
            principalGrace = checkNotNull(row.principalGrace).toInt(),
            interestGrace = checkNotNull(row.interestGrace).toInt(),
            dueDay = row.dueDay?.toInt(),
            firstInstalmentDays = checkNotNull(row.firstInstalmentDays).toInt(),
            roundingStep = checkNotNull(row.roundingStep),
            allocationOrder = values(row.allocationOrder, LoanComponent::valueOf),
            prepaymentMode = PrepaymentMode.valueOf(checkNotNull(row.prepaymentMode)),
        )

    private fun names(values: List<Enum<*>>): Array<String> = values.map { it.name }.toTypedArray()

    private fun <T> values(
        stored: Array<String?>?,
        valueOf: (String) -> T,
    ): List<T> = checkNotNull(stored).map { valueOf(checkNotNull(it)) }
}
