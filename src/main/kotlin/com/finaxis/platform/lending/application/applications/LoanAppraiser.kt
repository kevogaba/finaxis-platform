package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.deposits.DepositPositions
import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanEarningsStore
import com.finaxis.platform.lending.application.capital.CoreCapitalStore
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.domain.AppraisalCheck
import com.finaxis.platform.lending.domain.AppraisalFigures
import com.finaxis.platform.lending.domain.AppraisalLimit
import com.finaxis.platform.lending.domain.AppraisalLimits
import com.finaxis.platform.lending.domain.AppraisalRuleType
import com.finaxis.platform.lending.domain.AppraisalRules
import com.finaxis.platform.lending.domain.LimitSource
import com.finaxis.platform.lending.domain.LoanAppraisal
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanQuote
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.member.application.policy.SocietyLoanRules
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.LendingPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.shares.MemberShareCapital
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** An application's product version and the loan it would be on a day. */
data class QuotedApplication(
    val version: LoanProductVersion,
    val quote: LoanQuote,
)

/** Works out the loan an application would be, under the terms it was handed in under. */
@Component
class LoanApplicationQuotes(
    private val versions: LoanProductVersionStore,
    private val checks: LoanSubmissionChecks,
    private val earnings: LoanEarningsStore,
    private val loans: LoanAccountStore,
) {
    /**
     * The loan of [amount], as if it were paid out [today]; refuses one the product has not. For
     * a running loan that gets another schedule, it goes by what of the terms applies to one, and
     * a percent stays one of what the loan was first asked for.
     */
    fun of(
        application: LoanApplication,
        amount: BigDecimal,
        today: LocalDate,
    ): QuotedApplication {
        val version =
            checkNotNull(versions.find(application.organisationId, application.productVersionId))
        val request = application.request.copy(amount = amount)
        val change = application.change?.takeIf { it.kind.reschedules }
        if (change == null) {
            return QuotedApplication(version, checks.requireQuote(version, request, today))
        }
        val loan = checkNotNull(loans.find(application.organisationId, change.loanId))
        val terms = version.terms.forNewSchedule(amount).at(loan.terms.annualRate)
        val kept = version.copy(terms = terms)
        val first =
            earnings
                .requested(application.organisationId, setOf(change.loanId))
                .getValue(change.loanId)
        return QuotedApplication(kept, checks.requireQuote(kept, request, today, first))
    }
}

/** Collects what an appraisal knows of the applicant and the society (ADR 0069 N5). */
@Component
class AppraisalFigureSource(
    private val applications: LoanApplicationStore,
    private val deposits: DepositPositions,
    private val shares: MemberShareCapital,
    private val members: AdmittedMembers,
    private val capital: CoreCapitalStore,
    private val loans: LoanAccountStore,
) {
    /** The figures of [today]; refuses while no approved core capital figure applies. */
    fun of(
        application: LoanApplication,
        today: LocalDate,
    ): AppraisalFigures {
        val organisationId = application.organisationId
        val memberId = application.memberId
        val finances = applications.finances(application)
        return AppraisalFigures(
            monthlyIncome = finances.monthlyIncome,
            monthlyDeductions = finances.monthlyDeductions ?: BigDecimal.ZERO,
            otherInstalments = finances.otherLoans.orEmpty().sumOf { it.monthlyInstalment },
            deposits = deposits.of(organisationId, memberId).bosa.sumOf { it.balance },
            shareCapital = shares.of(organisationId, memberId, application.currencyCode),
            membershipMonths = membershipMonths(application, today),
            loans =
                loans.running(
                    organisationId,
                    memberId,
                    application.productVersionId,
                    today,
                    except = application.change,
                ),
            coreCapital =
                capital.latest(organisationId, today)?.terms?.amount ?: conflict(
                    LoanApplicationErrors.CORE_CAPITAL_MISSING,
                    "No approved figure of the society's core capital applies yet.",
                ),
        )
    }

    private fun membershipMonths(
        application: LoanApplication,
        today: LocalDate,
    ): Int =
        members
            .find(application.organisationId, setOf(application.memberId))
            .singleOrNull()
            ?.let { ChronoUnit.MONTHS.between(it.admittedOn, today).toInt() }
            ?: 0
}

/** The limits of an appraisal and the versions they come from. */
data class AppraisalBasis(
    val limits: List<AppraisalLimit>,
    val policyVersionId: UUID,
    val packVersionId: UUID,
)

/**
 * The limits an application is held to: those of its product, those of the by-laws where they are
 * stricter or the product has none, and those of the law.
 */
@Component
class AppraisalLimitSource(
    private val society: SocietyPolicy,
    private val regulatory: RegulatoryPolicy,
) {
    /** The limits for a loan under [terms] on [today]. */
    fun of(
        organisationId: UUID,
        terms: LoanTerms,
        today: LocalDate,
    ): AppraisalBasis {
        val bylaws = society.forTenant(organisationId, today)
        val pack = regulatory.forTenant(organisationId, today)
        return AppraisalBasis(
            limits =
                AppraisalLimits.of(
                    terms.appraisal.rules,
                    byBylaw(bylaws.loanRules),
                ) + byLaw(terms, pack.lending),
            policyVersionId = bylaws.policyVersionId,
            packVersionId = pack.packVersionId,
        )
    }

    private fun byBylaw(rules: SocietyLoanRules): Map<AppraisalRuleType, BigDecimal> =
        listOfNotNull(
            rules.depositMultiple?.let { AppraisalRuleType.DEPOSIT_MULTIPLE to it },
            rules.minimumNetPayPercent?.let { AppraisalRuleType.NET_PAY to it },
            rules.minimumMembershipMonths?.let {
                AppraisalRuleType.TENURE to it.toBigDecimal()
            },
            rules.minimumShareCapital?.let { AppraisalRuleType.SHARES to it.amount },
        ).toMap()

    private fun byLaw(
        terms: LoanTerms,
        law: LendingPolicy,
    ): List<AppraisalLimit> =
        listOfNotNull(
            AppraisalLimit(
                AppraisalCheck.SINGLE_BORROWER,
                if (coversAll(terms)) {
                    law.singleBorrowerSecuredPercent()
                } else {
                    law.singleBorrowerOtherPercent()
                },
                LimitSource.LAW,
            ),
            AppraisalLimit(AppraisalCheck.IN_DEFAULT, null, LimitSource.LAW)
                .takeIf { law.loanRefusedWhileInDefault() },
        )

    /** Whether the product asks deposits to cover the whole loan. */
    private fun coversAll(terms: LoanTerms): Boolean =
        terms.security.any { it.kind == SecurityKind.DEPOSITS && it.coverPercent >= WHOLE }

    private companion object {
        val WHOLE: BigDecimal = BigDecimal(100)
    }
}

/** What an appraisal came to, the figures it went by and the flags that follow from it. */
data class AppraisalResult(
    val appraisal: LoanAppraisal,
    val figures: AppraisalFigures,
    val flags: Set<LoanFlag>,
) {
    override fun toString(): String = "AppraisalResult(failed=${appraisal.failed})"
}

/** The figures [application] was appraised by; refuses once an erasure has removed them. */
internal fun LoanReviewStore.requireFigures(application: LoanApplication): AppraisalFigures =
    figures(application) ?: conflict(
        LoanApplicationErrors.FIGURES_ERASED,
        "The applicant's personal data was erased, and what the appraisal went by with it.",
    )

/** Appraises an application (ADR 0069 N5). It checks no permission and writes nothing. */
@Component
class LoanAppraiser(
    private val figures: AppraisalFigureSource,
    private val limits: AppraisalLimitSource,
    private val reviews: LoanReviewStore,
) {
    /** Appraises [application] by the figures and the rules of [today]. */
    fun appraise(
        application: LoanApplication,
        quoted: QuotedApplication,
        today: LocalDate,
    ): AppraisalResult {
        val basis = limits.of(application.organisationId, quoted.version.terms, today)
        val known = figures.of(application, today)
        return result(
            application,
            quoted,
            known,
            LoanAppraisal(
                appraisedOn = today,
                policyVersionId = basis.policyVersionId,
                packVersionId = basis.packVersionId,
                findings =
                    AppraisalRules.judge(
                        basis.limits,
                        known,
                        AppraisalRules.loanOf(quoted.quote),
                    ),
            ),
        )
    }

    /**
     * Judges another amount by the limits and the figures of the appraisal that is stored; null
     * while there is none.
     */
    fun again(
        application: LoanApplication,
        quoted: QuotedApplication,
    ): AppraisalResult? {
        val stored = application.review.appraisal ?: return null
        val known = reviews.requireFigures(application)
        return result(
            application,
            quoted,
            known,
            stored.copy(
                findings =
                    AppraisalRules.judge(
                        stored.findings.map { it.asked },
                        known,
                        AppraisalRules.loanOf(quoted.quote),
                    ),
            ),
        )
    }

    private fun result(
        application: LoanApplication,
        quoted: QuotedApplication,
        known: AppraisalFigures,
        appraisal: LoanAppraisal,
    ): AppraisalResult {
        val newMonths = quoted.version.terms.appraisal.newMemberMonths
        val found =
            setOfNotNull(
                LoanFlag.OVER_MULTIPLE.takeIf {
                    AppraisalCheck.DEPOSIT_MULTIPLE in appraisal.failed
                },
                LoanFlag.NEW_MEMBER.takeIf {
                    newMonths != null && known.membershipMonths < newMonths
                },
            )
        return AppraisalResult(appraisal, known, application.flags - FOUND + found)
    }

    private companion object {
        /** The flags an appraisal sets or takes away. */
        val FOUND = setOf(LoanFlag.OVER_MULTIPLE, LoanFlag.NEW_MEMBER)
    }
}
