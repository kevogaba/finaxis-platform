package com.finaxis.platform.common.web.api

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Every `code` of an `application/problem+json` body is lower snake case, with dots for a module
 * prefix (`accounting.gl_account_not_found`), so a client matches one convention. The scan reads
 * the production sources for the ways a code is written: the `code` argument, the argument after
 * an `HttpStatus` in a problem call, the first argument of an application exception, and a
 * module-prefixed (`accounting.`, `lifecycle.`) literal, which is how the domain codes are
 * declared.
 */
class ProblemCodeNamingTests {
    private val convention = ApiProblemFactory.CODE_CONVENTION

    private val literals =
        listOf(
            Regex("""\bcode = "([^"]+)""""),
            Regex("""HttpStatus\.[A-Z_]+,\s*"([^"]+)""""),
            Regex(""""((?:accounting|lifecycle)\.[A-Za-z0-9_.]+)""""),
            // An exception's positional code: the first literal of any `...Exception("...")` that
            // holds no space (a message does), whichever application exception it is.
            Regex("""\w+Exception\(\s*(?:code = )?"([^"\s]+)""""),
        )

    private val constants = Regex("""\bconst val (\w+)(?:\s*:\s*String)?\s*=\s*"([^"]*)"""")
    private val constantUse =
        Regex("""(?:\bcode = |\w+Exception\(\s*(?:code = )?)([A-Z][A-Z0-9_]+)\b""")

    private fun sources(): List<Path> =
        listOf("src/main/kotlin", "src/main/java").flatMap { root ->
            Files
                .walk(Path.of(root))
                .use { paths ->
                    paths.filter { it.extension == "kt" || it.extension == "java" }.toList()
                }
        }

    @Test
    fun `every problem code the application writes is lower snake case`() {
        val texts = sources().map { it.readText() to it.fileName.toString() }
        val declared =
            texts
                .flatMap { (text, _) ->
                    constants.findAll(text).map { it.groupValues[1] to it.groupValues[2] }
                }.toMap()
        val viaLiteral =
            texts.flatMap { (text, _) ->
                literals.flatMap { rule -> rule.findAll(text).map { it.groupValues[1] } }
            }
        val viaConstant =
            texts.flatMap { (text, _) ->
                constantUse
                    .findAll(text)
                    .mapNotNull { declared[it.groupValues[1]] }
                    // a constant holding a sentence is a message handed to a non-problem exception
                    .filterNot { value -> value.any(Char::isWhitespace) }
            }
        // A constant in a file that exists to hold problem codes is a code, used or not.
        val inCodeFiles =
            texts
                .filter { (_, name) ->
                    name.contains("ErrorCodes") || name == "ApplicationErrors.kt"
                }.flatMap { (text, _) -> constants.findAll(text).map { it.groupValues[2] } }
                .filterNot { it.any(Char::isWhitespace) }
        val found = (viaLiteral + viaConstant + inCodeFiles).toSet()

        assertThat(found).describedAs("codes found by the scan").hasSizeGreaterThan(150)
        assertThat(found.filterNot { convention.matches(it) }).isEmpty()
    }
}
