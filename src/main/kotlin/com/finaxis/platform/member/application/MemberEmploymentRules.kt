package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.datakeys.TenantBlindIndex
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.employer.EmployerStore
import com.finaxis.platform.member.domain.EmployerStatus
import com.finaxis.platform.member.domain.IdentifierNormalisation
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** What the register accepts of a member's employments, and the form it keeps them in. */
@Component
class MemberEmploymentRules(
    private val blindIndex: TenantBlindIndex,
    private val employers: EmployerStore,
) {
    /**
     * The normalised and indexed form of [inputs] for [member]. A refusal about one entry names
     * its position and no payroll number.
     * Periods of one employer may not overlap, an end included.
     */
    fun prepare(
        member: MemberRecord,
        inputs: List<MemberEmploymentInput>,
    ): List<NewMemberEmployment> {
        if (member.memberType != MemberType.INDIVIDUAL && inputs.isNotEmpty()) {
            refuse(MemberErrors.EMPLOYMENT_NOT_ALLOWED, "Only an individual has employments.")
        }
        inputs.forEachIndexed { position, input -> requirePeriod(input, entry(position)) }
        requireNoOverlap(inputs)
        return inputs.mapIndexed { position, input ->
            val payroll = input.payrollNumber?.let { payrollNumber(it, entry(position)) }
            NewMemberEmployment(
                employerId = input.employerId,
                payrollNumber = payroll,
                payrollIndex =
                    payroll?.let {
                        blindIndex.mac(member.organisationId, PAYROLL_INDEX_CONTEXT, it)
                    },
                fromDate = input.fromDate,
                toDate = input.toDate,
            )
        }
    }

    /**
     * Refuses an [added] employment whose employer is not `ACTIVE`, unless it only amends one that
     * is [ending] without lengthening it. The employers are locked `FOR SHARE`, so none is
     * deactivated before the write commits. An unknown id is refused alike.
     */
    fun requireEmployersTakeThem(
        organisationId: UUID,
        wanted: List<NewMemberEmployment>,
        added: List<NewMemberEmployment>,
        ending: List<StoredEmployment>,
    ) {
        if (added.isEmpty()) return
        val found = employers.findShared(organisationId, added.map { it.employerId }.toSet())
        added.forEach { new ->
            val employer = found[new.employerId]
            val amends =
                employer?.status == EmployerStatus.INACTIVE && ending.any { it.amendedBy(new) }
            if (employer?.status != EmployerStatus.ACTIVE && !amends) {
                refuse(
                    MemberErrors.EMPLOYMENT_EMPLOYER_UNAVAILABLE,
                    "An employer does not take new employments.",
                    entry(wanted.indexOfFirst { it === new }),
                )
            }
        }
    }

    /** The request entry at [position], as a refusal names it. */
    fun entry(position: Int): String = "employments[$position]"

    private fun requirePeriod(
        input: MemberEmploymentInput,
        field: String,
    ) {
        val to = input.toDate
        val endsValidly = to == null || (to in DATES && to >= input.fromDate)
        if (input.fromDate !in DATES || !endsValidly) {
            refuse(
                MemberErrors.EMPLOYMENT_PERIOD_INVALID,
                "An employment period is not valid.",
                field,
            )
        }
    }

    private fun requireNoOverlap(inputs: List<MemberEmploymentInput>) {
        inputs.withIndex().groupBy { it.value.employerId }.values.forEach { periods ->
            periods.sortedBy { it.value.fromDate }.zipWithNext().forEach { (earlier, later) ->
                val end = earlier.value.toDate
                if (end == null || later.value.fromDate <= end) {
                    refuse(
                        MemberErrors.EMPLOYMENT_PERIODS_OVERLAP,
                        "Periods of one employer overlap.",
                        entry(later.index),
                    )
                }
            }
        }
    }

    private fun payrollNumber(
        raw: String,
        field: String,
    ): String =
        IdentifierNormalisation.shortReference(raw)
            ?: refuse(
                MemberErrors.PAYROLL_NUMBER_INVALID,
                "A payroll number is not valid.",
                field,
            )

    private fun refuse(
        code: String,
        detail: String,
        field: String? = null,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail, field = field)

    private companion object {
        const val PAYROLL_INDEX_CONTEXT = "member_employment.payroll"
        val DATES = LocalDate.of(1, 1, 1)..LocalDate.of(9999, 12, 31)
    }
}
