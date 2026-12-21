package com.finaxis.platform.lifecycle.adapter.outbound.regulatory

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.adapter.outbound.persistence.JooqCalendarTenantFacts
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfile
import com.finaxis.platform.lifecycle.application.calendar.CalendarTenantFacts
import com.finaxis.platform.lifecycle.domain.BusinessCalendarDefaults
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.application.resolution.PolicyParameterSets
import com.finaxis.platform.regulatory.application.resolution.PolicySnapshots
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * The decision table of [RegulatoryCalendarProfileSource] (#507 decision D, ADR 0060 Q16), with
 * fakes of its three collaborators. Each row of the table is one test; the tenant's country is
 * `KE` and the bound pack's market `XZ`, so a test shows which of the two the profile took.
 */
class RegulatoryCalendarProfileSourceTests {
    private val organisationId = uuidV7()
    private val businessDate: LocalDate = LocalDate.of(2071, 6, 1)
    private val tenant = FakeTenantFacts()
    private val bindings = FakeBindings()
    private val policy = FakePolicy()
    private val source = RegulatoryCalendarProfileSource(tenant, bindings, policy)

    @Test
    fun `an unknown organisation is refused as not found and reads no binding`() {
        tenant.failure = ResourceNotFoundException()

        assertFailsWith<ResourceNotFoundException> { source.profileOf(organisationId, null) }
        assertEquals(0, bindings.marketReads)
        assertEquals(0, policy.reads)
    }

    @Test
    fun `a tenant with no business date gets its country and the stand-in weekend`() {
        tenant.facts = CalendarTenantFacts(COUNTRY, businessDate = null)

        assertEquals(standIn(), source.profileOf(organisationId, null))
        assertEquals(0, bindings.marketReads)
        assertEquals(0, policy.reads)
    }

    @Test
    fun `an unbound tenant gets its country and the stand-in weekend`() {
        tenant.facts = CalendarTenantFacts(COUNTRY, businessDate)
        bindings.market = null

        assertEquals(standIn(), source.profileOf(organisationId, null))
        assertEquals(0, policy.reads)
    }

    @Test
    fun `a bound tenant whose version holds weekend_days takes the pack's market and weekend`() {
        bound()
        policy.snapshot = snapshot(weekend = FRIDAY_JSON)

        assertEquals(
            CalendarProfile(MARKET, setOf(DayOfWeek.FRIDAY)),
            source.profileOf(organisationId, null),
        )
        assertEquals(businessDate, policy.lastDate)
    }

    @Test
    fun `a bound tenant whose version omits weekend_days keeps the stand-in weekend`() {
        bound()
        policy.snapshot = snapshot(weekend = null)

        assertEquals(
            CalendarProfile(MARKET, BusinessCalendarDefaults.WEEKEND_DAYS),
            source.profileOf(organisationId, null),
        )
    }

    @Test
    fun `an empty weekend_days is a weekend of no day, not the stand-in`() {
        bound()
        policy.snapshot = snapshot(weekend = "[]")

        assertEquals(CalendarProfile(MARKET, emptySet()), source.profileOf(organisationId, null))
    }

    @Test
    fun `a missing pack version propagates and does not fall back to the stand-in`() {
        bound()
        policy.failure = RegulatoryPolicyErrors.packVersionMissing

        assertRefusal(RegulatoryPolicyErrors.PACK_VERSION_MISSING)
    }

    @Test
    fun `a binding gone on a race with a binding change propagates`() {
        bound()
        policy.failure = RegulatoryPolicyErrors.bindingMissing

        assertRefusal(RegulatoryPolicyErrors.BINDING_MISSING)
    }

    @Test
    fun `a content mismatch propagates and does not fall back to the stand-in`() {
        bound()
        policy.failure = RegulatoryPolicyErrors.contentMismatch

        assertRefusal(RegulatoryPolicyErrors.CONTENT_MISMATCH)
    }

    @Test
    fun `a fault in the policy propagates unchanged`() {
        bound()
        val fault = IllegalStateException("a stored regulatory parameter does not decode")
        policy.failure = fault

        assertSame(
            fault,
            assertFailsWith<IllegalStateException> { source.profileOf(organisationId, null) },
        )
    }

    @Test
    fun `greatest business date is read by market through the facts`() {
        tenant.greatest = businessDate

        assertEquals(businessDate, source.greatestBusinessDateIn(COUNTRY))
    }

    private fun bound() {
        tenant.facts = CalendarTenantFacts(COUNTRY, businessDate)
        bindings.market = MARKET
    }

    private fun standIn(): CalendarProfile =
        CalendarProfile(COUNTRY, BusinessCalendarDefaults.WEEKEND_DAYS)

    private fun assertRefusal(code: String) {
        val refused = assertFailsWith<ConflictException> { source.profileOf(organisationId, null) }
        assertEquals(code, refused.code)
    }

    /** A version in force on [businessDate]'s year, with the validated parameters of TIER3A. */
    private fun snapshot(weekend: String?): PolicySnapshot {
        val base = PolicyParameterSets.validated(TIER3A).filter { it.parameterKey != WEEKEND_KEY }
        val parameters =
            if (weekend == null) {
                base
            } else {
                base +
                    ValidatedParameter(
                        WEEKEND_KEY,
                        RegulatoryParameterValueType.ENUM,
                        weekend,
                        CITATION,
                    )
            }
        return PolicySnapshots.of(version(), parameters)
    }

    private fun version(): RegulatoryPackVersion =
        RegulatoryPackVersion(
            id = uuidV7(),
            packId = uuidV7(),
            versionNumber = 2,
            status = RegulatoryPackVersionStatus.APPROVED,
            statusReason = null,
            effectiveFrom = LocalDate.of(2071, 1, 1),
            effectiveTo = null,
            changeSummary = "Calendar test version.",
            parameterRevision = 1,
            contentDigest = "0".repeat(64),
            proposedBy = uuidV7(),
            submittedBy = uuidV7(),
            submittedAt = OffsetDateTime.parse("2070-06-01T00:00:00Z"),
            approvedBy = uuidV7(),
            approvedAt = OffsetDateTime.parse("2070-06-02T00:00:00Z"),
            rowVersion = 1,
        )

    /** A facts reader that answers from fields; the superclass is never asked to query. */
    private class FakeTenantFacts :
        JooqCalendarTenantFacts(DSL.using(SQLDialect.POSTGRES)) {
        var facts: CalendarTenantFacts? = null
        var failure: RuntimeException? = null
        var greatest: LocalDate? = null

        override fun tenantOf(
            organisationId: UUID,
            branchId: UUID?,
        ): CalendarTenantFacts {
            failure?.let { throw it }
            return checkNotNull(facts) { "the test set no tenant facts" }
        }

        override fun greatestBusinessDateIn(marketCode: String): LocalDate? = greatest
    }

    /** A binding port answering one market for every date; the other acts are not used here. */
    private class FakeBindings : TenantRegulatoryBindings {
        var market: String? = null
        var marketReads = 0

        override fun marketOf(
            organisationId: UUID,
            date: LocalDate,
        ): String? {
            marketReads++
            return market
        }

        override fun requireDeployedMarket(countryCode: String) = unused()

        override fun proposeForDraft(
            organisationId: UUID,
            countryCode: String,
            packCode: String?,
            actorId: UUID,
        ) = unused()

        override fun requireForSubmission(
            organisationId: UUID,
            countryCode: String,
        ) = unused()

        override fun activateForApproval(
            organisationId: UUID,
            countryCode: String,
            openingBusinessDate: LocalDate,
            approverId: UUID,
        ) = unused()

        override fun rejectWithDraft(
            organisationId: UUID,
            rejecterId: UUID,
            reason: String,
        ) = unused()

        override fun packCodeOf(
            organisationId: UUID,
            date: LocalDate?,
        ): String? = unused()

        private fun unused(): Nothing = error("not used by the calendar source")
    }

    /** A policy answering one snapshot, or one refusal, and counting its reads. */
    private class FakePolicy : RegulatoryPolicy {
        var snapshot: PolicySnapshot? = null
        var failure: Throwable? = null
        var reads = 0
        var lastDate: LocalDate? = null

        override fun forTenant(
            organisationId: UUID,
            businessDate: LocalDate,
        ): PolicySnapshot {
            reads++
            lastDate = businessDate
            failure?.let { throw it }
            return checkNotNull(snapshot) { "the test set no snapshot" }
        }

        override fun forPack(
            packCode: String,
            date: LocalDate,
        ): PolicySnapshot = error("not used by the calendar source")
    }

    private companion object {
        const val COUNTRY = "KE"
        const val MARKET = "XZ"
        const val TIER3A = "TIER3A"
        const val WEEKEND_KEY = "weekend_days"
        const val FRIDAY_JSON = "[\"FRIDAY\"]"
        const val CITATION = "ADR 0060 Q16"
    }
}
