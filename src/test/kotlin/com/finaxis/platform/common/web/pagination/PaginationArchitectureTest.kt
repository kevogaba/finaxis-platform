package com.finaxis.platform.common.web.pagination

import com.finaxis.platform.common.web.api.ApiKeysetPage
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.scanRestControllers
import org.junit.jupiter.api.Test
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import java.lang.reflect.ParameterizedType
import kotlin.reflect.full.declaredFunctions
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.jvm.javaMethod
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PaginationArchitectureTest {
    @Test
    fun `get listing endpoints do not return unbounded collections`() {
        val violations =
            scanRestControllers().flatMap(::collectionReturningGetEndpoints)

        assertTrue(
            violations.isEmpty(),
            "Listing endpoints must be paginated and must not return raw collections: " +
                violations.joinToString(),
        )
    }

    @Test
    fun `paginated get endpoints declare page and size request parameters`() {
        val violations = scanRestControllers().flatMap(::apiPageWithoutPageAndSizeParameters)

        assertTrue(
            violations.isEmpty(),
            "ApiPage endpoints must declare page and size request parameters: " +
                violations.joinToString(),
        )
    }

    @Test
    fun `keyset get endpoints declare cursor and size request parameters`() {
        val violations = scanRestControllers().flatMap(::keysetPageWithoutCursorAndSize)

        assertTrue(
            violations.isEmpty(),
            "ApiKeysetPage endpoints must declare cursor and size request parameters: " +
                violations.joinToString(),
        )
    }

    @Test
    fun `the keyset check refuses an endpoint without a cursor and accepts one with it`() {
        val refused = keysetPageWithoutCursorAndSize(KeysetFixtures::class.java)

        assertEquals(listOf("${KeysetFixtures::class.java.name}.withoutCursor"), refused)
    }

    private fun collectionReturningGetEndpoints(type: Class<*>): List<String> =
        type.kotlin
            .declaredFunctions
            .filter { function -> function.findAnnotation<GetMapping>() != null }
            .filter { function -> returnsCollection(function.javaMethod?.genericReturnType) }
            .map { function -> "${type.name}.${function.name}" }

    private fun apiPageWithoutPageAndSizeParameters(type: Class<*>): List<String> =
        type.kotlin
            .declaredFunctions
            .filter { function -> function.findAnnotation<GetMapping>() != null }
            .filter { function -> returnsApiPage(function.javaMethod?.genericReturnType) }
            .filterNot(::declaresPageAndSizeRequestParameters)
            .map { function -> "${type.name}.${function.name}" }

    private fun keysetPageWithoutCursorAndSize(type: Class<*>): List<String> =
        type.kotlin
            .declaredFunctions
            .filter { function -> function.findAnnotation<GetMapping>() != null }
            .filter { function -> returnsKeysetPage(function.javaMethod?.genericReturnType) }
            .filterNot { function -> declaresParameters(function, KEYSET_PARAMETER_NAMES) }
            .map { function -> "${type.name}.${function.name}" }

    /** The body type of a `ResponseEntity<T>`, so a wrapped page or collection is still seen. */
    private fun unwrapped(type: java.lang.reflect.Type?): java.lang.reflect.Type? =
        if (type is ParameterizedType && type.rawType == ResponseEntity::class.java) {
            unwrapped(type.actualTypeArguments.single())
        } else {
            type
        }

    private fun returnsKeysetPage(returnType: java.lang.reflect.Type?): Boolean =
        when (val unwrappedType = unwrapped(returnType)) {
            is Class<*> -> unwrappedType == ApiKeysetPage::class.java
            is ParameterizedType -> unwrappedType.rawType == ApiKeysetPage::class.java
            else -> false
        }

    private fun declaresParameters(
        function: kotlin.reflect.KFunction<*>,
        names: Set<String>,
    ): Boolean =
        function.parameters
            .filter { parameter -> parameter.findAnnotation<RequestParam>() != null }
            .mapNotNull { parameter -> parameter.name }
            .containsAll(names)

    @Test
    fun `wrapped returns are unwrapped before the page and collection checks`() {
        assertEquals(
            listOf("${WrappedFixtures::class.java.name}.wrappedKeysetWithoutCursor"),
            keysetPageWithoutCursorAndSize(WrappedFixtures::class.java),
        )
        assertEquals(
            listOf("${WrappedFixtures::class.java.name}.wrappedApiPageWithoutPage"),
            apiPageWithoutPageAndSizeParameters(WrappedFixtures::class.java),
        )
        assertEquals(
            listOf("${WrappedFixtures::class.java.name}.wrappedList"),
            collectionReturningGetEndpoints(WrappedFixtures::class.java),
        )
    }

    @Suppress("unused")
    private class WrappedFixtures {
        @GetMapping
        fun wrappedKeysetWithoutCursor(
            @RequestParam size: Int,
        ): ResponseEntity<ApiKeysetPage<String>> =
            ResponseEntity.ok(ApiKeysetPage(emptyList(), null, size))

        @GetMapping
        fun wrappedApiPageWithoutPage(
            @RequestParam size: Int,
        ): ResponseEntity<ApiPage<String>> = ResponseEntity.ok(null)

        @GetMapping
        fun wrappedList(): ResponseEntity<List<String>> = ResponseEntity.ok(emptyList())
    }

    @Suppress("unused")
    private class KeysetFixtures {
        @GetMapping
        fun withCursor(
            @RequestParam cursor: String?,
            @RequestParam size: Int,
        ): ApiKeysetPage<String> = ApiKeysetPage(emptyList(), null, size)

        @GetMapping
        fun withoutCursor(
            @RequestParam size: Int,
        ): ApiKeysetPage<String> = ApiKeysetPage(emptyList(), null, size)
    }

    private fun declaresPageAndSizeRequestParameters(
        function: kotlin.reflect.KFunction<*>,
    ): Boolean {
        val requestParameterNames =
            function.parameters
                .filter { parameter -> parameter.findAnnotation<RequestParam>() != null }
                .mapNotNull { parameter -> parameter.name }

        return requestParameterNames.containsAll(PAGINATION_PARAMETER_NAMES)
    }

    private fun returnsApiPage(returnType: java.lang.reflect.Type?): Boolean =
        when (val unwrappedType = unwrapped(returnType)) {
            is Class<*> -> unwrappedType == ApiPage::class.java
            is ParameterizedType -> unwrappedType.rawType == ApiPage::class.java
            else -> false
        }

    private fun returnsCollection(returnType: java.lang.reflect.Type?): Boolean =
        when (val unwrappedType = unwrapped(returnType)) {
            is Class<*> -> {
                Collection::class.java.isAssignableFrom(unwrappedType)
            }

            is ParameterizedType -> {
                (unwrappedType.rawType as? Class<*>)
                    ?.let { Collection::class.java.isAssignableFrom(it) }
                    ?: false
            }

            else -> {
                false
            }
        }

    private companion object {
        val PAGINATION_PARAMETER_NAMES = setOf("page", "size")
        val KEYSET_PARAMETER_NAMES = setOf("cursor", "size")
    }
}
