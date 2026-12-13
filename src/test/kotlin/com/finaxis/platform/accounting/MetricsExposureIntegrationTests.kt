package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.actuate.endpoint.web.WebEndpointsSupplier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the process exposes to an authenticated tenant user (ADR 0052, decision 8, and the
 * sensitive-data layer of the accounting observability plan).
 *
 * - The `metrics` and `prometheus` actuator endpoints are not served: metrics leave the process by
 *   OTLP push only, so an authenticated tenant user gets 404 on both, while `/actuator/health`
 *   still answers.
 * - A search request whose `q` carries a sentinel reaches no registered meter id or tag and no
 *   finished observation's key-values. The observations are captured by a handler registered
 *   beside the context's own, so the check reads what Micrometer would export, not a copy.
 */
@Import(
    PostgresTestConfiguration::class,
    MetricsExposureIntegrationTests.ObservationRecordingConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MetricsExposureIntegrationTests(
    private val mockMvc: MockMvc,
    private val meters: MeterRegistry,
    private val webEndpoints: WebEndpointsSupplier,
    private val observations: RecordingObservationHandler,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `the pull endpoints are not exposed to an authenticated tenant user and health answers`() {
        val exposed = webEndpoints.endpoints.map { it.endpointId.toString() }.toSet()
        assertTrue(exposed.containsAll(setOf("health", "info")), "exposed: $exposed")
        assertFalse(exposed.contains("metrics"), "exposed: $exposed")
        assertFalse(exposed.contains("prometheus"), "exposed: $exposed")

        // The rate limiter answers any route without a policy before dispatch (429, fail closed),
        // so the HTTP check proves only that nothing is served; the endpoint set above is the
        // exposure itself.
        val user = tenantUser()
        listOf(METRICS_ENDPOINT, PROMETHEUS_ENDPOINT).forEach { path ->
            val status = mockMvc.get(path) { with(authentication(token(user))) }.andReturn()
            assertFalse(
                status.response.status in SUCCESSFUL,
                "$path served ${status.response.status} to an authenticated tenant user",
            )
        }
        // Health is served unauthenticated and answers with its document, UP or DOWN. The test
        // context may report DOWN (a component it does not run), so the status is not asserted.
        val health = mockMvc.get(HEALTH_ENDPOINT).andReturn().response
        assertTrue(
            health.status in HEALTH_STATUSES && health.contentAsString.contains("\"status\""),
            "health must answer with its document: ${health.status} ${health.contentAsString}",
        )
    }

    @Test
    fun `the observability guard is applied to the context's registry and denies a refused key`() {
        // This context's registry is a single SimpleMeterRegistry (Boot's fallback with OTLP
        // export off), so the composite case the guard's per-child filtering concerns is not
        // exercised here. The probe is denied by the guard alone: its key is not allow-listed.
        val probe = "finaxis.accounting.wiring.probe"
        Counter
            .builder(probe)
            .tag("organisation_id", UUID.randomUUID().toString())
            .register(meters)

        assertNull(meters.find(probe).counter(), "the guard did not deny a refused tag key")
    }

    @Test
    fun `a free-text search query reaches no meter id, tag or observation key-value`() {
        val user = tenantUser()

        mockMvc
            .get("${ApiPaths.SEARCH}?q=$SENTINEL") { with(authentication(token(user))) }
            .andExpect { status { isOk() } }

        val meterText = meters.meters.joinToString("\n") { it.id.toString() }
        val observationText =
            observations.stopped.joinToString("\n") { context ->
                (
                    context.lowCardinalityKeyValues.asSequence() +
                        context.highCardinalityKeyValues.asSequence()
                ).joinToString(" ") { "${it.key}=${it.value}" }
            }

        assertTrue(
            observations.stopped.any { it.name == HTTP_SERVER_OBSERVATION },
            "the positive control must see the server observation of the request",
        )
        assertTrue(meterText.isNotEmpty(), "the meter registry must hold some meters")
        assertFalse(meterText.contains(SENTINEL), "a meter id or tag carries the query: $meterText")
        assertFalse(
            observationText.contains(SENTINEL),
            "an observation carries the query: $observationText",
        )
    }

    private fun token(user: TenantUser) =
        AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user.id,
                keycloakSubject = "user-${user.id}",
                organisationId = user.organisationId,
                membershipId = uuidV7(),
                branchId = null,
                email = "${user.id}@metrics-exposure.test",
                fullName = "Metrics exposure user",
                permissions = emptySet(),
            ),
        )

    private fun tenantUser(): TenantUser {
        val user = seedUser()
        val organisationId = tenants.createActiveOrganisation("metrics-exposure", user)
        return TenantUser(user, organisationId)
    }

    /** A tenant administrator of [organisationId], as the bearer token names them. */
    private data class TenantUser(
        val id: UUID,
        val organisationId: UUID,
    )

    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "metrics-$id")
            .set(USER_ACCOUNT.EMAIL, "metrics-$id@seed.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "metrics")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    /** Keeps every finished observation, so the test reads what the registry would export. */
    class RecordingObservationHandler : ObservationHandler<Observation.Context> {
        val stopped: ConcurrentLinkedQueue<Observation.Context> = ConcurrentLinkedQueue()

        override fun supportsContext(context: Observation.Context): Boolean = true

        override fun onStop(context: Observation.Context) {
            stopped.add(context)
        }
    }

    /** Registers [RecordingObservationHandler] with the application's observation registry. */
    @TestConfiguration(proxyBeanMethods = false)
    class ObservationRecordingConfiguration {
        @Bean
        fun recordingObservationHandler(): RecordingObservationHandler =
            RecordingObservationHandler()
    }

    private companion object {
        const val SENTINEL = "zz-sentinel-q-7f3a9c"
        const val METRICS_ENDPOINT = "/actuator/metrics"
        const val PROMETHEUS_ENDPOINT = "/actuator/prometheus"
        const val HEALTH_ENDPOINT = "/actuator/health"
        const val HTTP_SERVER_OBSERVATION = "http.server.requests"
        val SUCCESSFUL = 200..299
        val HEALTH_STATUSES = setOf(200, 503)
    }
}
