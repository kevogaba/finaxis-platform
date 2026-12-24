package com.finaxis.platform.iam.adapter.inbound.startup

import com.finaxis.platform.PlatformApplication
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.TestContainerImages
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A start the #477 check refuses never gains a platform administrator (#719): real starts of the
 * whole application on one empty database, first under `FAIL`, which the seeded memberships
 * refuse, then under `WARN`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FirstPlatformAdministratorStartOrderTests {
    private lateinit var scratch: IsolatedPostgresDatabase
    private val redis =
        GenericContainer(DockerImageName.parse(TestContainerImages.REDIS)).withExposedPorts(6379)

    @BeforeAll
    fun startServers() {
        scratch = SharedTestContainers.newDatabase()
        redis.start()
    }

    @AfterAll
    fun stopServers() {
        redis.stop()
        scratch.close()
    }

    @Test
    fun `a refused start writes no administrator, and a started one does`() {
        assertRefused(start("FAIL", emptyMap()), "bootstrap identity membership(s) are ACTIVE")
        // The market check is registered after `iam`'s beans: the seeded `KE` tenant is outside.
        assertRefused(
            start(
                "WARN",
                mapOf(
                    "finaxis.deployment.markets" to "TZ",
                    "finaxis.deployment.market-check" to "FAIL",
                ),
            ),
            "outside finaxis.deployment.markets",
        )

        assertNull(start("WARN", emptyMap()))
        assertEquals(1, administrators())
    }

    private fun assertRefused(
        failure: Throwable?,
        reason: String,
    ) {
        val refusal = assertNotNull(failure, "the start must be refused: $reason")
        val messages = generateSequence(refusal) { it.cause }.joinToString(" | ") { "$it" }
        assertTrue(reason in messages, messages)
        assertEquals(0, administrators())
    }

    private fun start(
        mode: String,
        overrides: Map<String, String>,
    ): Throwable? {
        val (owner, ownerPassword) = SharedTestContainers.superuser
        val settings =
            mapOf(
                "server.port" to "0",
                "spring.docker.compose.enabled" to "false",
                "spring.datasource.url" to scratch.jdbcUrl,
                "spring.datasource.username" to scratch.username,
                "spring.datasource.password" to scratch.password,
                "spring.flyway.url" to scratch.jdbcUrl,
                "spring.flyway.user" to owner,
                "spring.flyway.password" to ownerPassword,
                "spring.flyway.placeholders.app-role" to SharedTestContainers.APP_ROLE,
                "spring.data.redis.host" to redis.host,
                "spring.data.redis.port" to "${redis.firstMappedPort}",
                "finaxis.security.bootstrap-identity-check" to mode,
                "finaxis.security.first-platform-administrators.subjects" to SUBJECT,
            ) + overrides
        return runCatching {
            SpringApplicationBuilder(PlatformApplication::class.java)
                .run(*settings.map { (name, value) -> "--$name=$value" }.toTypedArray())
                .close()
        }.exceptionOrNull()
    }

    private fun administrators(): Int =
        scratch.ownerDsl
            .fetchSingle(
                "SELECT COUNT(*) FROM public.keycloak_identity_link WHERE subject = ?",
                SUBJECT,
            ).get(0, Int::class.java)

    private companion object {
        const val SUBJECT = "a1111111-7190-4000-8000-000000000009"
    }
}
