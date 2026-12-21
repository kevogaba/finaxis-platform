package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Full-stack proof of the tenant regulatory profile over HTTP (#513, ADR 0060 W2, W7; row 18):
 * a Tanzanian tenant (two languages, English by default) and a Kenyan one (English only), each on
 * its seeded pack; the refusals of an unbound tenant, a tenant whose pack has no version in force,
 * a member without the authority and one with it but no grant; the cross-tenant refusal; and the
 * platform-context refusal.
 *
 * Market `XV`, years 2063-2064, for the owner-written tenants and packs. The seeded packs are read
 * through fixture tenants bound from today's business date. Each test narrows its assertions to
 * the tenants it created, since the context's database is shared.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class TenantRegulatoryProfileApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
        proposals: PackVersionProposalService,
        decisions: PackVersionDecisionService,
        database: IsolatedPostgresDatabase,
    ) {
        private val ownerDsl: DSLContext = database.ownerDsl
        private val fixture =
            TenantAdminOrganisationFixture(organisationProvisioningService, ownerDsl)
        private val support = RegulatoryApiTestSupport(ownerDsl, apiJsonCodec, fixture)
        private val bindingRows = RegulatoryBindingTestSupport(ownerDsl, ownerDsl)
        private val queryFixtures = RegulatoryQueryTestSupport(ownerDsl, proposals, decisions)

        @Test
        fun `a Tanzanian tenant's profile offers English and Kiswahili, English by default`() {
            val admin = queryFixtures.bareUser("profile-tz-admin")
            val organisation =
                fixture.createActiveOrganisation("reg-profile-tz", admin, TenantMarket.TANZANIA)

            val profile = read(support.tenantToken(admin, organisation, POLICY_VIEW))

            assertEquals(organisation.toString(), profile.text("organisation_id"))
            assertEquals(businessDateOf(organisation), profile.text("business_date"))
            assertEquals("TZ", profile.text("market_code"))
            assertEquals("TZ-TCDC-TIER3A", profile.path("pack").text("code"))
            // The number of the version in force on the tenant's business date, read independently:
            // version 1 until 2026-12-31 and version 2 from 2027-01-01 (V66), so the test does not
            // depend on today's date.
            assertEquals(
                versionNumberInForce("TZ-TCDC-TIER3A", organisation),
                profile.path("version").path("version_number").asInt(),
            )
            assertEquals(listOf("en", "sw"), strings(profile.path("supported_languages")))
            assertEquals("en", profile.text("default_language"))
            val languages = parameter(profile, "supported_languages")
            assertEquals(listOf("en", "sw"), strings(languages.path("value")))
        }

        @Test
        fun `a Kenyan tenant's profile offers English only`() {
            val admin = queryFixtures.bareUser("profile-ke-admin")
            val organisation =
                fixture.createActiveOrganisation("reg-profile-ke", admin, TenantMarket.KENYA)

            val profile = read(support.tenantToken(admin, organisation, POLICY_VIEW))

            assertEquals("KE", profile.text("market_code"))
            assertEquals("KE-SASRA-NWDT", profile.path("pack").text("code"))
            assertEquals(listOf("en"), strings(profile.path("supported_languages")))
            assertEquals("en", profile.text("default_language"))
        }

        @Test
        fun `an unbound tenant is 409 binding_missing, and a bound pack with no version is 409`() {
            val member = queryFixtures.bareUser("profile-unbound-member")
            val unbound = bindingRows.insertOrganisation(market = MARKET, status = "ACTIVE")
            bindingRows.insertBusinessDate(unbound, JAN1_2064)
            fixture.grantTenantPermissionsWithViews(unbound, member, POLICY_VIEW)

            val noBinding = parse(get(support.tenantToken(member, unbound, POLICY_VIEW)), 409)
            assertEquals("regulatory.binding_missing", noBinding.text("code"))

            val bound = bindingRows.insertOrganisation(market = MARKET, status = "ACTIVE")
            bindingRows.insertBusinessDate(bound, JAN1_2064)
            fixture.grantTenantPermissionsWithViews(bound, member, POLICY_VIEW)
            val pack = support.freshPack(MARKET)
            bindingRows.insertBinding(bound, pack.id, ACTIVE, JAN1_2063)

            val noVersion = parse(get(support.tenantToken(member, bound, POLICY_VIEW)), 409)
            assertEquals("regulatory.pack_version_missing", noVersion.text("code"))
        }

        @Test
        fun `a member without the authority is 403, and with it but no grant a named 403`() {
            val member = queryFixtures.bareUser("profile-refused-member")
            val organisation = bindingRows.insertOrganisation(market = MARKET, status = "ACTIVE")
            bindingRows.insertBusinessDate(organisation, JAN1_2064)

            assertEquals(403, get(support.tenantToken(member, organisation)).response.status)

            val denied = parse(get(support.tenantToken(member, organisation, POLICY_VIEW)), 403)
            assertEquals("Missing permission: $POLICY_VIEW.", denied.text("detail"))
        }

        @Test
        fun `each token sees only its own tenant, another tenant's admin is a named 403`() {
            val tzAdmin = queryFixtures.bareUser("profile-cross-tz")
            val keAdmin = queryFixtures.bareUser("profile-cross-ke")
            val tanzania =
                fixture.createActiveOrganisation("reg-cross-tz", tzAdmin, TenantMarket.TANZANIA)
            val kenya =
                fixture.createActiveOrganisation("reg-cross-ke", keAdmin, TenantMarket.KENYA)

            val tzProfile = read(support.tenantToken(tzAdmin, tanzania, POLICY_VIEW))
            val keProfile = read(support.tenantToken(keAdmin, kenya, POLICY_VIEW))
            assertEquals(tanzania.toString(), tzProfile.text("organisation_id"))
            assertEquals("TZ-TCDC-TIER3A", tzProfile.path("pack").text("code"))
            assertEquals(listOf("en", "sw"), strings(tzProfile.path("supported_languages")))
            assertEquals(kenya.toString(), keProfile.text("organisation_id"))
            assertEquals("KE-SASRA-NWDT", keProfile.path("pack").text("code"))
            assertEquals(listOf("en"), strings(keProfile.path("supported_languages")))

            val crossed = parse(get(support.tenantToken(tzAdmin, kenya, POLICY_VIEW)), 403)
            assertEquals("Missing permission: $POLICY_VIEW.", crossed.text("detail"))
        }

        @Test
        fun `a platform-context token is 403 tenant_context_required`() {
            val operator = support.seedPlatformPerson("profile-platform-operator")
            val token = support.platformToken(operator, POLICY_VIEW)

            val refused = parse(get(token), 403)

            assertEquals("tenant_context_required", refused.text("code"))
        }

        /** One GET of the profile as [token], answered without parsing. */
        private fun get(token: AppPrincipalAuthenticationToken): MvcResult =
            mockMvc
                .perform(MockMvcRequestBuilders.get(PROFILE).with(authentication(token)))
                .andReturn()

        /** One GET of the profile as [token], its body parsed after asserting a 200. */
        private fun read(token: AppPrincipalAuthenticationToken): JsonNode = parse(get(token), 200)

        /** The JSON body of [result], after asserting [expected] so a failure names itself. */
        private fun parse(
            result: MvcResult,
            expected: Int,
        ): JsonNode {
            val body = result.response.contentAsString
            assertEquals(expected, result.response.status, body)
            return apiJsonCodec.mapper.readTree(body)
        }

        /**
         * The number of the [packCode] version in force on [organisationId]'s business date: the
         * oracle the profile is checked against, read straight from the version rows.
         */
        private fun versionNumberInForce(
            packCode: String,
            organisationId: UUID,
        ): Int =
            ownerDsl
                .fetchOne(
                    "SELECT v.version_number FROM public.regulatory_pack_version v " +
                        "JOIN public.regulatory_pack p ON p.id = v.pack_id " +
                        "JOIN public.business_date b ON b.organisation_id = ? " +
                        "WHERE p.pack_code = ? AND v.status IN ('APPROVED', 'SUPERSEDED') " +
                        "AND v.effective_from <= b.current_business_date " +
                        "AND (v.effective_to IS NULL OR v.effective_to >= b.current_business_date)",
                    organisationId,
                    packCode,
                )!!
                .get("version_number", Int::class.java)

        /** The business date of [organisationId], as the profile shows it (`dd-MM-yyyy`). */
        private fun businessDateOf(organisationId: UUID): String {
            val date =
                ownerDsl
                    .fetchOne(
                        "SELECT current_business_date FROM public.business_date " +
                            "WHERE organisation_id = ?",
                        organisationId,
                    )!!
                    .get("current_business_date", LocalDate::class.java)
            return date.format(DATE_FORMAT)
        }

        /** The stored parameter of [profile] named [key]. */
        private fun parameter(
            profile: JsonNode,
            key: String,
        ): JsonNode =
            profile
                .path("parameters")
                .toList()
                .single { it.path("parameter_key").asString() == key }

        /** The string elements of a JSON array [node], in order. */
        private fun strings(node: JsonNode): List<String> = node.toList().map { it.asString() }

        private fun JsonNode.text(field: String): String = path(field).asString()

        private companion object {
            const val MARKET = "XV"
            const val ACTIVE = "ACTIVE"
            const val POLICY_VIEW = RegulatoryPermissions.POLICY_VIEW
            const val PROFILE = ApiPaths.TENANT_REGULATORY_PROFILE
            val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
            val JAN1_2063: LocalDate = LocalDate.of(2063, 1, 1)
            val JAN1_2064: LocalDate = LocalDate.of(2064, 1, 1)
        }
    }
