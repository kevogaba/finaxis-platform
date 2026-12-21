package com.finaxis.platform.lifecycle.adapter.outbound.regulatory

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.lifecycle.adapter.outbound.persistence.JooqCalendarTenantFacts
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfile
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfileSource
import com.finaxis.platform.lifecycle.domain.BusinessCalendarDefaults
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.springframework.stereotype.Component
import java.time.DayOfWeek
import java.util.UUID

/**
 * The calendar's profile read from the regulatory pack (#507 decision D, ADR 0060 Q16). The market
 * is the bound pack's market, from [TenantRegulatoryBindings.marketOf], and the weekend is the
 * pack's `weekend_days`, from [RegulatoryPolicy.forTenant] on the tenant's current business date.
 * The policy snapshot holds no market (D6), so the market comes from the binding.
 *
 * The rules, in order (the table in ADR 0060 Q16):
 * - An unknown organisation, or a branch outside it, is `ResourceNotFoundException` (404).
 * - No business date, or no binding on it: the market is the organisation's country and the weekend
 *   is the stand-in [BusinessCalendarDefaults.WEEKEND_DAYS]. Neither reads the policy.
 * - A binding whose version in force holds `weekend_days`: the bound pack's market and that
 *   weekend.
 * - A binding whose version in force omits `weekend_days` (every version 1, before 2027-01-01):
 *   the bound pack's market and the stand-in weekend. Only `regulatory.parameter_missing` is taken
 *   as this case; a missing `weekend_days` is the one refusal this adapter absorbs.
 * - Any other refusal of the policy (`binding_missing` on a race with a binding change,
 *   `pack_version_missing`, `content_mismatch`) and any fault propagates, so the calendar fails
 *   closed. It never answers a weekend-less or silently stand-in calendar for a bound tenant.
 *
 * The version is resolved on the tenant's current business date, because the binding is keyed by
 * it. A weekend change that starts after that date reaches the calendar only when the business date
 * reaches it. Joins the caller's transaction; it caches nothing of its own.
 */
@Component
class RegulatoryCalendarProfileSource(
    private val facts: JooqCalendarTenantFacts,
    private val bindings: TenantRegulatoryBindings,
    private val policy: RegulatoryPolicy,
) : CalendarProfileSource {
    override fun profileOf(
        organisationId: UUID,
        branchId: UUID?,
    ): CalendarProfile {
        val tenant = facts.tenantOf(organisationId, branchId)
        val today = tenant.businessDate ?: return standIn(tenant.countryCode)
        val market = bindings.marketOf(organisationId, today) ?: return standIn(tenant.countryCode)
        val snapshot = policy.forTenant(organisationId, today)
        return CalendarProfile(market, weekendOf(snapshot))
    }

    override fun greatestBusinessDateIn(marketCode: String) =
        facts.greatestBusinessDateIn(marketCode)

    /** The snapshot's weekend, or the stand-in when the version in force omits the key. */
    private fun weekendOf(snapshot: PolicySnapshot): Set<DayOfWeek> =
        try {
            snapshot.weekendDays()
        } catch (expected: ApplicationException) {
            if (expected.code != RegulatoryPolicyErrors.PARAMETER_MISSING) throw expected
            BusinessCalendarDefaults.WEEKEND_DAYS
        }

    /** The profile of an unbound or undated tenant: its country and the stand-in weekend. */
    private fun standIn(countryCode: String): CalendarProfile =
        CalendarProfile(countryCode, BusinessCalendarDefaults.WEEKEND_DAYS)
}
