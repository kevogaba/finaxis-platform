package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.bindings.RegulatoryBindingErrors
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import org.hamcrest.Matchers.containsString
import org.jooq.DSLContext
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The tenant draft's regulatory pack on the platform routes (#512, ADR 0060 W2): a draft names its
 * pack on create and amend, the detail echoes it, and each refusal answers its named code. The
 * markets are the reserved test markets: `KE` is the seeded Kenyan pack's, `XO` carries the packs
 * of the pack-change refusal, and `XW` is the market this deployment never serves.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class TenantDraftPackApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val database: IsolatedPostgresDatabase,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

        @Test
        fun `a draft naming a pack is created with it and the detail echoes it`() {
            val maker = platformOperator()

            val tenant = createDraft(maker, countryCode = "KE", packCode = KENYA_PACK)

            mockMvc
                .get("$base/$tenant") { with(authentication(platformToken(maker))) }
                .andExpect {
                    status { isOk() }
                    jsonPath("$.status") { value("DRAFT") }
                    jsonPath("$.regulatory_pack_code") { value(KENYA_PACK) }
                }
        }

        @Test
        fun `a draft without a pack answers the detail with a null pack code`() {
            val maker = platformOperator()

            val tenant = createDraft(maker, countryCode = "KE", packCode = null)

            mockMvc
                .get("$base/$tenant") { with(authentication(platformToken(maker))) }
                .andExpect {
                    status { isOk() }
                    content { string(containsString("\"regulatory_pack_code\":null")) }
                }
        }

        @Test
        fun `an active tenant with a pending initial binding shows a null pack code`() {
            val maker = platformOperator()
            // Unbound: createActiveOrganisation would approve it with the seeded Kenyan pack.
            val support = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
            val tenant = support.insertOrganisation(market = "KE", status = "ACTIVE")
            support.insertBusinessDate(tenant, LocalDate.of(2054, 6, 1))
            val pack = support.insertPack("KE")
            support.insertBinding(tenant, pack, "PENDING_APPROVAL", effectiveFrom = null)

            mockMvc
                .get("$base/$tenant") { with(authentication(platformToken(maker))) }
                .andExpect {
                    status { isOk() }
                    content { string(containsString("\"regulatory_pack_code\":null")) }
                }
        }

        @Test
        fun `a pack of another market is refused binding_market_mismatch`() {
            val maker = platformOperator()

            create(maker, countryCode = "KE", packCode = TANZANIA_PACK)
                .andExpect {
                    status { isUnprocessableContent() }
                    jsonPath("$.code") { value(RegulatoryBindingErrors.BINDING_MARKET_MISMATCH) }
                }
        }

        @Test
        fun `a country the deployment does not serve is refused market_not_deployed`() {
            val maker = platformOperator()

            create(maker, countryCode = UNDEPLOYED_MARKET, packCode = null)
                .andExpect {
                    status { isUnprocessableContent() }
                    jsonPath("$.code") { value(RegulatoryBindingErrors.MARKET_NOT_DEPLOYED) }
                }
        }

        @Test
        fun `an unknown pack of a valid shape is refused binding_pack_not_found`() {
            val maker = platformOperator()

            create(maker, countryCode = "KE", packCode = "KE-SASRA-NOPE1")
                .andExpect {
                    status { isUnprocessableContent() }
                    jsonPath("$.code") { value(RegulatoryBindingErrors.BINDING_PACK_NOT_FOUND) }
                }
        }

        @Test
        fun `a pack code of the wrong shape is refused validation_failed`() {
            val maker = platformOperator()

            create(maker, countryCode = "KE", packCode = "ke-sasra")
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("validation_failed") }
                }
        }

        @Test
        fun `a submission with no pack is refused binding_required`() {
            val maker = platformOperator()
            val tenant = createDraft(maker, countryCode = "KE", packCode = null)

            mockMvc
                .post("$base/$tenant/submit") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    with(authentication(platformToken(maker)))
                }.andExpect {
                    status { isConflict() }
                    jsonPath("$.code") { value(RegulatoryBindingErrors.BINDING_REQUIRED) }
                }
        }

        @Test
        fun `an amend by another person to another pack is refused, promptly, and audited`() {
            val maker = platformOperator()
            val other = platformOperator()
            val schema = RegulatorySchemaFixture(dsl, database.ownerDsl)
            val first = schema.insertPack(marketCode = PACK_CHANGE_MARKET).packCode
            val second = schema.insertPack(marketCode = PACK_CHANGE_MARKET).packCode
            val tenant = createDraft(maker, countryCode = PACK_CHANGE_MARKET, packCode = first)
            val tenantCodeBefore = tenantCodeOf(tenant)

            // The amend also changes the tenant code: the refusal must come before that write, or
            // its independent audit row would wait on the amend's own lock and hang.
            val renamed = "renamed-${uuidV7().toString().takeLast(TENANT_CODE_SUFFIX)}"
            assertTimeoutPreemptively(
                Duration.ofSeconds(FAIL_AFTER_SECONDS),
                Executable {
                    mockMvc
                        .patch("$base/$tenant") {
                            contentType = MediaType.APPLICATION_JSON
                            content = amendBody(tenantCode = renamed, packCode = second)
                            with(authentication(platformToken(other)))
                        }.andExpect {
                            status { isForbidden() }
                            jsonPath("$.code") {
                                value(RegulatoryBindingErrors.BINDING_PACK_CHANGE_NOT_REQUESTER)
                            }
                        }
                },
            )

            assertEquals(tenantCodeBefore, tenantCodeOf(tenant), "the refused amend wrote nothing")
            assertEquals(
                1,
                dsl.fetchCount(
                    AUDIT_EVENT,
                    AUDIT_EVENT.ORGANISATION_ID
                        .eq(tenant)
                        .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                        .and(
                            AUDIT_EVENT.REASON.eq(
                                RegulatoryBindingErrors.BINDING_PACK_CHANGE_NOT_REQUESTER,
                            ),
                        ),
                ),
                "the refusal is recorded DENIED and survives the 403",
            )
        }

        /** Creates a draft as [maker] and answers its id, read from the `Location` header. */
        private fun createDraft(
            maker: UUID,
            countryCode: String,
            packCode: String?,
        ): UUID {
            val response =
                create(maker, countryCode, packCode)
                    .andExpect { status { isCreated() } }
                    .andReturn()
                    .response
            val location = assertNotNull(response.getHeader("Location"), "the draft is located")
            return UUID.fromString(location.substringAfterLast('/'))
        }

        private fun create(
            maker: UUID,
            countryCode: String,
            packCode: String?,
        ) = mockMvc.post(ApiPaths.PLATFORM_TENANTS) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = createBody(countryCode, packCode)
            with(authentication(platformToken(maker)))
        }

        private fun createBody(
            countryCode: String,
            packCode: String?,
        ): String {
            val code = "pack-${uuidV7().toString().takeLast(TENANT_CODE_SUFFIX)}"
            val pack = packCode?.let { "\"regulatory_pack_code\": \"$it\"," }.orEmpty()
            return """
                {
                  "tenant_code": "$code",
                  "display_name": "Pack Tenant",
                  "country_code": "$countryCode",
                  $pack
                  "base_currency_code": "KES",
                  "timezone": "Africa/Nairobi",
                  "admin": {
                    "email": "$code@pack.test",
                    "username": "$code-admin",
                    "display_name": "Pack Admin",
                    "phone_e164": "+254700000000",
                    "send_application_invite": false
                  }
                }
                """.trimIndent()
        }

        private fun amendBody(
            tenantCode: String,
            packCode: String,
        ): String =
            """
            {
              "tenant_code": "$tenantCode",
              "display_name": "Pack Tenant",
              "country_code": "$PACK_CHANGE_MARKET",
              "base_currency_code": "KES",
              "timezone": "Africa/Nairobi",
              "regulatory_pack_code": "$packCode"
            }
            """.trimIndent()

        private fun tenantCodeOf(tenant: UUID): String? =
            dsl
                .select(ORGANISATION.TENANT_CODE)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(tenant))
                .fetchOne(ORGANISATION.TENANT_CODE)

        /** A platform person holding the platform super-admin grant and the draft authorities. */
        private fun platformOperator(): UUID =
            fixture.createPlatformOperator("pack-api-${uuidV7()}")

        private fun platformToken(userId: UUID) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = userId,
                    keycloakSubject = "user-$userId",
                    organisationId = PlatformOrganisation.ID,
                    membershipId = uuidV7(),
                    email = "user@pack-api.test",
                    fullName = "Pack API User",
                    permissions = DRAFT_AUTHORITIES,
                ),
            )

        private companion object {
            val base: String = ApiPaths.PLATFORM_TENANTS
            const val KENYA_PACK = "KE-SASRA-NWDT"
            const val TANZANIA_PACK = "TZ-TCDC-TIER3A"
            const val UNDEPLOYED_MARKET = "XW"
            const val PACK_CHANGE_MARKET = "XO"
            const val TENANT_CODE_SUFFIX = 12
            const val FAIL_AFTER_SECONDS = 30L
            val DRAFT_AUTHORITIES =
                setOf(
                    "tenant.create",
                    "tenant.view",
                    "tenant.update_draft",
                    "tenant.submit_for_approval",
                )
        }
    }
