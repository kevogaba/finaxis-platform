package com.finaxis.platform.lifecycle.adapter.outbound.regulatory

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.lifecycle.BusinessCalendar
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfile
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfileSource
import com.finaxis.platform.lifecycle.domain.BusinessCalendarDefaults
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The calendar's profile over the real regulatory stores (#507 decision D, ADR 0060 Q16): a tenant
 * bound to a pack takes the pack's market and `weekend_days`, a tenant without a binding or a
 * business date keeps the stand-in. Market `XZ` and the years 2071 to 2072 are reserved to this
 * class; its packs and tenants are written by the owner, so nothing here touches a seeded pack.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryCalendarProfileSourceIntegrationTests(
    private val profiles: CalendarProfileSource,
    private val calendar: BusinessCalendar,
    proposals: PackVersionProposalService,
    decisions: PackVersionDecisionService,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    private val owner: DSLContext = database.ownerDsl
    private val tenants = RegulatoryBindingTestSupport(owner, owner)
    private val operators = TenantAdminOrganisationFixture(organisations, owner)
    private val packs = RegulatoryQueryTestSupport(owner, proposals, decisions)
    private val maker = operators.createPlatformOperator("calendar-maker")
    private val checker = operators.createPlatformOperator("calendar-checker")

    @Test
    fun `a tenant bound to a pack whose version holds weekend_days takes the pack's weekend`() {
        val pack = packs.freshPack(MARKET)
        val parameters = packs.parametersOf(pack) + weekend(FRIDAY_JSON)
        packs.approved(maker, checker, pack, FROM, parameters)
        val tenant = boundTenant(pack.id)

        assertEquals(
            CalendarProfile(MARKET, setOf(DayOfWeek.FRIDAY)),
            profiles.profileOf(tenant, null),
        )
    }

    @Test
    fun `a tenant bound to a version without weekend_days keeps the stand-in weekend`() {
        val pack = packs.freshPack(MARKET)
        packs.approved(maker, checker, pack, FROM)
        val tenant = boundTenant(pack.id)

        assertEquals(
            CalendarProfile(MARKET, BusinessCalendarDefaults.WEEKEND_DAYS),
            profiles.profileOf(tenant, null),
        )
    }

    @Test
    fun `the business calendar answers a bound tenant's weekend from its pack`() {
        val pack = packs.freshPack(MARKET)
        packs.approved(maker, checker, pack, FROM, packs.parametersOf(pack) + weekend(FRIDAY_JSON))
        val tenant = boundTenant(pack.id)
        val friday = LocalDate.of(2071, 6, 5)

        assertEquals(false, calendar.isBusinessDay(tenant, null, friday))
        assertEquals(true, calendar.isBusinessDay(tenant, null, friday.plusDays(1)))
        assertEquals(true, calendar.isBusinessDay(tenant, null, friday.minusDays(1)))
    }

    @Test
    fun `an unbound tenant gets its country and the stand-in weekend`() {
        val tenant = tenants.insertOrganisation(market = MARKET, status = "ACTIVE")
        tenants.insertBusinessDate(tenant, BUSINESS_DATE)

        assertEquals(
            CalendarProfile(MARKET, BusinessCalendarDefaults.WEEKEND_DAYS),
            profiles.profileOf(tenant, null),
        )
    }

    @Test
    fun `a tenant with no business date gets its country and the stand-in weekend`() {
        val tenant = tenants.insertOrganisation(market = MARKET, status = "DRAFT")

        assertEquals(
            CalendarProfile(MARKET, BusinessCalendarDefaults.WEEKEND_DAYS),
            profiles.profileOf(tenant, null),
        )
    }

    @Test
    fun `a bound pack with no version in force is refused, not answered with the stand-in`() {
        val pack = packs.freshPack(MARKET)
        val tenant = boundTenant(pack.id)

        val refused = assertFailsWith<ConflictException> { profiles.profileOf(tenant, null) }
        assertEquals("regulatory.pack_version_missing", refused.code)
    }

    @Test
    fun `an unknown organisation is not found`() {
        assertFailsWith<ResourceNotFoundException> {
            profiles.profileOf(UUID.randomUUID(), null)
        }
    }

    /** A tenant of [MARKET] bound to [packId] from [FROM], business date [BUSINESS_DATE]. */
    private fun boundTenant(packId: UUID): UUID {
        val tenant = tenants.insertOrganisation(market = MARKET, status = "ACTIVE")
        tenants.insertBusinessDate(tenant, BUSINESS_DATE)
        tenants.insertBinding(tenant, packId, "ACTIVE", effectiveFrom = FROM)
        return tenant
    }

    private fun weekend(json: String): ProposedParameter =
        ProposedParameter(
            parameterKey = WEEKEND_KEY,
            valueType = null,
            valueJson = json,
            sourceCitation = CITATION,
        )

    private companion object {
        const val MARKET = "XZ"
        const val WEEKEND_KEY = "weekend_days"
        const val FRIDAY_JSON = "[\"FRIDAY\"]"
        const val CITATION = "ADR 0060 Q16"
        val FROM: LocalDate = LocalDate.of(2071, 1, 1)
        val BUSINESS_DATE: LocalDate = LocalDate.of(2071, 6, 1)
    }
}
