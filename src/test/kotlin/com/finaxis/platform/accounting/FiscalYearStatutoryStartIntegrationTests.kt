package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/**
 * A new fiscal year fits the tenant's pack's `financial_year_start`, over HTTP (#522, ADR 0061 D9,
 * A3): the real routes, the real policy and the real stores. The Tanzanian and Kenyan tenants are
 * bound by approval to the seeded packs; the pack with a value of its own is fresh, of market `XB`
 * and the years 2083 to 2084, which are reserved to this class, so no seeded pack is touched.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FiscalYearStatutoryStartIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    organisations: OrganisationProvisioningService,
    proposals: PackVersionProposalService,
    decisions: PackVersionDecisionService,
    database: IsolatedPostgresDatabase,
) {
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val bindings = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val packs = RegulatoryQueryTestSupport(database.ownerDsl, proposals, decisions)

    @Test
    fun `a Tanzanian tenant cannot create a year outside January to December`() {
        val tenant = seededTenant("tz", TenantMarket.TANZANIA)

        // Ends on 31 December 2027, so only its kind refuses it as a short first year (R4).
        create(tenant, fourFourFive("FY-445", "02-01-2027")).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(NOT_STATUTORY) }
        }
        create(tenant, calendarMonths("FY-JUL", 2027, 7)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(NOT_STATUTORY) }
        }
        create(tenant, undivided("FY-U", "01-07-2027", "30-06-2028")).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(NOT_STATUTORY) }
        }
        assertEquals(0, yearCount(tenant.organisationId))
        assertEquals(0, yearAuditCount(tenant.organisationId))

        create(tenant, explicit("FY-STUB", "01-12-2026", "31-12-2026"))
            .andExpect { status { isCreated() } }
        create(tenant, calendarMonths("FY2027", 2027, 1)).andExpect { status { isCreated() } }
        create(tenant, explicit("FY-SHORT", "01-03-2029", "31-12-2029")).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(NOT_STATUTORY) }
        }
        assertEquals(2, yearCount(tenant.organisationId))
        assertEquals(2, yearAuditCount(tenant.organisationId))
    }

    @Test
    fun `a Kenyan tenant may use any layout while its pack has no value`() {
        val tenant = seededTenant("ke", TenantMarket.KENYA)

        create(tenant, calendarMonths("FY2028", 2027, 7)).andExpect { status { isCreated() } }
    }

    @Test
    fun `a tenant with no binding may use any layout`() {
        val tenant = ownerTenant(packId = null)

        create(tenant, calendarMonths("FY2028", 2027, 7)).andExpect { status { isCreated() } }
    }

    @Test
    fun `a pack that holds a value is followed`() {
        val tenant = ownerTenant(packWithStart("01-07"))

        // The year starts before the binding: the pack is read on the business date.
        create(tenant, calendarMonths("FY2082", 2082, 1)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(NOT_STATUTORY) }
        }
        create(tenant, calendarMonths("FY-JAN", 2083, 1)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(NOT_STATUTORY) }
        }
        assertEquals(0, yearCount(tenant.organisationId))
        create(tenant, calendarMonths("FY2084", 2083, 7)).andExpect { status { isCreated() } }
    }

    @Test
    fun `a transition year starts the day after the year before it`() {
        val tenant = ownerTenant(packId = null)
        // Created while no rule applies, then the tenant is bound.
        create(tenant, calendarMonths("FY-OLD", 2082, 7)).andExpect { status { isCreated() } }
        bind(tenant.organisationId, packWithStart("01-01"))

        create(tenant, explicit("FY-HOLE", "01-12-2083", "31-12-2083")).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(NOT_STATUTORY) }
        }
        create(tenant, explicit("FY-TRANSITION", "01-07-2083", "31-12-2083"))
            .andExpect { status { isCreated() } }
        assertEquals(2, yearCount(tenant.organisationId))
    }

    @Test
    fun `no year may leave a gap before a later short year that full years cannot fill`() {
        val tenant = seededTenant("tz-order", TenantMarket.TANZANIA)
        create(tenant, explicit("FY-STUB", "01-12-2027", "31-12-2027"))
            .andExpect { status { isCreated() } }

        create(tenant, calendarMonths("FY2026", 2026, 1)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(NOT_STATUTORY) }
        }
        assertEquals(1, yearCount(tenant.organisationId))
        create(tenant, calendarMonths("FY2028", 2028, 1)).andExpect { status { isCreated() } }
    }

    /** A fresh pack of [MARKET] whose version from [FROM] holds [start], as `dd-MM`. */
    private fun packWithStart(start: String): UUID {
        val maker = tenants.createPlatformOperator("statutory-maker")
        val checker = tenants.createPlatformOperator("statutory-checker")
        val pack = packs.freshPack(MARKET)
        val parameters =
            packs.parametersOf(pack).filterNot { it.parameterKey == YEAR_START_KEY } +
                ProposedParameter(YEAR_START_KEY, null, "\"$start\"", CITATION)
        packs.approved(maker, checker, pack, FROM, parameters)
        return pack.id
    }

    private fun bind(
        organisationId: UUID,
        packId: UUID,
    ) {
        bindings.insertBusinessDate(organisationId, BUSINESS_DATE)
        bindings.insertBinding(organisationId, packId, "ACTIVE", effectiveFrom = FROM)
    }

    private fun seededTenant(
        label: String,
        market: TenantMarket,
    ): Tenant {
        val actor = packs.bareUser("statutory-actor")
        val organisationId = tenants.createActiveOrganisation("statfy-$label", actor, market)
        return Tenant(organisationId, actor)
    }

    /** An owner-written tenant, bound to [packId] from [FROM] when one is given. */
    private fun ownerTenant(packId: UUID?): Tenant {
        val organisationId = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        if (packId != null) bind(organisationId, packId)
        val actor = packs.bareUser("statutory-actor")
        tenants.grantTenantPermissionsWithViews(organisationId, actor, "fiscal_period.open")
        return Tenant(organisationId, actor)
    }

    private fun create(
        tenant: Tenant,
        body: String,
    ): ResultActionsDsl =
        mockMvc.post(ApiPaths.ACCOUNTING_FISCAL_YEARS) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(tenant)))
        }

    private fun calendarMonths(
        code: String,
        startYear: Int,
        startMonth: Int,
    ) = """{"code":"$code","name":"Year","layout":{"kind":"CALENDAR_MONTHS",""" +
        """"start_year":$startYear,"start_month":$startMonth}}"""

    private fun explicit(
        code: String,
        start: String,
        end: String,
    ) = """{"code":"$code","name":"Year","layout":{"kind":"EXPLICIT","periods":[""" +
        """{"start_date":"$start","end_date":"$end"}]}}"""

    private fun undivided(
        code: String,
        start: String,
        end: String,
    ) = """{"code":"$code","name":"Year","layout":{"kind":"UNDIVIDED",""" +
        """"start_date":"$start","end_date":"$end"}}"""

    private fun fourFourFive(
        code: String,
        start: String,
    ) = """{"code":"$code","name":"Year","layout":{"kind":"WEEK_PATTERN",""" +
        """"start_date":"$start","pattern":"FOUR_FOUR_FIVE"}}"""

    private fun token(tenant: Tenant) =
        AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = tenant.actor,
                keycloakSubject = "user-${tenant.actor}",
                organisationId = tenant.organisationId,
                membershipId = uuidV7(),
                branchId = null,
                email = "${tenant.actor}@statutory.test",
                fullName = "Statutory year actor",
                permissions = setOf("fiscal_period.view", "fiscal_period.open"),
            ),
        )

    private fun yearCount(organisationId: UUID): Int =
        dsl.fetchCount(
            ACCOUNTING_FISCAL_YEAR,
            ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId),
        )

    private fun yearAuditCount(organisationId: UUID): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(organisationId)
                .and(AUDIT_EVENT.ACTION.like("fiscal_year.%")),
        )

    private class Tenant(
        val organisationId: UUID,
        val actor: UUID,
    )

    private companion object {
        const val MARKET = "XB"
        const val CITATION = "GN 675 of 2019, reg 51(3)"
        const val YEAR_START_KEY = "financial_year_start"
        const val NOT_STATUTORY = "accounting.fiscal_year_not_statutory"
        val FROM: LocalDate = LocalDate.of(2083, 1, 1)
        val BUSINESS_DATE: LocalDate = LocalDate.of(2083, 6, 1)
    }
}
