package com.finaxis.platform.iam.adapter.inbound.web

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.ResourceNotFoundException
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
import com.finaxis.platform.iam.adapter.inbound.web.dto.InviteUserRequest
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.iam.application.query.IamQueryService
import com.finaxis.platform.iam.application.query.UserInTenantDetail
import com.finaxis.platform.iam.application.query.UserInTenantFilter
import com.finaxis.platform.iam.application.query.UserInTenantSummary
import com.finaxis.platform.lifecycle.application.MembershipType
import com.finaxis.platform.lifecycle.application.UserInvitationResult
import com.finaxis.platform.lifecycle.application.UserProvisioningService
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleState
import com.finaxis.platform.lifecycle.domain.UserLifecycleState
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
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
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

private const val MODULITH_RUNTIME_AUTO_CONFIGURATION =
    "org.springframework.modulith.runtime.autoconfigure." +
        "SpringModulithRuntimeAutoConfiguration"
private const val EXCLUDE_MODULITH_RUNTIME =
    "spring.autoconfigure.exclude=$MODULITH_RUNTIME_AUTO_CONFIGURATION"

@WebMvcTest(
    controllers = [TenantUserController::class],
    properties = [EXCLUDE_MODULITH_RUNTIME],
    useDefaultFilters = false,
)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    TenantUserControllerTests.TestSecurityConfiguration::class,
    TenantUserController::class,
)
@MockitoBean(types = [IamQueryService::class])
@MockitoBean(types = [UserProvisioningService::class])
class TenantUserControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        private val iamQueryService: IamQueryService,
        private val userProvisioningService: UserProvisioningService,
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

        @Test
        fun `read routes enforce authentication and permission`() {
            val tenantId = uuidV7()
            val userId = uuidV7()
            val routes =
                listOf(
                    ApiPaths.TENANT_USERS,
                    "${ApiPaths.TENANT_USERS}/$userId",
                )

            routes.forEach { path ->
                mockMvc
                    .get(path)
                    .andExpect { status { isUnauthorized() } }
                mockMvc
                    .get(path) {
                        with(authentication(tenantToken(emptySet(), tenantId)))
                    }.andExpect {
                        status { isForbidden() }
                    }
            }
        }

        @Test
        fun `searchUsers returns tenant scoped paginated users`() {
            val tenantId = uuidV7()
            val userId = uuidV7()
            whenever(iamQueryService.searchUsers(eq(tenantId), any(), any())).thenReturn(
                apiPageOf(
                    listOf(userSummary(userId)),
                    number = 1,
                    size = 10,
                    totalItems = 11,
                ),
            )

            mockMvc
                .get(ApiPaths.TENANT_USERS) {
                    param("q", "admin")
                    param("user_status", "ACTIVE")
                    param("membership_status", "ACTIVE")
                    param("page", "1")
                    param("size", "10")
                    with(authentication(tenantToken(setOf("user.view"), tenantId)))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].id") { value(userId.toString()) }
                    jsonPath("$.page.number") { value(1) }
                }
        }

        @Test
        fun `searchUsers passes sort_by and sort_dir to the query`() {
            val tenantId = uuidV7()
            whenever(iamQueryService.searchUsers(eq(tenantId), any(), any())).thenReturn(
                apiPageOf(emptyList(), number = 0, size = 25, totalItems = 0),
            )

            mockMvc
                .get(ApiPaths.TENANT_USERS) {
                    param("sort_by", "displayName")
                    param("sort_dir", "desc")
                    with(authentication(tenantToken(setOf("user.view"), tenantId)))
                }.andExpect {
                    status { isOk() }
                }

            val filterCaptor = argumentCaptor<UserInTenantFilter>()
            verify(iamQueryService).searchUsers(eq(tenantId), filterCaptor.capture(), any())
            kotlin.test.assertEquals("displayName", filterCaptor.firstValue.sortBy)
            kotlin.test.assertEquals("desc", filterCaptor.firstValue.sortDir)
        }

        @Test
        fun `inviteUser creates invitation and returns user location`() {
            val tenantId = uuidV7()
            val userId = uuidV7()
            val membershipId = uuidV7()
            val callerId = uuidV7()
            whenever(userProvisioningService.inviteUser(any())).thenReturn(
                UserInvitationResult(
                    userId,
                    membershipId,
                    UserLifecycleState.INVITED,
                    MembershipLifecycleState.PENDING_APPROVAL,
                ),
            )

            mockMvc
                .post(ApiPaths.TENANT_USERS) {
                    contentType = MediaType.APPLICATION_JSON
                    content = apiJsonCodec.mapper.writeValueAsString(inviteRequest())
                    with(authentication(tenantToken(setOf("user.invite"), tenantId, callerId)))
                }.andExpect {
                    status { isCreated() }
                    header { string("Location", "${ApiPaths.TENANT_USERS}/$userId") }
                    jsonPath("$.membership_id") { value(membershipId.toString()) }
                }

            verify(userProvisioningService).inviteUser(
                argThat { organisationId == tenantId && invitedBy == callerId },
            )
        }

        @Test
        fun `tenant mutation routes enforce authentication and permission`() {
            val tenantId = uuidV7()
            tenantMutationRoutes().forEach { (method, path, permission) ->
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
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload)
                            .with(authentication(tenantToken(emptySet(), tenantId))),
                    ).andExpect(status().isForbidden)
                kotlin.test.assertTrue(permission.isNotBlank())
            }
        }

        @Test
        fun `inviteUser rejects invalid email before invoking the service`() {
            val tenantId = uuidV7()

            mockMvc
                .post(ApiPaths.TENANT_USERS) {
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"email":"invalid","username":"admin","display_name":"Admin", "membership_type":"ADMIN"}"""
                    with(authentication(tenantToken(setOf("user.invite"), tenantId)))
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("validation_failed") }
                }
        }

        @Test
        fun `inviteUser rejects a branch scope role without a branch before the service`() {
            val tenantId = uuidV7()

            mockMvc
                .post(ApiPaths.TENANT_USERS) {
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"email":"a@tenant.test","username":"admin","display_name":"Admin",""" +
                        """"membership_type":"ADMIN","role_assignments":""" +
                        """[{"role_id":"${uuidV7()}","scope_type":"BRANCH"}]}"""
                    with(authentication(tenantToken(setOf("user.invite"), tenantId)))
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("validation_failed") }
                    jsonPath("$.violations[0].field") { value("role_assignments[0].branch_id") }
                }

            verify(userProvisioningService, never()).inviteUser(any())
        }

        @Test
        fun `inviteUser state conflicts are 409 problems with code detail and request id`() {
            val tenantId = uuidV7()
            val detail = "This user already has a membership in the selected organisation."
            whenever(userProvisioningService.inviteUser(any()))
                .thenThrow(ConflictException(safeDetail = detail))

            mockMvc
                .post(ApiPaths.TENANT_USERS) {
                    contentType = MediaType.APPLICATION_JSON
                    content = apiJsonCodec.mapper.writeValueAsString(inviteRequest())
                    with(authentication(tenantToken(setOf("user.invite"), tenantId)))
                }.andExpect {
                    status { isConflict() }
                    content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
                    jsonPath("$.code") { value("conflict") }
                    jsonPath("$.detail") { value(detail) }
                    jsonPath("$.status") { value(409) }
                    jsonPath("$.request_id") { isNotEmpty() }
                }
        }

        @Test
        fun `inviteUser bad references are 422 problems and a bad shape is a 400 problem`() {
            val tenantId = uuidV7()
            val reference =
                "A role in the request was not found or is not active in the organisation."
            whenever(userProvisioningService.inviteUser(any()))
                .thenThrow(InvalidOperationException(safeDetail = reference))
                .thenThrow(
                    InvalidRequestException(
                        "validation_failed",
                        "At least one role assignment is required.",
                    ),
                )

            mockMvc
                .post(ApiPaths.TENANT_USERS) {
                    contentType = MediaType.APPLICATION_JSON
                    content = apiJsonCodec.mapper.writeValueAsString(inviteRequest())
                    with(authentication(tenantToken(setOf("user.invite"), tenantId)))
                }.andExpect {
                    status { isUnprocessableContent() }
                    content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
                    jsonPath("$.code") { value("invalid_operation") }
                    jsonPath("$.detail") { value(reference) }
                    jsonPath("$.request_id") { isNotEmpty() }
                }
            mockMvc
                .post(ApiPaths.TENANT_USERS) {
                    contentType = MediaType.APPLICATION_JSON
                    content = apiJsonCodec.mapper.writeValueAsString(inviteRequest())
                    with(authentication(tenantToken(setOf("user.invite"), tenantId)))
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("validation_failed") }
                    jsonPath("$.detail") { value("At least one role assignment is required.") }
                    jsonPath("$.request_id") { isNotEmpty() }
                }
        }

        @Test
        fun `getUser returns safe 404 for cross tenant user`() {
            val tenantId = uuidV7()
            val userId = uuidV7()
            whenever(iamQueryService.getUserInTenant(eq(tenantId), eq(userId), any())).thenThrow(
                ResourceNotFoundException(safeDetail = "User not found: $userId"),
            )

            mockMvc
                .get("${ApiPaths.TENANT_USERS}/$userId") {
                    with(authentication(tenantToken(setOf("user.view"), tenantId)))
                }.andExpect {
                    status { isNotFound() }
                    jsonPath("$.code") { value("resource_not_found") }
                }
        }

        @Test
        fun `getUser returns user detail`() {
            val tenantId = uuidV7()
            val userId = uuidV7()
            whenever(iamQueryService.getUserInTenant(eq(tenantId), eq(userId), any())).thenReturn(
                userDetail(userId),
            )

            mockMvc
                .get("${ApiPaths.TENANT_USERS}/$userId") {
                    with(authentication(tenantToken(setOf("user.view"), tenantId)))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.email") { value("admin@tenant.test") }
                }
        }

        private fun tenantMutationRoutes() =
            listOf(
                Triple(HttpMethod.POST, ApiPaths.TENANT_USERS, "user.invite"),
            )

        private fun tenantMutationPayload(path: String): String =
            when (path) {
                ApiPaths.TENANT_USERS -> apiJsonCodec.mapper.writeValueAsString(inviteRequest())
                else -> ""
            }

        private fun inviteRequest() =
            InviteUserRequest(
                email = "admin@tenant.test",
                username = "admin",
                displayName = "Tenant Administrator",
                membershipType = MembershipType.ADMIN,
            )

        private fun userSummary(userId: UUID) =
            UserInTenantSummary(
                userId,
                "admin",
                "admin@tenant.test",
                "Tenant Administrator",
                "ACTIVE",
                "ACTIVE",
                uuidV7(),
                "STAFF",
                java.time.Instant.parse("2026-01-01T00:00:00Z"),
                java.time.Instant.parse("2026-01-02T00:00:00Z"),
            )

        private fun userDetail(userId: UUID) =
            UserInTenantDetail(
                userId,
                "admin",
                "admin@tenant.test",
                "Tenant Administrator",
                "ACTIVE",
                "ACTIVE",
                uuidV7(),
                "STAFF",
                java.time.Instant.parse("2026-01-01T00:00:00Z"),
                java.time.Instant.parse("2026-01-02T00:00:00Z"),
            )

        private fun tenantToken(
            permissions: Set<String>,
            tenantId: UUID,
            userId: UUID = uuidV7(),
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = userId,
                keycloakSubject = "tenant-user",
                organisationId = tenantId,
                membershipId = uuidV7(),
                branchId = null,
                email = "admin@tenant.test",
                fullName = "Tenant Administrator",
                permissions = permissions,
            ),
        )
    }
