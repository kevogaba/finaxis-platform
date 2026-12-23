package com.finaxis.platform.common.web.idempotency

import org.junit.jupiter.api.Test
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import kotlin.test.assertFailsWith

class RawBodyRouteDeclarationCheckTests {
    private val raw = RawBodyRoute("POST", "/api/{version}/things/{id}", 8)

    @Test
    fun `a raw route with its own mapping and unrelated ones starts`() {
        check(
            listOf(raw),
            POST to "/api/{version}/things/{id}",
            POST to "/api/{version}/things",
            POST to "/api/{version}/things/{id}/approve",
            RequestMethod.PUT to "/api/{version}/things/search",
            RequestMethod.GET to "/api/{version}/things/search",
        )
    }

    @Test
    fun `a raw pattern that also matches another mutation mapping is refused`() {
        listOf(
            "/api/{version}/things/search",
            "/api/{version}/things/{id}.json",
            "/api/{version}/{kind}/search",
            "/api/{version}/**",
        ).forEach { other ->
            assertFailsWith<IllegalStateException>(other) {
                check(listOf(raw), POST to raw.pathPattern, POST to other)
            }
        }
    }

    @Test
    fun `a raw route that no mapping or two mappings declare is refused`() {
        assertFailsWith<IllegalStateException> { check(listOf(raw)) }
        assertFailsWith<IllegalStateException> {
            check(listOf(raw), POST to raw.pathPattern, null to raw.pathPattern)
        }
    }

    @Test
    fun `overlapping raw routes are refused`() {
        val other = RawBodyRoute("POST", "/api/{version}/things/latest", 8)

        assertFailsWith<IllegalStateException> {
            check(listOf(raw, other), POST to raw.pathPattern, POST to other.pathPattern)
        }
    }

    private fun check(
        routes: List<RawBodyRoute>,
        vararg mappings: Pair<RequestMethod?, String>,
    ) {
        val handlers = RequestMappingHandlerMapping()
        mappings.forEachIndexed { index, (method, path) ->
            val info = RequestMappingInfo.paths(path)
            method?.let { info.methods(it) }
            // A distinct condition keeps two mappings of one path registrable.
            info.params("!m$index")
            handlers.registerMapping(info.build(), this, javaClass.getMethod("handler"))
        }
        RawBodyRouteDeclarationCheck.verify(routes, handlers.handlerMethods.keys)
    }

    fun handler() = Unit

    private companion object {
        val POST = RequestMethod.POST
    }
}
