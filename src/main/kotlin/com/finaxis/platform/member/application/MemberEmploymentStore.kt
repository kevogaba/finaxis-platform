package com.finaxis.platform.member.application

import java.time.LocalDate
import java.util.UUID

/** An employment as a caller states it. The payroll number is personal data and never printed. */
data class MemberEmploymentInput(
    val employerId: UUID,
    val payrollNumber: String?,
    val fromDate: LocalDate,
    val toDate: LocalDate?,
) {
    override fun toString(): String = "MemberEmploymentInput(employerId=$employerId, [redacted])"
}

/**
 * A current employment, opened, with its employer's approved code and name. The payroll number is
 * never printed.
 */
data class MemberEmployment(
    val id: UUID,
    val employerId: UUID,
    val employerCode: String,
    val employerName: String,
    val payrollNumber: String?,
    val fromDate: LocalDate,
    val toDate: LocalDate?,
) {
    override fun toString(): String = "MemberEmployment(id=$id, [redacted])"
}

/** A normalised employment and the blind index of its payroll number, to be written. */
class NewMemberEmployment(
    val employerId: UUID,
    val payrollNumber: String?,
    val payrollIndex: ByteArray?,
    val fromDate: LocalDate,
    val toDate: LocalDate?,
) {
    override fun toString(): String = "NewMemberEmployment(employerId=$employerId, [redacted])"
}

/** Who employs a member, and when. */
data class EmploymentPeriod(
    val employerId: UUID,
    val fromDate: LocalDate,
    val toDate: LocalDate?,
) {
    /**
     * Whether [other] restates this period (same employer and start) without lengthening it, which
     * an employer that takes no new employment still allows.
     */
    fun amendedBy(other: EmploymentPeriod): Boolean =
        employerId == other.employerId &&
            fromDate == other.fromDate &&
            (toDate == null || (other.toDate != null && other.toDate <= toDate))
}

/** A current employment as it is compared, without opening its payroll number. */
class StoredEmployment(
    val id: UUID,
    val employerId: UUID,
    val payrollIndex: ByteArray?,
    val fromDate: LocalDate,
    val toDate: LocalDate?,
) {
    /** Whether [other] states the same employer, period and payroll number. */
    fun states(other: NewMemberEmployment): Boolean =
        employerId == other.employerId &&
            fromDate == other.fromDate &&
            toDate == other.toDate &&
            payrollIndex.contentEquals(other.payrollIndex)

    /** As [EmploymentPeriod.amendedBy]. */
    fun amendedBy(other: NewMemberEmployment): Boolean =
        EmploymentPeriod(employerId, fromDate, toDate)
            .amendedBy(EmploymentPeriod(other.employerId, other.fromDate, other.toDate))

    override fun toString(): String = "StoredEmployment(id=$id, employerId=$employerId)"
}

/**
 * The persistence port of `member_employment`. Every statement is restricted to one tenant;
 * "current" means not ended (removed or replaced).
 */
interface MemberEmploymentStore {
    /** The member's current employments with their payroll numbers, by start then id. */
    fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberEmployment>

    /** The member's current employments as indexes; nothing is decrypted. */
    fun currentIndexes(
        organisationId: UUID,
        memberId: UUID,
    ): List<StoredEmployment>

    /** Ends the current rows [ids]; they are kept. */
    fun end(
        organisationId: UUID,
        ids: List<UUID>,
        actorId: UUID,
    )

    /**
     * Inserts an employment and returns its row id. One that is already [ended], as a member who
     * had left when imported has, holds no period and no payroll number against others.
     */
    fun insert(
        organisationId: UUID,
        memberId: UUID,
        employment: NewMemberEmployment,
        actorId: UUID,
        ended: Boolean = false,
    ): UUID
}
