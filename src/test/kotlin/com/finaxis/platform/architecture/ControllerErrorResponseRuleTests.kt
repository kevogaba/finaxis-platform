package com.finaxis.platform.architecture

import com.finaxis.platform.common.web.api.ApiProblem
import com.finaxis.platform.common.web.api.SharedErrorDescriptions
import com.finaxis.platform.common.web.scanRestControllers
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import org.junit.jupiter.api.Test
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import java.lang.reflect.Method
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A controller declares an error response only to say what is its own, and never restates what the
 * shared customizer (`OpenApiSharedContractConfiguration`) already publishes on every operation:
 *
 * - the problem body: every `4xx` and `5xx` is `application/problem+json` with the `ApiProblem`
 *   schema, supplied for any error a route leaves without content;
 * - the `401` and the `403` of an endpoint, whose descriptions the customizer owns;
 * - a mutation's generic `400` and `409`, which it adds to every non-`GET`.
 *
 * Adding one back is not wrong, only redundant, but redundancy is how ~600 hand-written entries
 * accumulated, so the build refuses it. A route-specific description (a `409` that says *why*) is
 * the intended use and passes. See `docs/development/openapi-error-responses.md`.
 */
class ControllerErrorResponseRuleTests {
    private data class Shared(
        val code: String,
        val description: String,
        val mutationOnly: Boolean,
        val label: String,
    )

    @Test
    fun `no controller restates an error the shared customizer already publishes`() {
        val violations = scanRestControllers().flatMap(::violationsIn)

        assertEquals(emptyList(), violations, "see docs/development/openapi-error-responses.md")
    }

    @Test
    fun `the rule bites on each kind of restatement`() {
        val found = violationsIn(Probe::class.java)

        assertTrue(
            found.any { "restates the problem body" in it && "bodyRestated" in it },
            "$found",
        )
        assertTrue(found.any { "401" in it && "unauthenticated" in it }, "$found")
        assertTrue(found.any { "403" in it && "forbidden" in it }, "$found")
        assertTrue(found.any { "400" in it && "mutation" in it }, "$found")
        assertTrue(found.any { "409" in it && "mutation" in it }, "$found")
    }

    @Test
    fun `the rule lets a route say why, and a read keep its own generic conflict`() {
        val found = violationsIn(Probe::class.java)

        assertTrue(found.none { "reasoned" in it }, "$found")
        assertTrue(found.none { "readConflict" in it }, "$found")
    }

    private fun violationsIn(controller: Class<*>): List<String> =
        controller.declaredMethods.flatMap { method ->
            val mutation = isMutation(method)
            method.getAnnotationsByType(ApiResponse::class.java).mapNotNull { response ->
                restatement(response, mutation)?.let {
                    "${controller.simpleName}.${method.name} ${response.responseCode} $it"
                }
            }
        }

    private fun restatement(
        response: ApiResponse,
        mutation: Boolean,
    ): String? =
        if (response.content.any(::namesProblemSchema)) {
            "restates the problem body"
        } else {
            SHARED
                .firstOrNull {
                    response.responseCode == it.code &&
                        response.description == it.description &&
                        (mutation || !it.mutationOnly)
                }?.label
        }

    private fun namesProblemSchema(content: Content): Boolean =
        content.schema.implementation == ApiProblem::class

    private fun isMutation(method: Method): Boolean {
        val mapping =
            AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping::class.java)
        return mapping != null && mapping.method.any { it != RequestMethod.GET }
    }

    @Suppress("UNUSED")
    private class Probe {
        @PostMapping
        @ApiResponse(
            responseCode = "409",
            description = "Account code already in use",
            content = [Content(schema = Schema(implementation = ApiProblem::class))],
        )
        fun bodyRestated() = Unit

        @PostMapping
        @ApiResponse(responseCode = "401", description = SharedErrorDescriptions.UNAUTHENTICATED)
        @ApiResponse(responseCode = "403", description = SharedErrorDescriptions.FORBIDDEN)
        @ApiResponse(responseCode = "400", description = SharedErrorDescriptions.INVALID_REQUEST)
        @ApiResponse(responseCode = "409", description = SharedErrorDescriptions.CONFLICT)
        fun generic() = Unit

        @PostMapping
        @ApiResponse(responseCode = "409", description = "Account code already in use")
        fun reasoned() = Unit

        @GetMapping
        @ApiResponse(responseCode = "409", description = SharedErrorDescriptions.CONFLICT)
        fun readConflict() = Unit
    }

    private companion object {
        val SHARED =
            listOf(
                Shared(
                    "401",
                    SharedErrorDescriptions.UNAUTHENTICATED,
                    false,
                    "restates unauthenticated",
                ),
                Shared("403", SharedErrorDescriptions.FORBIDDEN, false, "restates forbidden"),
                Shared(
                    "400",
                    SharedErrorDescriptions.INVALID_REQUEST,
                    true,
                    "restates the mutation's invalid request",
                ),
                Shared(
                    "409",
                    SharedErrorDescriptions.CONFLICT,
                    true,
                    "restates the mutation's conflict",
                ),
            )
    }
}
