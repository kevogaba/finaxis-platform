package com.finaxis.platform.lifecycle.adapter.outbound.regulatory

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.lifecycle.BusinessCalendar
import com.finaxis.platform.payments.PaymentDeadline
import com.finaxis.platform.payments.PaymentDeadlines
import com.finaxis.platform.regulatory.application.policy.ReconciliationPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The days a tenant's regulatory pack gives unexplained money, counted in business days of the
 * branch (#577, ADR 0067 M8). A pack that states no days, or a tenant with none, gives no date;
 * any other refusal of the policy, such as altered content, is passed on.
 */
@Component
class RegulatoryPaymentDeadlines(
    private val policy: RegulatoryPolicy,
    private val calendar: BusinessCalendar,
) : PaymentDeadlines {
    override fun of(
        organisationId: UUID,
        branchId: UUID,
        openedOn: LocalDate,
    ): PaymentDeadline {
        fun after(days: ReconciliationPolicy.() -> Long): LocalDate? =
            daysOf(organisationId, openedOn, days)?.let { count ->
                (1..count).fold(openedOn) { day, _ ->
                    calendar.nextBusinessDay(organisationId, branchId, day)
                }
            }
        return PaymentDeadline(
            resolveBy = after(ReconciliationPolicy::reconciliationResolveDays),
            escalateOn = after(ReconciliationPolicy::reconciliationEscalateDays),
        )
    }

    private fun daysOf(
        organisationId: UUID,
        on: LocalDate,
        days: ReconciliationPolicy.() -> Long,
    ): Long? =
        try {
            policy.forTenant(organisationId, on).reconciliation.days()
        } catch (refusal: ApplicationException) {
            if (refusal.code !in ABSENT) throw refusal
            null
        }

    private companion object {
        val ABSENT =
            setOf(
                RegulatoryPolicyErrors.BINDING_MISSING,
                RegulatoryPolicyErrors.PACK_VERSION_MISSING,
                RegulatoryPolicyErrors.PARAMETER_MISSING,
            )
    }
}
