package com.finaxis.platform.common.web.versioning

import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.http.server.RequestPath
import org.springframework.stereotype.Component
import org.springframework.web.accept.ApiVersionParser
import org.springframework.web.accept.InvalidApiVersionException
import org.springframework.web.accept.SemanticApiVersionParser
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.servlet.config.annotation.ApiVersionConfigurer
import org.springframework.web.servlet.config.annotation.PathMatchConfigurer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * The parts of Spring Framework 7's native API versioning that no property can express.
 * `spring.mvc.apiversion.*` in `application.yaml` holds the rest: `supported`, `required` and
 * `detect-supported`.
 *
 * The version is the path segment at index 1 of `/api/v1/...`, so the public URLs are the ones
 * they always were. Every controller maps a path relative to the version
 * ([ApiPaths.Routes]) and declares `version = ApiPaths.VERSION`, and this class prefixes those
 * controllers, and only those, with `/api/{version}`; the framework then evaluates the version
 * condition on every request below `/api` and refuses an unsupported one itself.
 *
 * Why not properties: `spring.mvc.apiversion.use.path-segment` takes only an index. It builds a
 * `PathApiVersionResolver` with no `Predicate<RequestPath>`, so every path that lacks the segment
 * and reaches a `RequestMappingHandlerMapping` handler (`/scalar`, Springdoc's `/v3/api-docs`, a
 * direct `/error`) raises `InvalidApiVersionException`. Boot's metadata has no property for that
 * predicate, for the parser below, or for a path prefix (`spring.mvc.pathmatch.*` has none).
 * The configurer is a `@Component` and not a `@Configuration`; the `@WebMvcTest` slices that set
 * `useDefaultFilters = false` import it by name next to `ApiExceptionHandler`.
 * See `docs/development/configuration-properties.md` and `docs/architecture/api-versioning.md`.
 */
@Component
class ApiVersioningConfiguration : WebMvcConfigurer {
    /**
     * Reads the version from segment 1 of an `/api/...` path and from no other path, parsed by
     * [PrefixedApiVersionParser] (`v` and a number, nothing else).
     */
    override fun configureApiVersioning(configurer: ApiVersionConfigurer) {
        configurer
            .usePathSegment(VERSION_SEGMENT_INDEX, ::isVersionedPath)
            .setVersionParser(PrefixedApiVersionParser())
    }

    /**
     * Prefixes the mapping of every controller that declares a `version` with `/api/{version}`.
     * Selecting by the declaration, not by package or annotation, leaves Springdoc's, Boot's
     * and any other framework controller unprefixed.
     */
    override fun configurePathMatch(configurer: PathMatchConfigurer) {
        configurer.addPathPrefix(PATH_PREFIX, ::declaresVersion)
    }

    /** The version segment's position and the definitions shared with the tests. */
    companion object {
        /** Index of the version among the path segments of `/api/v1/...`. */
        const val VERSION_SEGMENT_INDEX = 1

        /** The prefix of every versioned route; `{version}` is matched by the version condition. */
        const val PATH_PREFIX = "/api/{version}"

        private const val API_PREFIX = "/api/"

        /** A path is versioned when it is below `/api/`; this is the one definition. */
        fun isVersionedPath(path: RequestPath): Boolean =
            path.pathWithinApplication().value().startsWith(API_PREFIX)

        /** Whether [type] is a controller that maps a `version` on its class-level mapping. */
        fun declaresVersion(type: Class<*>): Boolean =
            AnnotatedElementUtils
                .findMergedAnnotation(type, RequestMapping::class.java)
                ?.version
                ?.isNotBlank() == true
    }
}

/**
 * Parses a version written the way it appears in the URL: a `v` and a number (`v1`, `v2`).
 *
 * Why not the default: [SemanticApiVersionParser] skips every leading non-digit before it parses,
 * so `V1`, `1` and `x1` all read as version 1.0.0 and would reach the `v1` handlers under a path
 * (`/api/V1/tenant`) that the rate-limit rules and security matchers for `/api/v1/...` do not
 * name. Anything but `v` and a number without a leading zero (`v01` would read as 1 too) is an
 * [InvalidApiVersionException], which the central
 * handler answers as `400 unsupported_api_version`. The number is then compared by
 * [SemanticApiVersionParser], so ordering stays the framework's.
 */
class PrefixedApiVersionParser : ApiVersionParser<SemanticApiVersionParser.Version> {
    private val delegate = SemanticApiVersionParser()

    /** Parses [version], which must be `v` followed by a number with no leading zero. */
    override fun parseVersion(version: String): SemanticApiVersionParser.Version {
        if (!VERSION_FORMAT.matches(version)) {
            throw InvalidApiVersionException(version)
        }
        return delegate.parseVersion(version.substring(1))
    }

    private companion object {
        val VERSION_FORMAT = Regex("^v[1-9]\\d*$")
    }
}
