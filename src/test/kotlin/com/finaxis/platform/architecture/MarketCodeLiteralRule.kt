package com.finaxis.platform.architecture

import java.io.File
import java.util.Locale

/**
 * The source rule behind ADR 0060 D6 and W3 step 6: no code outside `regulatory` names a market.
 *
 * ArchUnit cannot see this. A `const val` is inlined and an `ldc` constant is no dependency, so a
 * country comparison such as `countryCode == "TZ"` reaches the bytecode as a string and nothing
 * else. The rule reads the source instead. It takes the string literals of each `.kt` and `.java`
 * file ([KotlinSourceText], so comments are not literals) and reports one whose text is an ISO
 * 3166-1 alpha-2 country code, has the pack-code shape, or starts with a country code and a hyphen
 * (`"KE-"`, a prefix test on a pack code). An OpenAPI `example = "KE"` is exempt.
 *
 * **A legitimate literal that trips it.** A two-letter literal that is an ISO code (`"ID"`, `"IN"`,
 * `"NO"`, `"US"`, `"AM"`, `"PM"`, `"IT"`, `"TO"`, ...) or a prefix such as `"NO-"` fails the build
 * when it means something else, such as an SQL keyword, a time marker or a unit. Do not add an
 * exemption first. Either build the value without a literal that is a code (a constant assembled
 * from parts, or one defined in `regulatory` and read from there). When neither fits, add a
 * narrowly reasoned, commented exemption that names the file and the literal. This object has no
 * such list yet, so adding the first one is a reviewed change to this rule.
 *
 * **Known blind spots (accepted residuals of a lexical rule).** It does not see:
 * - lowercase codes (`"ke"`, `equals("ke", ignoreCase = true)`);
 * - enum constants (`Market.KE`) or any name that is not a string;
 * - template-built codes (`"$cc-SASRA-DT"` reaches the rule as `$X-SASRA-DT`, which is not a code);
 * - escapes (`"\u004BE"`) and character arrays (`charArrayOf('K', 'E')`);
 * - a market read from configuration (`application*.yaml` is not scanned);
 * - an assignment to a variable or a named argument called `example`, because the exemption only
 *   looks at the text before the literal (`val example = "KE"` is exempt).
 * The ERD's "As built (#510)" section lists the same residuals.
 */
internal object MarketCodeLiteralRule {
    private val packCodeShape = Regex("^[A-Z]{2}-[A-Z][A-Z0-9]{1,15}-[A-Z][A-Z0-9]{1,15}$")
    private val schemaExample = Regex("example\\s*=\\s*$")
    private val countryCodes: Set<String> = Locale.getISOCountries().toSet()

    /** "<path>:<line> <literal>" for each finding in [source]. */
    fun violationsIn(
        path: String,
        source: String,
    ): List<String> {
        val normalised = normalise(path)
        val code = KotlinSourceText.codeOnly(source)
        return KotlinSourceText
            .stringLiterals(source)
            .filter { isMarketCode(it.text) }
            .filterNot { schemaExample.containsMatchIn(code.substring(0, it.start)) }
            .map { "$normalised:${KotlinSourceText.lineOf(source, it.start)} ${it.text}" }
    }

    /**
     * Every finding in the `.kt` and `.java` files under [roots], skipping paths that contain
     * [excludedPathFragment] (when it is not `null`).
     */
    fun violationsUnder(
        roots: List<File>,
        excludedPathFragment: String?,
    ): List<String> =
        sourcesUnder(roots, excludedPathFragment).flatMap { file ->
            violationsIn(normalise(file.path), file.readText())
        }

    /** The `.kt` and `.java` files under [roots] that [violationsUnder] scans. */
    fun sourcesUnder(
        roots: List<File>,
        excludedPathFragment: String?,
    ): List<File> =
        roots
            .flatMap { root -> root.walkTopDown().filter { it.isFile }.toList() }
            .filter { it.extension in SOURCE_EXTENSIONS }
            .filterNot { file ->
                excludedPathFragment != null && normalise(file.path).contains(excludedPathFragment)
            }.sortedBy { normalise(it.path) }

    private fun isMarketCode(text: String): Boolean =
        text in countryCodes || packCodeShape.matches(text) || countryPrefixed(text)

    /** A country code followed by a hyphen, the start of a pack code (`"KE-"`). */
    private fun countryPrefixed(text: String): Boolean =
        text.length >= 3 && text[2] == '-' && text.substring(0, 2) in countryCodes

    private fun normalise(path: String): String = path.replace('\\', '/')

    private val SOURCE_EXTENSIONS = setOf("kt", "java")
}
