package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** When a withdrawal's case was received and is due, if a pack states a period. */
data class WithdrawalDates(
    val receivedOn: LocalDate,
    val dueOn: LocalDate?,
)

/**
 * A tenant's business date and the response deadline its regulatory pack states
 * (`data_subject_response_days`). No pack value, no deadline: none is invented here.
 */
@Component
class ResponseDeadline(
    private val businessDates: MemberBusinessDateLookup,
    private val policy: RegulatoryPolicy,
) {
    /** The tenant's business date, refusing a tenant with none. */
    fun today(organisationId: UUID): LocalDate =
        businessDates.currentBusinessDate(organisationId)
            ?: throw ConflictException(
                code = MemberErrors.BUSINESS_DATE_MISSING,
                safeDetail = "The organisation has no business date.",
            )

    /** The deadline of a request received on [receivedOn], or null where no pack states one. */
    fun dueOn(
        organisationId: UUID,
        receivedOn: LocalDate,
    ): LocalDate? = days(organisationId)?.let(receivedOn::plusDays)

    /** The response period the tenant's pack states today, or null where none does. */
    fun days(organisationId: UUID): Long? =
        try {
            responseDays(organisationId, today(organisationId))
        } catch (refusal: ConflictException) {
            if (refusal.code !in ABSENT) throw refusal
            null
        }

    /**
     * The dates of a consent withdrawal's case, which is never refused for want of them: received
     * on the business date, or the calendar date (UTC) without one, and due as the pack states,
     * with no deadline on any policy refusal.
     */
    fun forWithdrawal(organisationId: UUID): WithdrawalDates {
        val received =
            businessDates.currentBusinessDate(organisationId) ?: LocalDate.now(ZoneOffset.UTC)
        val due =
            try {
                received.plusDays(responseDays(organisationId, received))
            } catch (_: ApplicationException) {
                null
            }
        return WithdrawalDates(received, due)
    }

    private fun responseDays(
        organisationId: UUID,
        on: LocalDate,
    ): Long = policy.forTenant(organisationId, on).identity.dataSubjectResponseDays()

    private companion object {
        val ABSENT =
            setOf(RegulatoryPolicyErrors.BINDING_MISSING, RegulatoryPolicyErrors.PARAMETER_MISSING)
    }
}
