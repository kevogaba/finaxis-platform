package com.finaxis.platform.regulatory.application.packs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.HexFormat

/**
 * The content digest of a pack version (the #509 plan, decision H; the ERD's `content_digest`
 * definition). It covers what the version says and nothing about its bookkeeping: the pack code,
 * the version number, the effective date and each parameter's key, canonical value, value type and
 * citation, sorted by key. The revision and the change summary are excluded because they are not
 * content. Recorded at submit and recomputed at approve, so a change to the content since
 * submission is detected.
 *
 * The digested text is the canonical form [CanonicalJson.write] writes, and the vectors in
 * `PackVersionDigestTests` pin it byte for byte, so any offline precomputation (the seeds of #511)
 * must reproduce it:
 * - the text is raw UTF-8: a non-ASCII character is written as itself, never as a `\uXXXX`
 *   escape. Jackson's default does this; Python's `json.dumps` escapes it unless it is given
 *   `ensure_ascii=False`, and the digests differ;
 * - only `"`, `\` and the control characters U+0000 to U+001F are escaped. A control character
 *   with no short form (`\b`, `\f`, `\n`, `\r`, `\t`) is written as `\u00XX` with UPPERCASE hex
 *   (`\u001F`), where Python writes lowercase;
 * - there is no Unicode normalisation: canonically equivalent strings digest differently;
 * - object keys are sorted in UTF-16 code-unit order, Kotlin's `String` order. Python's
 *   `sort_keys` sorts by code point, which agrees except for a supplementary character against
 *   U+E000 to U+FFFF;
 * - a decimal is its canonical text, never a float, and its scale is kept (`1.50` and `1.5` are
 *   different values here).
 *
 * So an offline precomputation must use `json.dumps(obj, sort_keys=True, separators=(',', ':'),
 * ensure_ascii=False)` and encode the result as UTF-8.
 */
object PackVersionDigest {
    private val ISO_DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    /**
     * Returns the lower-case hex SHA-256 of the canonical document of the version. [parameters]
     * may come in any order; a value is taken as its canonical JSON text, which the catalogue
     * has already validated.
     */
    fun of(
        packCode: String,
        versionNumber: Int,
        effectiveFrom: LocalDate,
        parameters: List<ValidatedParameter>,
    ): String {
        val factory = JsonNodeFactory.instance
        val document = factory.objectNode()
        document.put("effective_from", effectiveFrom.format(ISO_DATE))
        document.put("pack_code", packCode)
        document.put("version_number", versionNumber)
        val array = factory.arrayNode()
        parameters.sortedBy { it.parameterKey }.forEach { array.add(parameterNode(it)) }
        document.set<JsonNode>("parameters", array)
        val bytes = CanonicalJson.write(document).toByteArray(Charsets.UTF_8)
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private fun parameterNode(parameter: ValidatedParameter): ObjectNode {
        val node = JsonNodeFactory.instance.objectNode()
        node.put("key", parameter.parameterKey)
        node.put("source_citation", parameter.sourceCitation)
        node.set<JsonNode>(
            "value",
            checkNotNull(CanonicalJson.parseOrNull(parameter.canonicalValueJson)),
        )
        node.put("value_type", parameter.valueType.name)
        return node
    }
}
