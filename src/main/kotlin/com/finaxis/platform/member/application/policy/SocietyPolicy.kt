package com.finaxis.platform.member.application.policy

import com.finaxis.platform.common.application.ConflictException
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
}

/** An amount of the tenant's functional currency. */
data class SocietyMoney(
    val amount: BigDecimal,
    val currencyCode: String,
)

/** The stable refusal codes of [SocietyPolicy]. */
object SocietyPolicyErrors {
    /** No by-law version is in force on the date (409). */
    const val VERSION_MISSING = "member.bylaw_version_missing"

    /** The version in force states no value for a key that was asked for (409). */
    const val PARAMETER_MISSING = "member.bylaw_parameter_missing"
}

/**
 * One by-law version's values. [policyVersionId] is what a consumer stores to say which by-laws it
 * applied. A value the version does not state refuses with
 * [SocietyPolicyErrors.PARAMETER_MISSING] when it is asked for.
 */
class SocietyPolicySnapshot(
    val policyVersionId: UUID,
    val versionNumber: Int,
    private val entranceFeeValue: SocietyMoney?,
    private val exitNoticeDaysValue: Int?,
    private val dormancyMonthsValue: Int?,
    private val allowedMemberTypesValue: Set<MemberType>?,
) {
    /** The fee a member pays at admission; zero means none. */
    val entranceFee: SocietyMoney
        get() = entranceFeeValue ?: missing("entrance_fee")

    /** The days a voluntary exit waits. */
    val exitNoticeDays: Int
        get() = exitNoticeDaysValue ?: missing("exit_notice_days")

    /** The months without activity after which a member becomes dormant. */
    val dormancyMonths: Int
        get() = dormancyMonthsValue ?: missing("dormancy_months")

    /** The kinds of member the society admits. */
    val allowedMemberTypes: Set<MemberType>
        get() = allowedMemberTypesValue ?: missing("allowed_member_types")

    private fun missing(key: String): Nothing =
        throw ConflictException(
            code = SocietyPolicyErrors.PARAMETER_MISSING,
            safeDetail = "The by-laws in force state no $key.",
        )
}
