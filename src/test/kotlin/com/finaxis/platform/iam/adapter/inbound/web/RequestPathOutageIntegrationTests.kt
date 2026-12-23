package com.finaxis.platform.iam.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.iam.application.context.ActiveOrganisationContext
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.testcontainers.containers.GenericContainer
import java.util.UUID

/**
 * What an API request gets while Redis hangs or Keycloak's signing keys cannot be read (ADR 0063,
 * decision 15), through the real filter chain. The container is this context's own, so pausing it
 * disturbs no other test, and it is resumed after each one.
 */
@Import(PostgresTestConfiguration::class, RequestPathOutageIntegrationTests.Tokens::class)
@SpringBootTest(
    properties = ["spring.data.redis.timeout=300ms", "finaxis.rate-limit.redis-timeout=300ms"],
)
@AutoConfigureMockMvc
class RequestPathOutageIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val contexts: ActiveOrganisationContextService,
    @Autowired private val redis: GenericContainer<*>,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class Tokens {
        @Bean
        @Primary
        fun tokenDecoder(): JwtDecoder =
            JwtDecoder { token ->
                if (token == UNCHECKED) throw JwtException("Connection refused")
                Jwt
                    .withTokenValue(token)
                    .header("alg", "none")
                    .subject(LOCAL_USER)
                    .build()
            }
    }

    @BeforeEach
    fun firstRequestWhileRedisAnswers() {
        profile { header(ActiveOrganisationContextService.HEADER, localContext()) }
            .andExpect { status { isOk() } }
    }

    @AfterEach
    fun resumeRedis() {
        val docker = redis.dockerClient
        if (docker
                .inspectContainerCmd(redis.containerId)
                .exec()
                .state.paused == true
        ) {
            docker.unpauseContainerCmd(redis.containerId).exec()
        }
    }

    @Test
    fun `a request with the signed organisation header works while Redis hangs`() {
        pauseRedis()

        profile { header(ActiveOrganisationContextService.HEADER, localContext()) }
            .andExpect {
                status { isOk() }
                jsonPath("$.organisation.id") { value(LOCAL_ORGANISATION) }
            }
    }

    @Test
    fun `a request that needs the session is told to try again while Redis hangs`() {
        pauseRedis()

        profile { cookie(Cookie("SESSION", "bm90LWEtc2Vzc2lvbg==")) }
            .andExpect {
                status { isServiceUnavailable() }
                header { exists("Retry-After") }
                jsonPath("$.code") { value("service_unavailable") }
            }
    }

    @Test
    fun `a token that cannot be checked is not called invalid`() {
        profile(UNCHECKED) { }
            .andExpect {
                status { isServiceUnavailable() }
                header { exists("Retry-After") }
                header { doesNotExist("WWW-Authenticate") }
                jsonPath("$.code") { value("service_unavailable") }
            }
    }

    private fun pauseRedis() {
        redis.dockerClient.pauseContainerCmd(redis.containerId).exec()
    }

    private fun profile(
        token: String = "checked",
        more: MockHttpServletRequestDsl.() -> Unit,
    ) = mockMvc.get("/api/v1/auth/me") {
        header("Authorization", "Bearer $token")
        more()
    }

    private fun localContext(): String =
        contexts.issue(
            ActiveOrganisationContext(
                userId = UUID.fromString(LOCAL_USER),
                organisationId = UUID.fromString(LOCAL_ORGANISATION),
                membershipId = UUID.fromString(LOCAL_MEMBERSHIP),
            ),
        )

    private companion object {
        const val UNCHECKED = "unchecked"
        const val LOCAL_USER = "11111111-1111-1111-1111-111111111111"
        const val LOCAL_ORGANISATION = "22222222-2222-2222-2222-222222222222"
        const val LOCAL_MEMBERSHIP = "55555555-5555-5555-5555-555555555555"
    }
}
