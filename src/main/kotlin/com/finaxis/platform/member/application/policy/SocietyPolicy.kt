package com.finaxis.platform.member.application.policy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.member.MemberType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A tenant's by-laws as they stood on a date (ADR 0062 D6). It asks no permission: it is for a
 * module's own rules, and a route that shows by-laws uses the gated reads instead.
 */
interface SocietyPolicy {
    /**
     * The by-law version of [organisationId] whose window holds [date]. Where a value is looser
     * than the legal limit on [date], the limit is returned in its place (ADR 0062 P13).
     *
     * @throws ConflictException `member.bylaw_version_missing` when none does
     */
    fun forTenant(
        organisationId: UUID,
        date: LocalDate,
    ): SocietyPolicySnapshot

    /**
     * The by-law version [policyVersionId] of [organisationId], in force or since superseded: what
     * a record that stored the id was decided under. The values are the ones the society adopted,
     * with no legal limit applied, since a version alone names no date: an act reads the notice or
     * dormancy it applies from [forTenant].
     *
     * @throws ConflictException `member.bylaw_version_missing` when the tenant has no such version
     */
    fun version(
        organisationId: UUID,
        policyVersionId: UUID,
    ): SocietyPolicySnapshot

    /**
     * The least a member pays into their non-withdrawable deposits each month, as each version
     * that applied on some day up to [until] stated it, the earliest first: what was asked in a
     * month is what applied then. It is empty when no by-laws were in force yet.
     */
    fun minimumMonthlyDeposits(
        organisationId: UUID,
        until: LocalDate,
    ): List<DatedSocietyMoney>
}

/** An amount of the tenant's functional currency. */
data class SocietyMoney(
    val amount: BigDecimal,
    val currencyCode: String,
)

/** A withdrawal of savings of more than [above] is announced [days] days before it. */
data class WithdrawalNoticeRule(
    val above: SocietyMoney,
    val days: Int,
)

/** What the by-laws ask of whoever borrows (ADR 0069 N5); null for what they leave open. */
data class SocietyLoanRules(
    /** The most a member may owe, as a multiple of their non-withdrawable deposits. */
    val depositMultiple: BigDecimal? = null,
    /** The percent of the income that has to be left after every deduction and instalment. */
    val minimumNetPayPercent: BigDecimal? = null,
    /** The months of membership before a loan. */
    val minimumMembershipMonths: Int? = null,
    /** The share capital a member needs before a loan. */
    val minimumShareCapital: SocietyMoney? = null,
)

/** What the by-laws state from [from] on, until the next entry; null [money] when nothing. */
data class DatedSocietyMoney(
    val from: LocalDate,
    val money: SocietyMoney?,
)

/** The stable refusal codes of [SocietyPolicy]. */
object SocietyPolicyErrors {
    /** No by-law version is in force on the date (409). */
    const val VERSION_MISSING = "member.bylaw_version_missing"

    /** The version in force states no value for a key that was asked for (409). */
    const val PARAMETER_MISSING = "member.bylaw_parameter_missing"
}

/** The values one by-law version states; null for a key it does not state. */
data class SocietyPolicyValues(
    val entranceFee: SocietyMoney?,
    val exitNoticeDays: Int?,
    val dormancyMonths: Int?,
    val allowedMemberTypes: Set<MemberType>?,
    val minimumShareCapital: SocietyMoney?,
    val dividendBasis: String? = null,
    val dividendEligibility: String? = null,
    val shareBuildupMonths: Int? = null,
    val dividendDeductsShareArrears: Boolean = false,
    val dividendDefaultPayoutRoute: String? = null,
    val paymentAllocationPriority: List<ObligationType>? = null,
    val excessMoneyRoute: String? = null,
    val chequeBounceFee: SocietyMoney? = null,
    val depositInterestSource: String? = null,
    val depositInterestBasis: String? = null,
    val depositInterestDefaultRoute: String? = null,
    val withdrawalNoticeAbove: SocietyMoney? = null,
    val withdrawalNoticeDays: Int? = null,
    val loanRules: SocietyLoanRules = SocietyLoanRules(),
)

/**
 * One by-law version's values. [policyVersionId] is what a consumer stores to say which by-laws it
 * applied. A value the version does not state refuses with
 * [SocietyPolicyErrors.PARAMETER_MISSING] when it is asked for.
 */
class SocietyPolicySnapshot(
    val policyVersionId: UUID,
    val versionNumber: Int,
    private val values: SocietyPolicyValues,
) {
    /** The fee a member pays at admission; zero means none. */
    val entranceFee: SocietyMoney
        get() = values.entranceFee ?: missing("entrance_fee")

    /** The days a voluntary exit waits. */
    val exitNoticeDays: Int
        get() = values.exitNoticeDays ?: missing("exit_notice_days")

    /** The months without activity after which a member becomes dormant. */
    val dormancyMonths: Int
        get() = values.dormancyMonths ?: missing("dormancy_months")

    /** The kinds of member the society admits. */
    val allowedMemberTypes: Set<MemberType>
        get() = values.allowedMemberTypes ?: missing("allowed_member_types")

    /** The share capital every member holds at least; zero means none. */
    val minimumShareCapital: SocietyMoney
        get() = values.minimumShareCapital ?: missing("minimum_share_capital")

    /** What a dividend is worked out on: `YEAR_END_BALANCE` or `WEIGHTED_AVERAGE`. */
    val dividendBasis: String
        get() = values.dividendBasis ?: missing("dividend_basis")

    /** Who earns a dividend: `HOLDER_AT_YEAR_END` or `HELD_DURING_YEAR`. */
    val dividendEligibility: String
        get() = values.dividendEligibility ?: missing("dividend_eligibility")

    /** The months from their first payment in which a member pays the minimum in full. */
    val shareBuildupMonths: Int
        get() = values.shareBuildupMonths ?: missing("share_buildup_months")

    /** Whether a dividend first pays the shares a member is behind with; false when not stated. */
    val dividendDeductsShareArrears: Boolean
        get() = values.dividendDeductsShareArrears

    /**
     * Where a dividend goes unless the member chose: `SAVINGS`, `CASH`, `REINVEST` or `PAYABLE`,
     * which is also what it is when not stated.
     */
    val dividendDefaultPayoutRoute: String
        get() = values.dividendDefaultPayoutRoute ?: "PAYABLE"

    /**
     * What a member's money pays first, each type once; fees, loans, shares and deposits, in that
     * order, when not stated.
     */
    val paymentAllocationPriority: List<ObligationType>
        get() = values.paymentAllocationPriority ?: ObligationType.entries

    /**
     * Where money goes that nothing was due for: `SAVINGS`, or `PAYABLE`, which is also what it is
     * when not stated.
     */
    val excessMoneyRoute: String
        get() = values.excessMoneyRoute ?: "PAYABLE"

    /** What a member owes when their cheque bounces; null, or zero, for nothing. */
    val chequeBounceFee: SocietyMoney?
        get() = values.chequeBounceFee

    /**
     * What the yearly interest on member deposits is charged to: `SURPLUS`, or `EXPENSE`, which is
     * also what it is when not stated.
     */
    val depositInterestSource: String
        get() = values.depositInterestSource ?: "EXPENSE"

    /** The balance that interest is worked out on: `YEAR_END_BALANCE` or `WEIGHTED_AVERAGE`. */
    val depositInterestBasis: String
        get() = values.depositInterestBasis ?: missing("deposit_interest_basis")

    /**
     * Where that interest goes unless the member chose: `SAVINGS`, `CASH`, `PAYABLE`, or
     * `DEPOSITS`, which is also what it is when not stated.
     */
    val depositInterestDefaultRoute: String
        get() = values.depositInterestDefaultRoute ?: "DEPOSITS"

    /** The notice a large withdrawal of savings needs, or null when none ever does. */
    val withdrawalNotice: WithdrawalNoticeRule?
        get() {
            val above = values.withdrawalNoticeAbove ?: return null
            return values.withdrawalNoticeDays?.let { WithdrawalNoticeRule(above, it) }
        }

    /** What a member needs before a loan. A product may ask for more, never for less. */
    val loanRules: SocietyLoanRules
        get() = values.loanRules

    private fun missing(key: String): Nothing =
        throw ConflictException(
            code = SocietyPolicyErrors.PARAMETER_MISSING,
            safeDetail = "The by-laws in force state no $key.",
        )
}
