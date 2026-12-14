package com.finaxis.platform.common.web.versioning

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.http.server.RequestPath
import org.springframework.web.accept.InvalidApiVersionException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrefixedApiVersionParserTests {
    private val parser = PrefixedApiVersionParser()

    @Test
    fun `v1 is version 1 and orders below v2`() {
        assertEquals(parser.parseVersion("v1"), parser.parseVersion("v1"))
        assertTrue(parser.parseVersion("v1") < parser.parseVersion("v2"))
    }

    @Test
    fun `the framework's own parser would alias what this one refuses`() {
        val framework =
            org.springframework.web.accept
                .SemanticApiVersionParser()

        listOf("V1", "1", "x1", "v01", "v001").forEach {
            assertEquals(framework.parseVersion("v1"), framework.parseVersion(it), it)
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "1", "V1", "x1", "v01", "v001", "v0", "vX", "v", "v1.2", "v-1", "tenant", "", "v1 ",
        ],
    )
    fun `anything but v and a number is refused`(version: String) {
        assertFailsWith<InvalidApiVersionException> { parser.parseVersion(version) }
    }

    @Test
    fun `only paths below api are versioned`() {
        fun versioned(path: String) =
            ApiVersioningConfiguration.isVersionedPath(RequestPath.parse(path, null))

        assertTrue(versioned("/api/v1/tenant"))
        assertTrue(versioned("/api/v2/tenant"))
        assertTrue(versioned("/api/tenant"))
        listOf(
            "/",
            "/api",
            "/apix/v1",
            "/actuator/health",
            "/v3/api-docs",
            "/scalar",
            "/.well-known/oauth-protected-resource",
            "/error",
            "/nope",
        ).forEach { assertFalse(versioned(it), it) }
    }
}
