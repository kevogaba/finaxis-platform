package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditActorType
import com.finaxis.platform.common.audit.AuditEventDetail
import com.finaxis.platform.common.audit.AuditEventFilter
import com.finaxis.platform.common.audit.AuditEventPage
import com.finaxis.platform.common.audit.AuditExport
import com.finaxis.platform.common.audit.AuditExportRequest
import com.finaxis.platform.common.audit.AuditExportRow
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditQueryService
import com.finaxis.platform.common.audit.AuditSearchParameters
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiExceptionHandler
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.WebJsonConfiguration
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.common.web.versioning.ApiVersioningConfiguration
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.security.web.SecurityFilterChain
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.web.bind.annotation.RequestParam
import java.time.Instant
import java.util.UUID
import kotlin.reflect.full.declaredFunctions
import kotlin.reflect.full.findAnnotation

@WebMvcTest(controllers = [AuditEventController::class], useDefaultFilters = false)
@AutoConfigureMockMvc
@Import(
    WebJsonConfiguration::class,
    ApiJsonCodec::class,
    ApiProblemFactory::class,
    ApiExceptionHandler::class,
    ApiVersioningConfiguration::class,
    AuditEventControllerTests.TestSecurityConfiguration::class,
    AuditEventController::class,
)
class AuditEventControllerTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
    ) {
        /** Minimal security configuration for MVC controller tests. */
        @TestConfiguration
        @EnableMethodSecurity
        class TestSecurityConfiguration {
            /** Configures an authenticated-only test filter chain. */
            @Bean
            fun testSecurityFilterChain(http: HttpSecurity): SecurityFilterChain =
                http
                    .csrf { it.disable() }
                    .authorizeHttpRequests { it.anyRequest().authenticated() }
                    .exceptionHandling {
                        it.authenticationEntryPoint(
                            org.springframework.security.web.authentication.HttpStatusEntryPoint(
                                HttpStatus.UNAUTHORIZED,
                            ),
                        )
                    }.build()
        }

        @MockitoBean
        private lateinit var auditQueryService: AuditQueryService

        @Test
        fun `search audit events filters by entity`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()
            val entityId = uuidV7()

            val capturedFilter =
                searchAndCapture(
                    tenantId,
                    callerId,
                    mapOf("entity_type" to "BRANCH", "entity_id" to entityId.toString()),
                )

            assertEquals(
                AuditEventFilter(
                    tenantId,
                    entityType = "BRANCH",
                    entityId = entityId,
                    page = 1,
                    size = 25,
                ),
                capturedFilter,
            )
        }

        @Test
        fun `search audit events filters by actor`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()
            val targetActorId = uuidV7()

            val capturedFilter =
                searchAndCapture(
                    tenantId,
                    callerId,
                    mapOf("actor_id" to targetActorId.toString()),
                )

            assertEquals(
                AuditEventFilter(tenantId, actorId = targetActorId, page = 1, size = 25),
                capturedFilter,
            )
        }

        @Test
        fun `search audit events filters by the user the events are about`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()
            val subjectUserId = uuidV7()

            val capturedFilter =
                searchAndCapture(
                    tenantId,
                    callerId,
                    mapOf("subject_user_id" to subjectUserId.toString()),
                )

            assertEquals(
                AuditEventFilter(tenantId, subjectUserId = subjectUserId, page = 1, size = 25),
                capturedFilter,
            )
        }

        @Test
        fun `search audit events filters by action and occurred date range`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()
            val occurredFrom = Instant.parse("2026-07-20T08:00:00Z")
            val occurredTo = Instant.parse("2026-07-21T08:00:00Z")

            val capturedFilter =
                searchAndCapture(
                    tenantId,
                    callerId,
                    mapOf(
                        "action" to "branch.updated",
                        "occurred_from" to occurredFrom.toString(),
                        "occurred_to" to occurredTo.toString(),
                    ),
                )

            assertEquals(
                AuditEventFilter(
                    tenantId,
                    action = "branch.updated",
                    occurredFrom = occurredFrom,
                    occurredTo = occurredTo,
                    page = 1,
                    size = 25,
                ),
                capturedFilter,
            )
        }

        @Test
        fun `search audit events maps the outcome, severity, branch, text and actor filters`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()
            val branchId = uuidV7()
            val occurredFrom = Instant.parse("2026-07-20T08:00:00Z")

            val capturedFilter =
                searchAndCapture(
                    tenantId,
                    callerId,
                    mapOf(
                        "outcome" to "denied",
                        "min_severity" to "HIGH",
                        "branch_id" to branchId.toString(),
                        "action_prefix" to "branch.",
                        "q" to "maker",
                        "occurred_from" to occurredFrom.toString(),
                        "actor_type" to "SYSTEM",
                        "actor_subject" to "kc-subject",
                        "sort_dir" to "asc",
                    ),
                )

            assertEquals(
                AuditEventFilter(
                    tenantId,
                    occurredFrom = occurredFrom,
                    outcome = AuditOutcome.DENIED,
                    minSeverity = AuditSeverity.HIGH,
                    branchId = branchId,
                    actionPrefix = "branch.",
                    q = "maker",
                    actorType = AuditActorType.SYSTEM,
                    actorSubject = "kc-subject",
                    ascending = true,
                    page = 1,
                    size = 25,
                ),
                capturedFilter,
            )
        }

        @Test
        fun `search audit events maps an exact severity`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()

            val capturedFilter = searchAndCapture(tenantId, callerId, mapOf("severity" to "low"))

            assertEquals(
                AuditEventFilter(tenantId, severity = AuditSeverity.LOW, page = 1, size = 25),
                capturedFilter,
            )
        }

        @Test
        fun `search audit events rejects a value outside its closed set with 400`() {
            val tenantId = uuidV7()

            listOf(
                "outcome",
                "severity",
                "min_severity",
                "actor_type",
                "sort_dir",
                "branch_id",
                "subject_user_id",
            ).forEach { parameter ->
                mockMvc
                    .get(ApiPaths.AUDIT_EVENTS) {
                        param(parameter, "sideways")
                        with(authentication(tenantToken(setOf("audit.view"), tenantId)))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("invalid_parameter") }
                        jsonPath("$.violations[0].field") { value(parameter) }
                    }
            }
        }

        @Test
        fun `search audit events with no filters returns the tenant scoped page`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()

            val capturedFilter = searchAndCapture(tenantId, callerId, emptyMap())

            assertEquals(AuditEventFilter(tenantId, page = 1, size = 25), capturedFilter)
        }

        @Test
        fun `export hands the service the caller, the tenant and only the filters sent`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()
            val captured = mutableListOf<AuditExportRequest>()
            val export = streamingExport()
            whenever(auditQueryService.prepareExport(any())).thenAnswer {
                captured += it.getArgument<AuditExportRequest>(0)
                export
            }

            val result =
                mockMvc
                    .get("${ApiPaths.AUDIT_EVENTS}/export") {
                        param("occurred_from", "2026-10-20T00:00:00Z")
                        param("q", "someone@example.com")
                        param("outcome", "denied")
                        param("page", "3")
                        param("size", "50")
                        with(authentication(tenantToken(emptySet(), tenantId, callerId)))
                    }.andReturn()
            result.asyncResult

            val request = captured.single()
            assertEquals(tenantId, request.organisationId)
            assertEquals(callerId, request.actorId)
            assertEquals(
                mapOf(
                    "occurred_from" to "2026-10-20T00:00:00Z",
                    "q" to "someone@example.com",
                    "outcome" to "denied",
                ),
                request.suppliedFilters,
            )
            assertEquals(Instant.parse("2026-10-20T00:00:00Z"), request.parameters.occurredFrom)
            assertEquals("denied", request.parameters.outcome)
            assertEquals(200, result.response.status)
            assertEquals("text/csv;charset=UTF-8", result.response.contentType)
            assertEquals(
                "attachment; filename=\"audit-events-25-10-2026.csv\"",
                result.response.getHeader("Content-Disposition"),
            )
            assertEquals("no-store", result.response.getHeader("Cache-Control"))
            assertEquals(
                "occurred_at,action,outcome,severity,actor_type,actor_user_id,branch_id," +
                    "subject_user_id,entity_type,entity_id,request_id\r\n" +
                    "2026-10-25T08:12:00Z,a.b,SUCCESS,INFO,USER,,,,T,,\r\n",
                result.response.contentAsString,
            )
        }

        @Test
        fun `the export route is its own literal route and is not the by-id route`() {
            // A UUID-typed path variable would answer 400 for "export"; the literal wins.
            val export = streamingExport()
            whenever(auditQueryService.prepareExport(any())).thenReturn(export)

            mockMvc
                .get("${ApiPaths.AUDIT_EVENTS}/export") {
                    with(authentication(tenantToken(emptySet())))
                }.andReturn()
                .also { it.asyncResult }
                .response
                .also { assertEquals(200, it.status) }
        }

        @Test
        fun `the export handler declares every audit filter once and no page, size or gate`() {
            val handler =
                AuditEventController::class.declaredFunctions.single {
                    it.name == "exportAuditEvents"
                }
            val names =
                handler.parameters.mapNotNull { parameter ->
                    parameter.findAnnotation<RequestParam>()?.let {
                        it.name.ifBlank { parameter.name.orEmpty() }
                    }
                }

            assertEquals(AuditSearchParameters.NAMES.sorted(), names.sorted())
            assertEquals(names.size, names.toSet().size)
            assertEquals(null, handler.findAnnotation<PreAuthorize>())
            assertEquals(null, AuditEventController::class.findAnnotation<PreAuthorize>())
        }

        private fun streamingExport(): AuditExport {
            val export = mock<AuditExport>()
            whenever(export.requestedAt).thenReturn(Instant.parse("2026-10-25T12:00:00Z"))
            whenever(export.stream(any(), any())).thenAnswer {
                @Suppress("UNCHECKED_CAST")
                val start = it.arguments[0] as () -> Unit

                @Suppress("UNCHECKED_CAST")
                val batch = it.arguments[1] as (List<AuditExportRow>) -> Unit
                start()
                batch(
                    listOf(
                        AuditExportRow(
                            Instant.parse("2026-10-25T08:12:00Z"),
                            "a.b",
                            "SUCCESS",
                            "INFO",
                            "USER",
                            null,
                            null,
                            null,
                            "T",
                            null,
                            null,
                        ),
                    ),
                )
            }
            return export
        }

        private fun searchAndCapture(
            tenantId: UUID,
            callerId: UUID,
            parameters: Map<String, String>,
        ): AuditEventFilter {
            val filterCaptor = argumentCaptor<AuditEventFilter>()
            whenever(auditQueryService.search(filterCaptor.capture(), eq(callerId))).thenReturn(
                AuditEventPage(items = listOf(auditEventSummary()), totalItems = 26),
            )

            mockMvc
                .get(ApiPaths.AUDIT_EVENTS) {
                    param("page", "1")
                    param("size", "25")
                    parameters.forEach { (name, value) -> param(name, value) }
                    with(authentication(tenantToken(setOf("audit.view"), tenantId, callerId)))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.items[0].outcome") { value("SUCCESS") }
                    jsonPath("$.items[0].severity") { value("INFO") }
                    jsonPath("$.items[0].event_type") { value("branch.updated") }
                    jsonPath("$.items[0].entity_type") { value("BRANCH") }
                    jsonPath("$.items[0].resource_type") { value("BRANCH") }
                    jsonPath("$.items[0].request_id") { value("request-456") }
                    jsonPath("$.items[0].metadata_json") { value("{\"source\":\"api\"}") }
                    jsonPath("$.page.number") { value(1) }
                    jsonPath("$.page.size") { value(25) }
                    jsonPath("$.page.total_items") { value(26) }
                }

            return filterCaptor.firstValue
        }

        @Test
        fun `search audit events rejects invalid page bounds`() {
            val tenantId = uuidV7()

            listOf("0", "101").forEach { size ->
                mockMvc
                    .get(ApiPaths.AUDIT_EVENTS) {
                        param("size", size)
                        with(authentication(tenantToken(setOf("audit.view"), tenantId)))
                    }.andExpect {
                        status { isBadRequest() }
                        jsonPath("$.code") { value("validation_failed") }
                    }
            }
        }

        @Test
        fun `search audit events rejects unauthenticated callers`() {
            mockMvc.get(ApiPaths.AUDIT_EVENTS).andExpect {
                status { isUnauthorized() }
            }
        }

        @Test
        fun `search audit events rejects callers without audit permission`() {
            mockMvc
                .get(ApiPaths.AUDIT_EVENTS) {
                    with(authentication(tenantToken(emptySet())))
                }.andExpect {
                    status { isForbidden() }
                }
        }

        @Test
        fun `get audit event returns every detail field`() {
            val tenantId = uuidV7()
            val callerId = uuidV7()
            val eventId = uuidV7()
            val detail = auditEventDetail(eventId, tenantId)
            whenever(auditQueryService.get(eventId, tenantId, callerId)).thenReturn(detail)

            mockMvc
                .get("${ApiPaths.AUDIT_EVENTS}/$eventId") {
                    with(authentication(tenantToken(setOf("audit.view"), tenantId, callerId)))
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.id") { value(eventId.toString()) }
                    jsonPath("$.organisation_id") { value(tenantId.toString()) }
                    jsonPath("$.occurred_at") { value("2026-07-21T10:15:30Z") }
                    jsonPath("$.actor_user_id") { value(detail.actorUserId.toString()) }
                    jsonPath("$.actor_external_subject") { value("keycloak:external-subject") }
                    jsonPath("$.actor_type") { value("USER") }
                    jsonPath("$.branch_id") { value(detail.branchId.toString()) }
                    jsonPath("$.actor_id") { value(detail.actorUserId.toString()) }
                    jsonPath("$.subject_user_id") { value(detail.subjectUserId.toString()) }
                    jsonPath("$.event_type") { value("branch.updated") }
                    jsonPath("$.entity_type") { value("BRANCH") }
                    jsonPath("$.resource_type") { value("BRANCH") }
                    jsonPath("$.entity_id") { value(detail.entityId.toString()) }
                    jsonPath("$.resource_id") { value(detail.entityId.toString()) }
                    jsonPath("$.action") { value("branch.updated") }
                    jsonPath("$.outcome") { value("FAILURE") }
                    jsonPath("$.severity") { value("HIGH") }
                    jsonPath("$.ip_address") { value("203.0.113.7") }
                    jsonPath("$.user_agent") { value("Finaxis Test Client") }
                    jsonPath("$.correlation_id") { value("correlation-123") }
                    jsonPath("$.request_id") { value("request-456") }
                    jsonPath("$.before_json") { value("{\"status\":\"DRAFT\"}") }
                    jsonPath("$.after_json") { value("{\"status\":\"ACTIVE\"}") }
                    jsonPath("$.metadata_json") { value("{\"source\":\"api\"}") }
                    jsonPath("$.reason") { value("Approval verification failed") }
                }
        }

        @Test
        fun `get audit event returns service not found problem`() {
            val tenantId = uuidV7()
            val eventId = uuidV7()
            whenever(auditQueryService.get(eq(eventId), eq(tenantId), any())).thenThrow(
                ResourceNotFoundException(
                    code = "audit_event_not_found",
                    safeDetail = "Audit event not found: $eventId",
                ),
            )

            mockMvc
                .get("${ApiPaths.AUDIT_EVENTS}/$eventId") {
                    with(authentication(tenantToken(setOf("audit.view"), tenantId)))
                }.andExpect {
                    status { isNotFound() }
                    jsonPath("$.code") { value("audit_event_not_found") }
                }
        }

        @Test
        fun `get audit event rejects unauthenticated callers`() {
            mockMvc.get("${ApiPaths.AUDIT_EVENTS}/${uuidV7()}").andExpect {
                status { isUnauthorized() }
            }
        }

        @Test
        fun `get audit event rejects callers without audit permission`() {
            mockMvc
                .get("${ApiPaths.AUDIT_EVENTS}/${uuidV7()}") {
                    with(authentication(tenantToken(emptySet())))
                }.andExpect {
                    status { isForbidden() }
                }
        }

        private fun auditEventSummary() =
            auditEventDetail(uuidV7(), uuidV7()).copy(
                outcome = AuditOutcome.SUCCESS,
                severity = AuditSeverity.INFO,
            )

        private fun auditEventDetail(
            eventId: UUID,
            tenantId: UUID,
        ) = AuditEventDetail(
            id = eventId,
            organisationId = tenantId,
            occurredAt = Instant.parse("2026-07-21T10:15:30Z"),
            actorUserId = uuidV7(),
            subjectUserId = uuidV7(),
            actorExternalSubject = "keycloak:external-subject",
            actorType = "USER",
            branchId = uuidV7(),
            eventType = "branch.updated",
            entityType = "BRANCH",
            entityId = uuidV7(),
            action = "branch.updated",
            outcome = AuditOutcome.FAILURE,
            severity = AuditSeverity.HIGH,
            ipAddress = "203.0.113.7",
            userAgent = "Finaxis Test Client",
            correlationId = "correlation-123",
            requestId = "request-456",
            beforeJson = "{\"status\":\"DRAFT\"}",
            afterJson = "{\"status\":\"ACTIVE\"}",
            metadataJson = "{\"source\":\"api\"}",
            reason = "Approval verification failed",
        )

        private fun tenantToken(
            permissions: Set<String>,
            tenantId: UUID = uuidV7(),
            userId: UUID = uuidV7(),
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = userId,
                keycloakSubject = "tenant-user",
                organisationId = tenantId,
                membershipId = uuidV7(),
                email = "admin@tenant.test",
                fullName = "Tenant Admin",
                permissions = permissions,
            ),
        )
    }
