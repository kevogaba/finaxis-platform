package com.finaxis.platform.common.web.versioning

import com.finaxis.platform.common.web.PINNED_BODY_CARRIED_READS
import com.finaxis.platform.common.web.handlerKey
import com.finaxis.platform.common.web.idempotency.BodyCarriedRead
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.scanRestControllers
import org.junit.jupiter.api.Test
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RestController
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.reflect.full.findAnnotation
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.finaxis.platform.common.web.idempotency.IdempotentMutation as DurableIdempotentMutation

private const val API_PREFIX = "/api/v"

class ApiVersioningArchitectureTest {
    @Test
    fun `every public rest controller declares the api version and a path relative to it`() {
        val violations =
            scanRestControllers().mapNotNull { type ->
                val mapping = type.kotlin.findAnnotation<RequestMapping>()
                when {
                    mapping == null -> "${type.name} has no mapping"

                    mapping.version != ApiPaths.VERSION -> "${type.name} version=${mapping.version}"

                    (mapping.value + mapping.path).let { paths ->
                        paths.isEmpty() || paths.any { it.startsWith("/api") }
                    } -> "${type.name} must map a path relative to the version"

                    !ApiVersioningConfiguration.declaresVersion(type) -> "${type.name} unprefixed"

                    else -> null
                }
            }

        assertTrue(
            violations.isEmpty(),
            "Controllers map ApiPaths.Routes with version = ApiPaths.VERSION: $violations",
        )
    }

    @Test
    fun `all mutation endpoints declare durable idempotency`() {
        val violations = mutationViolations(scanRestControllers())

        assertTrue(
            violations.isEmpty(),
            "Mutation endpoints must use @IdempotentMutation: ${violations.joinToString()}",
        )
    }

    @Test
    fun `mutation guard recognizes inherited and composed endpoint contracts`() {
        assertTrue(mutationViolations(listOf(InheritedController::class.java)).isEmpty())
        assertTrue(mutationViolations(listOf(ComposedController::class.java)).isEmpty())
    }

    @Test
    fun `mutation guard rejects an unrelated annotation with the same simple name`() {
        val violations = mutationViolations(listOf(FakeAnnotationController::class.java))

        assertEquals(
            listOf("${FakeAnnotationController::class.java.name}#mutate"),
            violations,
        )
    }

    @Test
    fun `mutation guard treats unrestricted request mappings as mutation capable`() {
        assertEquals(
            listOf("${UnrestrictedController::class.java.name}#handle"),
            mutationViolations(listOf(UnrestrictedController::class.java)),
        )
        assertEquals(
            listOf("${ClassPostUnrestrictedController::class.java.name}#handle"),
            mutationViolations(listOf(ClassPostUnrestrictedController::class.java)),
        )
    }

    @Test
    fun `the pinned body-carried reads are the ones production declares`() {
        val declared =
            scanRestControllers()
                .flatMap { type ->
                    type.methods
                        .filter {
                            AnnotatedElementUtils.hasAnnotation(it, BodyCarriedRead::class.java)
                        }.map { handlerKey(type, it) }
                }.toSet()

        assertEquals(PINNED_BODY_CARRIED_READS, declared)
    }

    @Test
    fun `a body-carried read is accepted only when pinned, on a post and alone`() {
        val fixture = BodyCarriedReadController::class.java
        val search = "${fixture.name}#search()"
        val others =
            setOf("put()", "both()", "unpinned()", "search(java.lang.String)")
                .map { "${fixture.name}#$it" }
                .toSet()
        val pinned =
            setOf("search()", "put()", "both()").map { "${fixture.name}#$it" }.toSet()

        assertEquals(others + search, violatingReads(fixture, emptySet()))
        assertEquals(others, violatingReads(fixture, pinned))
    }

    @Test
    fun `local smoke script uses versioned api paths`() {
        val script = Path.of("scripts/local-smoke.sh").readText()

        assertTrue(script.contains("/api/v1/auth/select-organisation"))
        assertTrue(script.contains("/api/v1/auth/select-branch"))
        assertTrue(script.contains("/api/v1/auth/me"))
    }

    @Test
    fun `documentation does not introduce unversioned api examples`() {
        val offenders =
            Files
                .walk(Path.of("docs"))
                .filter { path -> path.toString().endsWith(".md") }
                .flatMap { path ->
                    path
                        .readText()
                        .lines()
                        .mapIndexed { index, line -> path to (index + 1 to line) }
                        .stream()
                }.filter { (_, line) ->
                    isUnversionedApiExample(line.second)
                }.toList()

        assertTrue(
            offenders.isEmpty(),
            "Docs must use versioned API examples: ${offenders.joinToString()}",
        )
    }

    @Test
    fun `only endpoint examples are considered by the documentation scanner`() {
        assertFalse(isUnversionedApiExample("Source: src/main/kotlin/web/api/ApiProblem.kt"))
        assertTrue(isUnversionedApiExample("Call /api/auth/me after login."))
        assertFalse(isUnversionedApiExample("Call /api/v1/auth/me after login."))
    }

    private fun violatingReads(
        type: Class<*>,
        pinned: Set<String>,
    ): Set<String> = mutationViolations(listOf(type), pinned).toSet()

    private fun mutationViolations(
        types: List<Class<*>>,
        pinnedReads: Set<String> = PINNED_BODY_CARRIED_READS,
    ): List<String> =
        types.flatMap { type ->
            type.methods.mapNotNull { method ->
                val mapping =
                    AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping::class.java)
                val mutates =
                    mapping != null &&
                        (mapping.method.isEmpty() || mapping.method.any(MUTATION_METHODS::contains))
                val name = "${type.name}#${method.name}"
                val key = handlerKey(type, method)
                val durable =
                    AnnotatedElementUtils.hasAnnotation(
                        method,
                        DurableIdempotentMutation::class.java,
                    )
                val read =
                    AnnotatedElementUtils.hasAnnotation(method, BodyCarriedRead::class.java)
                val accepted =
                    if (read) {
                        !durable &&
                            key in pinnedReads &&
                            mapping?.method?.toList() == listOf(RequestMethod.POST)
                    } else {
                        durable
                    }
                (if (read) key else name).takeIf { mutates && !accepted }
            }
        }

    private fun isUnversionedApiExample(line: String): Boolean =
        ENDPOINT_EXAMPLE.findAll(line).any { match -> !match.value.startsWith(API_PREFIX) }

    private companion object {
        val MUTATION_METHODS =
            setOf(
                RequestMethod.POST,
                RequestMethod.PUT,
                RequestMethod.PATCH,
                RequestMethod.DELETE,
            )
        val ENDPOINT_EXAMPLE = Regex("""(?<![A-Za-z0-9_.-])/api/(?:[A-Za-z0-9._~-]+/?)*""")
    }
}

private interface InheritedMutationContract {
    @RequestMapping(method = [RequestMethod.POST])
    @DurableIdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    fun mutate()
}

private class InheritedController : InheritedMutationContract {
    override fun mutate() = Unit
}

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@RequestMapping(method = [RequestMethod.POST])
private annotation class ComposedPost

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@DurableIdempotentMutation(scope = IdempotencyScopeKind.TENANT)
private annotation class ComposedIdempotentMutation

private class ComposedController {
    @ComposedPost
    @ComposedIdempotentMutation
    fun mutate() = Unit
}

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
private annotation class IdempotentMutation

private class FakeAnnotationController {
    @RequestMapping(method = [RequestMethod.POST])
    @IdempotentMutation
    fun mutate() = Unit
}

private class UnrestrictedController {
    @RequestMapping
    fun handle() = Unit
}

@RequestMapping(method = [RequestMethod.POST])
private class ClassPostUnrestrictedController {
    @RequestMapping
    fun handle() = Unit
}

private class BodyCarriedReadController {
    @RequestMapping(method = [RequestMethod.POST])
    @BodyCarriedRead
    fun search() = Unit

    @RequestMapping(method = [RequestMethod.POST])
    @BodyCarriedRead
    fun search(term: String) = term

    @RequestMapping(method = [RequestMethod.POST])
    @BodyCarriedRead
    fun unpinned() = Unit

    @RequestMapping(method = [RequestMethod.PUT])
    @BodyCarriedRead
    fun put() = Unit

    @RequestMapping(method = [RequestMethod.POST])
    @BodyCarriedRead
    @DurableIdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    fun both() = Unit
}
