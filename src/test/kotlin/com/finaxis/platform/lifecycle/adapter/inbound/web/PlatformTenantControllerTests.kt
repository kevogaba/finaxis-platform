package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiExceptionHandler
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.ApiProblemWriter
import com.finaxis.platform.common.web.api.WebJsonConfiguration
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.idempotency.IdempotencyProperties
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.common.web.versioning.ApiVersioningConfiguration
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.AmendInitialAdminDto
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.AmendTenantDraftRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.CreateTenantDraftRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.DeprovisionTenantRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.InitialAdminDto
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.ReactivateTenantRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.RejectTenantRequest
import com.finaxis.platform.lifecycle.adapter.inbound.web.dto.SuspendTenantRequest
import com.finaxis.platform.lifecycle.application.AmendOrganisationDraftCommand
import com.finaxis.platform.lifecycle.application.ApproveOrganisationProvisioningCommand
import com.finaxis.platform.lifecycle.application.DeprovisionOrganisationCommand
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapFailureCode
import com.finaxis.platform.lifecycle.application.LifecycleErrorCodes
import com.finaxis.platform.lifecycle.application.OrganisationDraftResult
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.ReactivateOrganisationCommand
import com.finaxis.platform.lifecycle.application.Reason
import com.finaxis.platform.lifecycle.application.SuspendOrganisationCommand
import com.finaxis.platform.lifecycle.application.query.FoundationQueryService
import com.finaxis.platform.lifecycle.application.query.TenantDetail
import com.finaxis.platform.lifecycle.application.query.TenantSummary
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Suppress("LargeClass") // One endpoint-per-test suite for one controller; splitting buys nothing.
@WebMvcTest(controllers = [PlatformTenantController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    PlatformTenantControllerTests.TestSecurityConfiguration::class,
    PlatformTenantController::class,
)
class PlatformTenantControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
    ) {
        @org.springframework.boot.test.context.TestConfiguration
        @org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
        class TestSecurityConfiguration {
            @org.springframework.context.annotation.Bean
            fun testSecurityFilterChain(
                http: org.springframework.security.config.annotation.web.builders.HttpSecurity,
            ): org.springframework.security.web.SecurityFilterChain =
                http
                    .csrf { it.disable() }
                    .authorizeHttpRequests { it.anyRequest().authenticated() }
                    .exceptionHandling {
                        it.authenticationEntryPoint(
                            org.springframework.security.web.authentication.HttpStatusEntryPoint(
                                org.springframework.http.HttpStatus.UNAUTHORIZED,
                            ),
                        )
                    }.build()

            @org.springframework.context.annotation.Bean
            fun idempotencyKeyFilter(
                problemFactory: ApiProblemFactory,
                jsonCodec: ApiJsonCodec,
            ): org.springframework.boot.web.servlet.FilterRegistrationBean<IdempotencyKeyFilter> =
                org.springframework.boot.web.servlet.FilterRegistrationBean(
                    IdempotencyKeyFilter(
                        IdempotencyProperties(),
                        ApiProblemWriter(problemFactory, jsonCodec),
                    ),
                )
        }

        @MockitoBean
        private lateinit var organisationProvisioningService: OrganisationProvisioningService

        @MockitoBean
        private lateinit var foundationQueryService: FoundationQueryService

        @Test
        fun `createDraft succeeds with reserved platform context`() {
            val orgId = uuidV7()
            whenever(organisationProvisioningService.createDraft(any()))
                .thenReturn(OrganisationDraftResult(orgId, OrganisationLifecycleState.DRAFT))

            val request =
                CreateTenantDraftRequest(
                    regulatoryPackCode = TestRegulatoryPacks.KENYA,
                    tenantCode = "acme-test",
                    displayName = "Acme Test",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    admin =
                        InitialAdminDto(
                            email = "admin@acme.test",
                            username = "admin",
                            displayName = "Initial Admin",
                            phoneE164 = "+254700000000",
                        ),
                )

            val idempotencyKey = UUID.randomUUID().toString()

            com.finaxis.platform.common.context.RequestContexts.with(
                com.finaxis.platform.common.context.RequestContext(
                    tenant =
                        com.finaxis.platform.common.context.TenantContext(
                            PlatformOrganisation.ID,
                        ),
                ),
            ) {
                mockMvc
                    .post(ApiPaths.PLATFORM_TENANTS) {
                        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                        contentType = MediaType.APPLICATION_JSON
                        content = apiJsonCodec.mapper.writeValueAsString(request)
                        with(authentication(platformToken(setOf("tenant.create"))))
                    }.andExpect {
                        status { isCreated() }
                        header { string("Location", "${ApiPaths.PLATFORM_TENANTS}/$orgId") }
                        jsonPath("$.organisation_id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("DRAFT") }
                    }
            }
        }

        @Test
        fun `createDraft rejects non-platform tenant context`() {
            val request =
                CreateTenantDraftRequest(
                    regulatoryPackCode = TestRegulatoryPacks.KENYA,
                    tenantCode = "acme-test",
                    displayName = "Acme Test",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    admin =
                        InitialAdminDto(
                            email = "admin@acme.test",
                            username = "admin",
                            displayName = "Initial Admin",
                            phoneE164 = "+254700000000",
                        ),
                )

            com.finaxis.platform.common.context.RequestContexts.with(
                com.finaxis.platform.common.context.RequestContext(
                    tenant =
                        com.finaxis.platform.common.context
                            .TenantContext(uuidV7()),
                ),
            ) {
                mockMvc
                    .post(ApiPaths.PLATFORM_TENANTS) {
                        contentType = MediaType.APPLICATION_JSON
                        content = apiJsonCodec.mapper.writeValueAsString(request)
                        with(authentication(tenantToken(setOf("tenant.create"))))
                    }.andExpect {
                        status { isForbidden() }
                        jsonPath("$.code") { value("platform_context_required") }
                        jsonPath("$.detail") {
                            value(
                                "Reserved platform organisation context is " +
                                    "required for this route.",
                            )
                        }
                    }
            }
        }

        @Test
        fun `getTenant returns tenant detail response`() {
            val orgId = uuidV7()
            val detail =
                TenantDetail(
                    id = orgId,
                    tenantCode = "acme-test",
                    displayName = "Acme Test",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    status = "ACTIVE",
                    statusReason = null,
                    createdAt = Instant.parse("2026-07-18T10:00:00Z"),
                    updatedAt = Instant.parse("2026-07-18T10:00:00Z"),
                    legalName = "Acme Test Legal Ltd",
                    registrationNumber = "REG-ACME-TEST",
                )
            whenever(foundationQueryService.getTenant(eq(orgId), any())).thenReturn(detail)

            mockMvc
                .get("${ApiPaths.PLATFORM_TENANTS}/$orgId") {
                    with(authentication(platformToken(setOf("tenant.view"))))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.id") { value(orgId.toString()) }
                    jsonPath("$.tenant_code") { value("acme-test") }
                    jsonPath("$.status") { value("ACTIVE") }
                    jsonPath("$.legal_name") { value("Acme Test Legal Ltd") }
                    jsonPath("$.registration_number") { value("REG-ACME-TEST") }
                }
        }

        @Test
        fun `amendDraft keeps an absent legal identity, clears on null and sets a value`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "DRAFT")
            withPlatformContext {
                listOf(
                    emptyMap(),
                    mapOf("legal_name" to null, "registration_number" to null),
                    mapOf("legal_name" to "Acme Legal Ltd", "registration_number" to "REG-ACME-1"),
                ).forEach { legalIdentity ->
                    mockMvc
                        .patch("${ApiPaths.PLATFORM_TENANTS}/$orgId") {
                            contentType = MediaType.APPLICATION_JSON
                            content =
                                apiJsonCodec.mapper.writeValueAsString(
                                    amendBody() + legalIdentity,
                                )
                            with(authentication(platformToken(setOf("tenant.update_draft"))))
                        }.andExpect { status { isOk() } }
                }
            }

            val captor = argumentCaptor<AmendOrganisationDraftCommand>()
            verify(organisationProvisioningService, times(3)).amendDraft(captor.capture())
            assertEquals(
                listOf(false to null, true to null, true to "Acme Legal Ltd"),
                captor.allValues.map { it.changesLegalName to it.legalName },
            )
            assertEquals(
                listOf(false to null, true to null, true to "REG-ACME-1"),
                captor.allValues.map { it.changesRegistrationNumber to it.registrationNumber },
            )
        }

        private fun amendAdminDto() =
            AmendInitialAdminDto(
                email = "admin@acme.test",
                username = "admin",
                displayName = "Initial Admin",
                phoneE164 = "+254700000000",
                sendApplicationInvite = false,
            )

        private fun amendBody(): Map<String, Any?> =
            mapOf(
                "tenant_code" to "acme-test",
                "display_name" to "Acme Test Updated",
                "country_code" to "KE",
                "base_currency_code" to "KES",
                "timezone" to "Africa/Nairobi",
                "admin" to
                    mapOf(
                        "email" to "admin@acme.test",
                        "username" to "admin",
                        "display_name" to "Initial Admin",
                        "phone_e164" to "+254700000000",
                        "send_application_invite" to false,
                    ),
            )

        @Test
        fun `searchTenants returns a bounded page`() {
            val tenantId = uuidV7()
            val requesterId = uuidV7()
            whenever(foundationQueryService.searchTenants(any(), any())).thenReturn(
                apiPageOf(
                    listOf(
                        TenantSummary(
                            tenantId,
                            "acme-test",
                            "Acme Test",
                            "KE",
                            "ACTIVE",
                            Instant.parse("2026-07-18T10:00:00Z"),
                            "KES",
                            "Africa/Nairobi",
                            "COMPLETED",
                            3,
                            null,
                            requestedBy = ActorRef(requesterId, "Rae Requester", false),
                        ),
                    ),
                    number = 2,
                    size = 20,
                    totalItems = 41,
                ),
            )

            mockMvc
                .get(ApiPaths.PLATFORM_TENANTS) {
                    param("page", "2")
                    param("size", "20")
                    param("q", "acme")
                    with(authentication(platformToken(setOf("tenant.view"))))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(tenantId.toString()) }
                    jsonPath("$.items[0].base_currency_code") { value("KES") }
                    jsonPath("$.items[0].timezone") { value("Africa/Nairobi") }
                    jsonPath("$.items[0].bootstrap_status") { value("COMPLETED") }
                    jsonPath("$.items[0].active_branch_count") { value(3) }
                    jsonPath("$.items[0].active_user_count") { isEmpty() }
                    jsonPath("$.items[0].requested_by.id") { value(requesterId.toString()) }
                    jsonPath("$.items[0].requested_by.display_name") { value("Rae Requester") }
                    jsonPath("$.items[0].submitted_by") { isEmpty() }
                    jsonPath("$.page.number") { value(2) }
                    jsonPath("$.page.size") { value(20) }
                }
        }

        @Test
        fun `amendDraft returns updated tenant detail`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "DRAFT")
            val request =
                AmendTenantDraftRequest(
                    tenantCode = "acme-test",
                    displayName = "Acme Test Updated",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    admin = amendAdminDto(),
                )

            withPlatformContext {
                mockMvc
                    .patch("${ApiPaths.PLATFORM_TENANTS}/$orgId") {
                        contentType = MediaType.APPLICATION_JSON
                        content = apiJsonCodec.mapper.writeValueAsString(request)
                        with(authentication(platformToken(setOf("tenant.update_draft"))))
                    }.andExpect {
                        status { isOk() }
                        jsonPath("$.id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("DRAFT") }
                    }
            }

            verify(organisationProvisioningService).amendDraft(any())
        }

        @Test
        fun `a tenant code already in use is a 409 problem on create and on amend`() {
            val detail = "A tenant with that tenant code already exists."
            whenever(organisationProvisioningService.createDraft(any()))
                .thenThrow(ConflictException(safeDetail = detail))
            doThrow(ConflictException(safeDetail = detail))
                .whenever(organisationProvisioningService)
                .amendDraft(any())
            val admin =
                InitialAdminDto(
                    email = "admin@acme.test",
                    username = "admin",
                    displayName = "Initial Admin",
                    phoneE164 = "+254700000000",
                )
            val create =
                CreateTenantDraftRequest(
                    regulatoryPackCode = TestRegulatoryPacks.KENYA,
                    tenantCode = "acme-test",
                    displayName = "Acme Test",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    admin = admin,
                )
            val amend =
                AmendTenantDraftRequest(
                    tenantCode = "acme-test",
                    displayName = "Acme Test",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    admin = amendAdminDto(),
                )

            withPlatformContext {
                mockMvc
                    .post(ApiPaths.PLATFORM_TENANTS) {
                        contentType = MediaType.APPLICATION_JSON
                        content = apiJsonCodec.mapper.writeValueAsString(create)
                        with(authentication(platformToken(setOf("tenant.create"))))
                    }.andExpect {
                        status { isConflict() }
                        content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
                        jsonPath("$.code") { value("conflict") }
                        jsonPath("$.detail") { value(detail) }
                        jsonPath("$.request_id") { isNotEmpty() }
                    }
                mockMvc
                    .patch("${ApiPaths.PLATFORM_TENANTS}/${uuidV7()}") {
                        contentType = MediaType.APPLICATION_JSON
                        content = apiJsonCodec.mapper.writeValueAsString(amend)
                        with(authentication(platformToken(setOf("tenant.update_draft"))))
                    }.andExpect {
                        status { isConflict() }
                        jsonPath("$.code") { value("conflict") }
                        jsonPath("$.detail") { value(detail) }
                        jsonPath("$.request_id") { isNotEmpty() }
                    }
            }
        }

        @Test
        fun `submit returns updated tenant detail`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "PENDING_APPROVAL")

            withPlatformContext {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/submit") {
                        with(
                            authentication(
                                platformToken(setOf("tenant.submit_for_approval")),
                            ),
                        )
                    }.andExpect {
                        status { isOk() }
                        jsonPath("$.id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("PENDING_APPROVAL") }
                    }
            }

            verify(organisationProvisioningService).submitForApproval(any())
        }

        @Test
        fun `approve returns accepted status`() {
            val orgId = uuidV7()
            val detail =
                TenantDetail(
                    id = orgId,
                    tenantCode = "acme-test",
                    displayName = "Acme Test",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    status = "PROVISIONING",
                    statusReason = null,
                    createdAt = Instant.parse("2026-07-18T10:00:00Z"),
                    updatedAt = Instant.parse("2026-07-18T10:00:00Z"),
                )
            whenever(foundationQueryService.getTenant(eq(orgId), any())).thenReturn(detail)

            com.finaxis.platform.common.context.RequestContexts.with(
                com.finaxis.platform.common.context.RequestContext(
                    tenant =
                        com.finaxis.platform.common.context.TenantContext(
                            PlatformOrganisation.ID,
                        ),
                ),
            ) {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/approve") {
                        with(authentication(platformToken(setOf("tenant.approve"))))
                    }.andExpect {
                        status { isAccepted() }
                        jsonPath("$.id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("PROVISIONING") }
                    }
            }
        }

        @Test
        fun `approve passes an optional decision remark to the command`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "PROVISIONING")

            withPlatformContext {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/approve") {
                        contentType = MediaType.APPLICATION_JSON
                        content = "{\"reason\":\"${"x".repeat(500)}\"}"
                        with(authentication(platformToken(setOf("tenant.approve"))))
                    }.andExpect { status { isAccepted() } }
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/approve") {
                        with(authentication(platformToken(setOf("tenant.approve"))))
                    }.andExpect { status { isAccepted() } }
            }

            verify(organisationProvisioningService).approveProvisioning(
                argThat<ApproveOrganisationProvisioningCommand> {
                    reason?.value ==
                        "x".repeat(
                            500,
                        )
                },
            )
            verify(organisationProvisioningService).approveProvisioning(
                argThat<ApproveOrganisationProvisioningCommand> { reason == null },
            )
        }

        @Test
        fun `approve rejects a remark over 500 characters before the service`() {
            val orgId = uuidV7()

            withPlatformContext {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/approve") {
                        contentType = MediaType.APPLICATION_JSON
                        content = "{\"reason\":\"${"x".repeat(501)}\"}"
                        with(authentication(platformToken(setOf("tenant.approve"))))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("validation_failed") }
                    }
            }

            verify(organisationProvisioningService, never()).approveProvisioning(any())
        }

        @Test
        fun `tenant maker cannot approve while distinct checker succeeds`() {
            val orgId = uuidV7()
            val makerId = uuidV7()
            val checkerId = uuidV7()
            stubTenantDetail(orgId, "PROVISIONING")
            doAnswer { invocation ->
                val command = invocation.getArgument<ApproveOrganisationProvisioningCommand>(0)
                if (command.actorId == makerId) {
                    throw ForbiddenOperationException(
                        LifecycleErrorCodes.APPROVER_IS_TENANT_MAKER,
                        LifecycleErrorCodes.APPROVER_IS_TENANT_MAKER_DETAIL,
                    )
                }
                Unit
            }.whenever(organisationProvisioningService).approveProvisioning(any())

            withPlatformContext {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/approve") {
                        with(authentication(platformToken(setOf("tenant.approve"), makerId)))
                    }.andExpect {
                        status { isForbidden() }
                        jsonPath("$.code") { value("lifecycle.approver_is_tenant_maker") }
                        jsonPath("$.detail") {
                            value("The checker cannot be the tenant's requester or submitter.")
                        }
                    }

                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/approve") {
                        with(authentication(platformToken(setOf("tenant.approve"), checkerId)))
                    }.andExpect {
                        status { isAccepted() }
                        jsonPath("$.id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("PROVISIONING") }
                    }
            }
        }

        @Test
        fun `suspend returns updated tenant detail`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "SUSPENDED")

            withPlatformContext {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/suspend") {
                        contentType = MediaType.APPLICATION_JSON
                        content =
                            apiJsonCodec.mapper.writeValueAsString(
                                SuspendTenantRequest(reason = "Regulatory review"),
                            )
                        with(authentication(platformToken(setOf("tenant.suspend"))))
                    }.andExpect {
                        status { isOk() }
                        jsonPath("$.id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("SUSPENDED") }
                    }
            }

            verify(organisationProvisioningService).suspend(any())
        }

        @Test
        fun `suspend, reactivate and deprovision hand the service the authenticated actor`() {
            val orgId = uuidV7()
            val actor = uuidV7()
            stubTenantDetail(orgId, "ACTIVE")
            val reason = "{\"reason\":\"Regulatory review\"}"

            withPlatformContext {
                listOf(
                    "suspend" to "tenant.suspend",
                    "reactivate" to "tenant.reactivate",
                    "deprovision" to "tenant.deprovision",
                ).forEach { (action, permission) ->
                    mockMvc
                        .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/$action") {
                            contentType = MediaType.APPLICATION_JSON
                            content = reason
                            with(authentication(platformToken(setOf(permission), actor)))
                        }.andExpect { status { isOk() } }
                }
            }

            val suspend = org.mockito.kotlin.argumentCaptor<SuspendOrganisationCommand>()
            verify(organisationProvisioningService).suspend(suspend.capture())
            assertEquals(actor, suspend.firstValue.actorId)
            val reactivate = org.mockito.kotlin.argumentCaptor<ReactivateOrganisationCommand>()
            verify(organisationProvisioningService).reactivate(reactivate.capture())
            assertEquals(actor, reactivate.firstValue.actorId)
            val deprovision = org.mockito.kotlin.argumentCaptor<DeprovisionOrganisationCommand>()
            verify(organisationProvisioningService).deprovision(deprovision.capture())
            assertEquals(actor, deprovision.firstValue.actorId)
            // Every response is read back through the gated detail, never a permission-free one.
            verify(foundationQueryService, org.mockito.kotlin.times(3)).getTenant(eq(orgId), any())
        }

        @Test
        fun `the tenant detail carries the bootstrap status folded into the gated read`() {
            val orgId = uuidV7()
            whenever(foundationQueryService.getTenant(eq(orgId), any())).thenReturn(
                TenantDetail(
                    id = orgId,
                    tenantCode = "acme-test",
                    displayName = "Acme Test",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    status = "ACTIVE",
                    statusReason = null,
                    createdAt = Instant.parse("2026-07-18T10:00:00Z"),
                    updatedAt = Instant.parse("2026-07-18T10:00:00Z"),
                    bootstrapStatus = "FAILED",
                    bootstrapFailureCode =
                        InitialAdministratorBootstrapFailureCode.IDENTITY_PROVIDER_FAILED,
                ),
            )

            withPlatformContext {
                mockMvc
                    .get("${ApiPaths.PLATFORM_TENANTS}/$orgId") {
                        with(authentication(platformToken(setOf("tenant.view"))))
                    }.andExpect {
                        status { isOk() }
                        jsonPath("$.bootstrap_status") { value("FAILED") }
                        jsonPath("$.bootstrap_failure_code") { value("IDENTITY_PROVIDER_FAILED") }
                    }
            }
        }

        @Test
        fun `reactivate returns updated tenant detail`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "ACTIVE")

            withPlatformContext {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/reactivate") {
                        contentType = MediaType.APPLICATION_JSON
                        content =
                            apiJsonCodec.mapper.writeValueAsString(
                                ReactivateTenantRequest(reason = "Review completed"),
                            )
                        with(authentication(platformToken(setOf("tenant.reactivate"))))
                    }.andExpect {
                        status { isOk() }
                        jsonPath("$.id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("ACTIVE") }
                    }
            }

            verify(organisationProvisioningService).reactivate(any())
        }

        @Test
        fun `reactivate rejects a reason over 500 characters before the service`() {
            val orgId = uuidV7()

            // 1001 characters used to reach organisation.status_reason VARCHAR(1000) and surface
            // as a 500; 501 was stored and echoed.
            listOf(501, 1001).forEach { length ->
                withPlatformContext {
                    reactivateTenant(orgId, "{\"reason\":\"${"x".repeat(length)}\"}")
                        .andExpect {
                            status { isBadRequest() }
                            jsonPath("$.code") { value("validation_failed") }
                        }
                }
            }

            verify(organisationProvisioningService, never()).reactivate(any())
        }

        @Test
        fun `reactivate validates the body before the permission is evaluated`() {
            val orgId = uuidV7()

            withPlatformContext {
                reactivateTenant(
                    orgId,
                    "{\"reason\":\"${"x".repeat(501)}\"}",
                    permissions = setOf("tenant.view"),
                ).andExpect { status { isBadRequest() } }
            }
        }

        @Test
        fun `reactivate accepts 500 characters, no body, an empty object and a blank reason`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "ACTIVE")
            val bodies =
                listOf(
                    "{\"reason\":\"${"x".repeat(500)}\"}",
                    null,
                    "{}",
                    "{\"reason\":null}",
                    "{\"reason\":\"   \"}",
                )

            bodies.forEach { body ->
                withPlatformContext {
                    reactivateTenant(orgId, body).andExpect { status { isOk() } }
                }
            }

            verify(organisationProvisioningService, org.mockito.kotlin.times(bodies.size))
                .reactivate(any())
        }

        @Test
        fun `reactivate hands the service a trimmed reason or none for a blank one`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "ACTIVE")

            withPlatformContext {
                reactivateTenant(orgId, "{\"reason\":\"  Review done \"}")
                    .andExpect { status { isOk() } }
                reactivateTenant(orgId, "{\"reason\":\"   \"}").andExpect { status { isOk() } }
            }

            val captor = org.mockito.kotlin.argumentCaptor<ReactivateOrganisationCommand>()
            verify(organisationProvisioningService, org.mockito.kotlin.times(2))
                .reactivate(captor.capture())
            assertEquals("Review done", captor.firstValue.reason?.value)
            assertNull(captor.secondValue.reason)
        }

        private fun reactivateTenant(
            orgId: UUID,
            body: String?,
            permissions: Set<String> = setOf("tenant.reactivate"),
        ) = mockMvc.post("${ApiPaths.PLATFORM_TENANTS}/$orgId/reactivate") {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
            with(authentication(platformToken(permissions)))
        }

        @Test
        fun `deprovision returns updated tenant detail`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "DEPROVISIONED")

            withPlatformContext {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/deprovision") {
                        contentType = MediaType.APPLICATION_JSON
                        content =
                            apiJsonCodec.mapper.writeValueAsString(
                                DeprovisionTenantRequest(reason = "Tenant offboarding"),
                            )
                        with(authentication(platformToken(setOf("tenant.deprovision"))))
                    }.andExpect {
                        status { isOk() }
                        jsonPath("$.id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("DEPROVISIONED") }
                    }
            }

            verify(organisationProvisioningService).deprovision(any())
        }

        @Test
        fun `retryBootstrap returns accepted status`() {
            val orgId = uuidV7()
            stubTenantDetail(orgId, "ACTIVE")

            withPlatformContext {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/bootstrap/retry") {
                        with(authentication(platformToken(setOf("tenant.bootstrap_retry"))))
                    }.andExpect {
                        status { isAccepted() }
                        jsonPath("$.id") { value(orgId.toString()) }
                        jsonPath("$.status") { value("ACTIVE") }
                    }
            }

            verify(organisationProvisioningService).retryBootstrap(any())
        }

        @Test
        fun `reject requires reason validation`() {
            val orgId = uuidV7()

            com.finaxis.platform.common.context.RequestContexts.with(
                com.finaxis.platform.common.context.RequestContext(
                    tenant =
                        com.finaxis.platform.common.context.TenantContext(
                            PlatformOrganisation.ID,
                        ),
                ),
            ) {
                mockMvc
                    .post("${ApiPaths.PLATFORM_TENANTS}/$orgId/reject") {
                        contentType = MediaType.APPLICATION_JSON
                        content =
                            apiJsonCodec.mapper.writeValueAsString(
                                RejectTenantRequest(reason = "ab"),
                            )
                        with(authentication(platformToken(setOf("tenant.reject"))))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("validation_failed") }
                    }
            }
        }

        @Test
        fun `createDraft rejects a missing initial administrator phone`() {
            val request =
                """
                {"tenant_code":"acme-test","display_name":"Acme Test","country_code":"KE",
                 "base_currency_code":"KES","timezone":"Africa/Nairobi","admin":
                 {"email":"admin@acme.test","username":"admin","display_name":"Initial Admin"}}
                """.trimIndent()

            com.finaxis.platform.common.context.RequestContexts.with(
                com.finaxis.platform.common.context.RequestContext(
                    tenant =
                        com.finaxis.platform.common.context.TenantContext(
                            PlatformOrganisation.ID,
                        ),
                ),
            ) {
                mockMvc
                    .post(ApiPaths.PLATFORM_TENANTS) {
                        contentType = MediaType.APPLICATION_JSON
                        content = request
                        with(authentication(platformToken(setOf("tenant.create"))))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("validation_failed") }
                    }
            }
        }

        @Test
        fun `tenant mutations generate or validate idempotency keys before authentication`() {
            val tenantId = uuidV7()
            val tenantRoute = "${ApiPaths.PLATFORM_TENANTS}/$tenantId"
            val routes =
                listOf(
                    HttpMethod.POST to ApiPaths.PLATFORM_TENANTS,
                    HttpMethod.PATCH to tenantRoute,
                    HttpMethod.POST to "$tenantRoute/submit",
                    HttpMethod.POST to "$tenantRoute/approve",
                    HttpMethod.POST to "$tenantRoute/reject",
                    HttpMethod.POST to "$tenantRoute/return",
                    HttpMethod.POST to "$tenantRoute/suspend",
                    HttpMethod.POST to "$tenantRoute/reactivate",
                    HttpMethod.POST to "$tenantRoute/deprovision",
                    HttpMethod.POST to "$tenantRoute/bootstrap/retry",
                )

            routes.forEach { (method, path) ->
                val payload = tenantMutationPayload(path)
                mockMvc
                    .perform(
                        request(method, path)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload),
                    ).andExpect(status().isUnauthorized)
                mockMvc
                    .perform(
                        request(method, path)
                            .header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, "not-a-uuid")
                            .with(authentication(platformToken(emptySet()))),
                    ).andExpect(status().isBadRequest)
                    .andExpect(header().exists(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER))
                mockMvc
                    .perform(
                        request(method, path)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload)
                            .with(authentication(platformToken(emptySet()))),
                    ).andExpect(status().isForbidden)
                    .andExpect(header().exists(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER))
            }
        }

        private fun stubTenantDetail(
            orgId: UUID,
            lifecycleStatus: String,
        ) {
            whenever(foundationQueryService.getTenant(eq(orgId), any())).thenReturn(
                TenantDetail(
                    id = orgId,
                    tenantCode = "acme-test",
                    displayName = "Acme Test",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    status = lifecycleStatus,
                    statusReason = null,
                    createdAt = Instant.parse("2026-07-18T10:00:00Z"),
                    updatedAt = Instant.parse("2026-07-18T10:00:00Z"),
                ),
            )
        }

        private fun withPlatformContext(block: () -> Unit) {
            com.finaxis.platform.common.context.RequestContexts.with(
                com.finaxis.platform.common.context.RequestContext(
                    tenant =
                        com.finaxis.platform.common.context.TenantContext(
                            PlatformOrganisation.ID,
                        ),
                ),
                block,
            )
        }

        private fun tenantMutationPayload(path: String): String =
            when {
                path == ApiPaths.PLATFORM_TENANTS ||
                    path.removePrefix("${ApiPaths.PLATFORM_TENANTS}/").count { it == '/' } == 0 -> {
                    apiJsonCodec.mapper.writeValueAsString(
                        CreateTenantDraftRequest(
                            regulatoryPackCode = TestRegulatoryPacks.KENYA,
                            tenantCode = "acme-test",
                            displayName = "Acme Test",
                            countryCode = "KE",
                            baseCurrencyCode = "KES",
                            timezone = "Africa/Nairobi",
                            admin =
                                InitialAdminDto(
                                    "admin@acme.test",
                                    "admin",
                                    "Initial Admin",
                                    "+254700000000",
                                ),
                        ),
                    )
                }

                path.endsWith("/reject") ||
                    path.endsWith("/return") ||
                    path.endsWith("/suspend") ||
                    path.endsWith("/deprovision") -> {
                    "{\"reason\":\"Valid reason\"}"
                }

                path.endsWith("/reactivate") -> {
                    "{}"
                }

                else -> {
                    ""
                }
            }

        private fun platformToken(
            permissions: Set<String>,
            userId: UUID = uuidV7(),
        ): AppPrincipalAuthenticationToken =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = userId,
                    keycloakSubject = "platform-user",
                    organisationId = PlatformOrganisation.ID,
                    membershipId = uuidV7(),
                    email = "admin@platform.test",
                    fullName = "Platform Admin",
                    permissions = permissions,
                ),
            )

        private fun tenantToken(permissions: Set<String>): AppPrincipalAuthenticationToken =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = uuidV7(),
                    keycloakSubject = "tenant-user",
                    organisationId = uuidV7(),
                    membershipId = uuidV7(),
                    email = "admin@tenant.test",
                    fullName = "Tenant Admin",
                    permissions = permissions,
                ),
            )
    }
