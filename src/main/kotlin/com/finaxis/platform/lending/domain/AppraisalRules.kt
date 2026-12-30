package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** What an appraisal checks (ADR 0069 N5). */
enum class AppraisalCheck(
    /** The rule of a product that asks for it; null for what the law asks of every loan. */
    val rule: AppraisalRuleType?,
) {
    /** At most so many times the member's non-withdrawable deposits. */
    DEPOSIT_MULTIPLE(AppraisalRuleType.DEPOSIT_MULTIPLE),

    /** At least this percent of the income is left after every deduction and instalment. */
    NET_PAY(AppraisalRuleType.NET_PAY),

    /** At least so many months of membership. */
    TENURE(AppraisalRuleType.TENURE),

    /** At least this share capital. */
    SHARES(AppraisalRuleType.SHARES),

    /** At most so many running loans of the product, this one included. */
    EXISTING_LOANS(AppraisalRuleType.EXISTING_LOANS),

    /** All the member's loans are at most this percent of the society's core capital. */
    SINGLE_BORROWER(null),

    /** No loan of the member is in arrears. */
    IN_DEFAULT(null),
    ;

    /** Whether a stage that may override the appraisal may approve against it. */
    val overridable: Boolean get() = rule != null
}

/** Whose rule a limit is. */
enum class LimitSource {
    /** The product's terms. */
    PRODUCT,

    /** The society's by-laws. */
    BYLAW,

    /** The law of the market. */
    LAW,
}

/** One thing to check and its limit; null for a check that has none. */
data class AppraisalLimit(
    val check: AppraisalCheck,
    val limit: BigDecimal?,
    val source: LimitSource,
)

/** What came of one check. */
data class AppraisalFinding(
    val asked: AppraisalLimit,
    val passed: Boolean,
)

/** The loans a member has already. */
data class RunningLoans(
    val outstanding: BigDecimal,
    /** What they pay for them in a month. */
    val monthlyInstalments: BigDecimal,
    /** How many are of the product they ask for. */
    val ofProduct: Int,
    val inDefault: Boolean,
) {
    override fun toString(): String = "RunningLoans([redacted])"
}

/** What an appraisal knows of the applicant and the society. It is kept encrypted. */
data class AppraisalFigures(
    val monthlyIncome: BigDecimal?,
    val monthlyDeductions: BigDecimal,
    /** What they pay others for their loans in a month. */
    val otherInstalments: BigDecimal,
    /** Their non-withdrawable deposits. */
    val deposits: BigDecimal,
    val shareCapital: BigDecimal,
    val membershipMonths: Int,
    val loans: RunningLoans,
    val coreCapital: BigDecimal,
) {
    override fun toString(): String = "AppraisalFigures([redacted])"
}

/** What a loan would add to what the member owes. */
data class AppraisedLoan(
    val principal: BigDecimal,
    /** The most that is due in one calendar month. */
    val monthlyInstalment: BigDecimal,
) {
    override fun toString(): String = "AppraisedLoan([redacted])"
}

/** The result of an appraisal, with the rules it went by. */
data class LoanAppraisal(
    val appraisedOn: LocalDate,
    val policyVersionId: UUID,
    val packVersionId: UUID,
    val findings: List<AppraisalFinding>,
) {
    /** The checks that did not pass. */
    val failed: Set<AppraisalCheck>
        get() = findings.filterNot { it.passed }.map { it.asked.check }.toSet()
}

/** Puts the rules of a product and of the by-laws together. Pure. */
object AppraisalLimits {
    /**
     * One limit for each rule that the product ([rules]) or the by-laws ([bylaws]) have: the
     * stricter one, and the product's own when they are the same.
     */
    fun of(
        rules: List<AppraisalRule>,
        bylaws: Map<AppraisalRuleType, BigDecimal>,
    ): List<AppraisalLimit> {
        val own = rules.associate { it.type to it.limit }
        return AppraisalCheck.entries.mapNotNull { check ->
            val ofProduct = own[check.rule]
            val ofBylaws = bylaws[check.rule]
            when {
                ofBylaws != null && (ofProduct == null || stricter(check, ofBylaws, ofProduct)) -> {
                    AppraisalLimit(check, ofBylaws, LimitSource.BYLAW)
                }

                ofProduct != null -> {
                    AppraisalLimit(check, ofProduct, LimitSource.PRODUCT)
                }

                else -> {
                    null
                }
            }
        }
    }

    /** A multiple is stricter when it is smaller, every other limit of the by-laws when larger. */
    private fun stricter(
        check: AppraisalCheck,
        one: BigDecimal,
        other: BigDecimal,
    ): Boolean = if (check == AppraisalCheck.DEPOSIT_MULTIPLE) one < other else one > other
}

/** Judges a loan by the rules of the product, the by-laws and the law. Pure. */
object AppraisalRules {
    private val HUNDRED = BigDecimal(100)

    /** What comes of each of [limits] for [loan]. */
    fun judge(
        limits: List<AppraisalLimit>,
        figures: AppraisalFigures,
        loan: AppraisedLoan,
    ): List<AppraisalFinding> = limits.map { AppraisalFinding(it, passes(it, figures, loan)) }

    /** What [quote] adds to what the member owes. */
    fun loanOf(quote: LoanQuote): AppraisedLoan =
        AppraisedLoan(
            principal = quote.principal,
            monthlyInstalment =
                quote.lines
                    .groupBy { YearMonth.from(it.period.dueOn) }
                    .values
                    .maxOf { month -> month.sumOf(quote::totalOf) },
        )

    private fun passes(
        asked: AppraisalLimit,
        figures: AppraisalFigures,
        loan: AppraisedLoan,
    ): Boolean {
        val limit = asked.limit ?: BigDecimal.ZERO
        val owed = figures.loans.outstanding + loan.principal
        return when (asked.check) {
            AppraisalCheck.DEPOSIT_MULTIPLE -> {
                owed <= figures.deposits * limit
            }

            AppraisalCheck.NET_PAY -> {
                leavesEnough(limit, figures, loan)
            }

            AppraisalCheck.TENURE -> {
                BigDecimal(figures.membershipMonths) >= limit
            }

            AppraisalCheck.SHARES -> {
                figures.shareCapital >= limit
            }

            AppraisalCheck.EXISTING_LOANS -> {
                BigDecimal(figures.loans.ofProduct + 1) <= limit
            }

            AppraisalCheck.SINGLE_BORROWER -> {
                owed * HUNDRED <= figures.coreCapital * limit
            }

            AppraisalCheck.IN_DEFAULT -> {
                !figures.loans.inDefault
            }
        }
    }

    /** An income that was not stated leaves nothing. */
    private fun leavesEnough(
        percent: BigDecimal,
        figures: AppraisalFigures,
        loan: AppraisedLoan,
    ): Boolean {
        val income = figures.monthlyIncome ?: return false
        val left =
            income - figures.monthlyDeductions - figures.otherInstalments -
                figures.loans.monthlyInstalments - loan.monthlyInstalment
        return left * HUNDRED >= income * percent
    }
}
