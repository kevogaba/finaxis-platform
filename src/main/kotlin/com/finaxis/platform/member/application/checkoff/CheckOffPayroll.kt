package com.finaxis.platform.member.application.checkoff

import java.time.LocalDate
import java.util.UUID

/** An employer as a deduction schedule names it. */
data class CheckOffEmployer(
    val id: UUID,
    val code: String,
    /** The society's code in the employer's payroll system, when it has one. */
    val checkOffCode: String?,
    /** Whether the employer is in use. */
    val active: Boolean,
)

/** Whether a member can be on a deduction schedule. */
enum class CheckOffStanding {
    /** Employed on the date asked for, and a member. */
    EMPLOYED,

    /** The employment ended since the date asked for. */
    LEFT_EMPLOYER,

    /** Left the society since then, or recorded as dead. */
    NOT_ACTIVE,
}

/** A member who works for an employer, or did until lately. Its text form shows no person. */
data class CheckOffEmployee(
    val memberId: UUID,
    val name: String,
    /** The number the employer knows them by; null when the society has none. */
    val payrollNumber: String?,
    val standing: CheckOffStanding,
) {
    override fun toString(): String = "CheckOffEmployee(memberId=$memberId, standing=$standing)"
}

/** Whom to answer: the staff of [employerId] on [on], and who left it or the society since then. */
data class CheckOffPayrollQuery(
    val organisationId: UUID,
    val employerId: UUID,
    val on: LocalDate,
    val leftSince: LocalDate,
)

/**
 * The staff of an employer with the payroll numbers and names a deduction schedule is made of
 * (#575, ADR 0067 M15). It opens personal data, so only `payments` may use it
 * (`MemberBoundaryRuleTests`), and it asks no permission: the consumer's own route does.
 */
interface CheckOffPayroll {
    /** One employer of the tenant that was approved, or null. */
    fun employer(
        organisationId: UUID,
        employerId: UUID,
    ): CheckOffEmployer?

    /**
     * Up to [limit] (1 to [MAX_CHECK_OFF_PAGE]) members with ids above [after], in ascending
     * order, each once. A person who was never admitted is not answered.
     */
    fun employees(
        query: CheckOffPayrollQuery,
        after: UUID?,
        limit: Int,
    ): List<CheckOffEmployee>
}
