package com.finaxis.platform.accounting.adapter.outbound.regulatory

import com.finaxis.platform.accounting.application.StatutoryFiscalYear
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.MonthDay
import java.util.UUID

/**
 * The statutory start of the fiscal year, read from the tenant's bound pack (#522, ADR 0061 A3).
 *
 * Two refusals of the policy mean "no rule", and only those two: the tenant has no binding, or the
 * pack's version in force holds no `financial_year_start`. Every other refusal and every fault
 * propagates, so a year is never created on rules that could not be read.
 *
 * It opens no transaction of its own (neither does the policy), so a caught refusal does not mark
 * the caller's transaction for rollback.
 */
@Component
class RegulatoryStatutoryFiscalYear(
    private val policy: RegulatoryPolicy,
) : StatutoryFiscalYear {
    override fun startFor(
        organisationId: UUID,
        date: LocalDate,
    ): MonthDay? =
        try {
            policy.forTenant(organisationId, date).financialYearStart()
        } catch (refusal: ApplicationException) {
            if (refusal.code !in PERMISSIVE) throw refusal
            null
        }

    private companion object {
        val PERMISSIVE =
            setOf(
                RegulatoryPolicyErrors.BINDING_MISSING,
                RegulatoryPolicyErrors.PARAMETER_MISSING,
            )
    }
}
