package com.finaxis.platform.lending.domain

import com.finaxis.platform.lending.GuaranteeReleaseRule
import com.finaxis.platform.lending.SecurityKind
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private const val WEEK = 7
private const val FORTNIGHT = 14
private const val QUARTER = 3
private val HUNDRED = BigDecimal(100)
private val LONGEST_TENURE = BigDecimal(120)
private val MOST_LOANS = BigDecimal(20)

/** How interest is worked out (ADR 0069 N6). */
enum class InterestMethod(
    /** Whether the principal and the interest of every instalment add up to the same. */
    val equalInstalments: Boolean,
) {
    /** On the original principal for the whole term. */
    FLAT(true),

    /** On what is still owed, in equal instalments. */
    REDUCING_ANNUITY(true),

    /** On what is still owed, with equal parts of the principal. */
    REDUCING_EQUAL_PRINCIPAL(false),

    /** Interest with each instalment and the principal with the last. */
    BULLET(false),
}

/** What a member who pays late owes in interest (ADR 0069 N7, O4). */
enum class LateInterest {
    /** Interest on what is really outstanding. */
    ACTUAL_BALANCE,

    /** The schedule's interest and no more. */
    AS_SCHEDULED,
}

/** How the days of a period become a part of a year. */
enum class DayCount {
    /** The real days, of a year of 365. */
    ACTUAL_365,

    /** The real days, of a year of 360. */
    ACTUAL_360,

    /** The real days, of the year's real length. */
    ACTUAL_ACTUAL,

    /** Months of 30 days, of a year of 360. */
    THIRTY_360,
}

/** How often an instalment is due. */
enum class RepaymentFrequency(
    /** The months between two instalments; null when they are counted in days. */
    val months: Int?,
    /** The days between two instalments; null when they are counted in months. */
    val days: Int?,
) {
    /** Every seven days. */
    WEEKLY(null, WEEK),

    /** Every fourteen days. */
    FORTNIGHTLY(null, FORTNIGHT),

    /** Every month. */
    MONTHLY(1, null),

    /** Every three months. */
    QUARTERLY(QUARTER, null),
    ;

    /** Whether [instalments] of it take at most [limit] months. */
    fun fitsWithin(
        instalments: Int,
        limit: Long,
    ): Boolean =
        if (months != null) {
            instalments.toLong() * months <= limit
        } else {
            instalments.toLong() * checkNotNull(days) * MONTHS_IN_YEAR <= limit * DAYS_IN_YEAR
        }

    private companion object {
        const val MONTHS_IN_YEAR = 12
        const val DAYS_IN_YEAR = 365
    }
}

/** A rule an applicant has to satisfy (ADR 0069 N5), and how its limit is counted. */
enum class AppraisalRuleType(
    /** The largest limit; null for an amount of money. */
    val largest: BigDecimal?,
    /** Whether the limit is a whole number. */
    val whole: Boolean,
) {
    /** At most so many times their non-withdrawable deposits. */
    DEPOSIT_MULTIPLE(HUNDRED, false),

    /** At least this percent of the income is left after every deduction and instalment. */
    NET_PAY(HUNDRED, false),

    /** At least so many months of membership. */
    TENURE(LONGEST_TENURE, true),

    /** At least this share capital. */
    SHARES(null, false),

    /** At most so many running loans of the product, this one included. */
    EXISTING_LOANS(MOST_LOANS, true),
}

/** One rule of a product and its limit. */
data class AppraisalRule(
    val type: AppraisalRuleType,
    val limit: BigDecimal,
)

/** How much of the principal, in percent, one [kind] of security covers. */
data class SecurityRequirement(
    val kind: SecurityKind,
    val coverPercent: BigDecimal,
)

/** What a repayment pays; a product says in which order. */
enum class LoanComponent {
    /** Penalties for paying late. */
    PENALTY,

    /** Charges. */
    FEE,

    /** Interest. */
    INTEREST,

    /** The principal. */
    PRINCIPAL,
}

/** Whether something is an amount or a percent. */
enum class ChargeBasis {
    /** An amount of the currency. */
    FLAT,

    /** A percent. */
    PERCENT,
}

/** What a penalty in percent is a part of. */
enum class PenaltyBase {
    /** What is overdue of the instalment. */
    INSTALMENT,

    /** What is overdue of its principal. */
    PRINCIPAL,
}

/** What an instalment that is late costs (ADR 0069 N8). */
data class PenaltyRule(
    val basis: ChargeBasis,
    val value: BigDecimal,
    /** Set exactly for a percent. */
    val base: PenaltyBase?,
    /** How many days late an instalment may be without a penalty. */
    val graceDays: Int,
    /** Whether it is charged again each month while the instalment is late. */
    val monthly: Boolean,
    /** The most one instalment ever costs; null for no limit. */
    val maximum: BigDecimal?,
)

/** When a charge is taken (ADR 0069 N8). */
enum class ChargeTiming(
    /** Whether the loan itself pays it, at the payout. */
    val fromLoan: Boolean,
) {
    /** Held back from what the member gets. */
    DEDUCTED(true),

    /** Added to the principal. */
    CAPITALISED(true),

    /** Due with each instalment. */
    PERIODIC(false),

    /** Due when the loan is cleared before its last due date. */
    AT_PAYOFF(false),
}

/** Whose money a charge is. */
enum class ChargeRole {
    /** The society's income. */
    FEES,

    /** Owed to an insurer. */
    INSURANCE_PAYABLE,
}

/** One charge of a product; a percent is of the amount asked for, or cleared early. */
data class LoanCharge(
    val code: String,
    val name: String,
    val basis: ChargeBasis,
    val value: BigDecimal,
    /** The least a percent comes to. */
    val minimum: BigDecimal?,
    /** The most a percent comes to. */
    val maximum: BigDecimal?,
    val timing: ChargeTiming,
    val role: ChargeRole,
)

/** What a payment above the next instalment changes. */
enum class PrepaymentMode {
    /** Fewer instalments. */
    REDUCE_TERM,

    /** Lower instalments. */
    REDUCE_INSTALMENT,
}

/** How a member may accept an offer. Members who accept by themselves come with epic #911. */
enum class AcceptanceMethod {
    /** They sign the agreement, which staff upload. */
    SIGNED_AGREEMENT,
}

/** What the product itself asks of an application, before its policy's stages. */
enum class ProductStage {
    /** An officer checks the rules. */
    APPRAISAL,

    /** The employer confirms the pay. */
    EMPLOYER_CONFIRMATION,

    /** Guarantors or property are confirmed. */
    SECURITY_CONFIRMATION,
}

/** The interest of a product. */
data class InterestTerms(
    val method: InterestMethod,
    /** In percent a year. */
    val annualRate: BigDecimal,
    val late: LateInterest,
    val dayCount: DayCount,
)

/** When and how a loan is paid back. */
data class RepaymentTerms(
    val frequency: RepaymentFrequency,
    val instalmentsMin: Int,
    val instalmentsMax: Int,
    /** The first instalments that pay no principal. */
    val principalGrace: Int,
    /** The first instalments that pay nothing. */
    val interestGrace: Int,
    /** The day of the month instalments are due; null for the day of the payout. */
    val dueDay: Int?,
    /** The least days from the payout to the first instalment. */
    val firstInstalmentDays: Int,
    /** What the equal instalment, or the equal part of the principal, is a multiple of. */
    val roundingStep: BigDecimal,
    val allocationOrder: List<LoanComponent>,
    val prepaymentMode: PrepaymentMode,
)

/** The rules and stages an application goes through before the policy's. */
data class AppraisalTerms(
    val rules: List<AppraisalRule>,
    val route: List<ProductStage>,
    /** Until so many months of membership an applicant counts as new; null for never. */
    val newMemberMonths: Int?,
)

/** How an offer is accepted, and for how long it stands. */
data class OfferTerms(
    val acceptanceMethods: List<AcceptanceMethod>,
    val days: Int,
)

/**
 * Everything a version of a product says (ADR 0069 N1). It is proposed whole and never edited, and
 * a loan keeps its version for life.
 */
data class LoanTerms(
    val effectiveFrom: LocalDate,
    val amountMin: BigDecimal,
    val amountMax: BigDecimal,
    val interest: InterestTerms,
    val repayment: RepaymentTerms,
    val appraisal: AppraisalTerms,
    val security: List<SecurityRequirement>,
    val charges: List<LoanCharge>,
    val penalty: PenaltyRule?,
    val offer: OfferTerms,
    val topUpAllowed: Boolean,
    val tranchesAllowed: Boolean,
    /** The Authority's approval of the product, where the law asks for one. */
    val authorityApprovalReference: String?,
    val mappingSetId: UUID,
    /** Any version of the policy meant: an application takes the one in force (N1). */
    val approvalPolicyId: UUID,
    /** How what its guarantors stand for falls while it is repaid (ADR 0070 N3). */
    val guaranteeReleaseRule: GuaranteeReleaseRule = GuaranteeReleaseRule.PRO_RATA,
) {
    /**
     * These terms for a loan that already runs and gets another schedule under which it owes at
     * most [principal]: any number of instalments up to the most, no charge but those paid with
     * the instalments, no grace again and no security to confirm.
     */
    fun forNewSchedule(principal: BigDecimal): LoanTerms =
        copy(
            amountMin = amountMin.min(principal),
            amountMax = amountMax.max(principal),
            repayment =
                repayment.copy(instalmentsMin = 1, principalGrace = 0, interestGrace = 0),
            appraisal =
                appraisal.copy(route = appraisal.route - ProductStage.SECURITY_CONFIRMATION),
            charges = charges.filter { it.timing == ChargeTiming.PERIODIC },
        )

    /** These terms at [annualRate], the rate a loan keeps whatever its product says. */
    fun at(annualRate: BigDecimal): LoanTerms =
        copy(interest = interest.copy(annualRate = annualRate))
}
