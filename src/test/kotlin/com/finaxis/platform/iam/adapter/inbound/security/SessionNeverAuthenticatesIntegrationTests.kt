package com.finaxis.platform.iam.adapter.inbound.security

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.iam.application.context.ActiveOrganisationContext
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID
import kotlin.test.assertNotNull

/**
 * Every request authenticates with its own bearer token, through the real filter chain. The
 * session holds the chosen organisation and nothing else.
 */
@Import(PostgresTestConfiguration::class, SessionNeverAuthenticatesIntegrationTests.Tokens::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SessionNeverAuthenticatesIntegrationTests(
    private val mockMvc: MockMvc,
    private val contexts: ActiveOrganisationContextService,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class Tokens {
        @Bean
        @Primary
        fun tokenDecoder(): JwtDecoder =
            JwtDecoder { token ->
                Jwt
                    .withTokenValue(token)
                    .header("alg", "none")
                    .subject(LOCAL_USER)
                    .build()
            }
    }

    @Test
    fun `an ordinary request leaves no session behind`() {
        mockMvc
            .get(PROFILE) {
                header("Authorization", "Bearer token")
                header(ActiveOrganisationContextService.HEADER, localContext())
            }.andExpect {
                status { isOk() }
                cookie { doesNotExist(SESSION) }
            }
    }

    @Test
    fun `the session of a chosen organisation is refused without a token`() {
        val session =
            mockMvc
                .post("/api/v1/auth/select-organisation") {
                    header("Authorization", "Bearer token")
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"organisation_id":"$LOCAL_ORGANISATION"}"""
                }.andExpect { status { isOk() } }
                .andReturn()
                .response
                .getCookie(SESSION)
        assertNotNull(session)

        mockMvc
            .get(PROFILE) {
                header("Authorization", "Bearer token")
                cookie(session)
            }.andExpect {
                status { isOk() }
                jsonPath("$.organisation.id") { value(LOCAL_ORGANISATION) }
            }
        mockMvc.get(PROFILE) { cookie(session) }.andExpect { status { isUnauthorized() } }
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
        const val PROFILE = "/api/v1/auth/me"
        const val SESSION = "SESSION"
        const val LOCAL_USER = "11111111-1111-1111-1111-111111111111"
        const val LOCAL_ORGANISATION = "22222222-2222-2222-2222-222222222222"
        const val LOCAL_MEMBERSHIP = "55555555-5555-5555-5555-555555555555"
    }
}
