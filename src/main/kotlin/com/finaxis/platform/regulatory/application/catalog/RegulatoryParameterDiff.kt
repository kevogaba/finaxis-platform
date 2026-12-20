package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType

/** How a key differs between two versions. */
enum class ParameterChangeKind {
    /** The key is in the later version only. */
    ADDED,

    /** The key is in the earlier version only. */
    REMOVED,

    /** The key is in both versions and its type, canonical value or citation differs. */
    CHANGED,
}

/**
 * One key's side in a diff: everything a version's content digest covers for the key (#506
 * decision H). [canonicalValueJson] is the canonical text, so two sides compare by value.
 */
data class CitedValue(
    /** The storage type of the value. */
    val valueType: RegulatoryParameterValueType,
    /** The value in canonical JSON text. */
    val canonicalValueJson: String,
    /** The citation that sources the value. */
    val sourceCitation: String,
)

/**
 * One key that differs between two versions (#506). [before] is null exactly for ADDED and [after]
 * exactly for REMOVED; a CHANGED difference carries both sides.
 */
data class ParameterDifference(
    /** The catalogue key. */
    val parameterKey: String,
    /** Whether the key was added, removed or changed. */
    val kind: ParameterChangeKind,
    /** The key's value in the earlier version, or null when it was added. */
    val before: CitedValue?,
    /** The key's value in the later version, or null when it was removed. */
    val after: CitedValue?,
)

/**
 * The key-by-key diff of two versions' parameter sets (#506, ADR 0060 D5 and the ERD's "Writing a
 * change row"). A key differs when its type, canonical value or citation differs (decision H); an
 * unchanged key is left out. Results are sorted by key in the natural order of the key text, and
 * the result depends only on the two sets, never on the order the caller gives their members.
 *
 * Its consumer is #509, which records each difference as one configuration-change row
 * (`column_affected` = the key; ADDED, REMOVED and CHANGED map to `ColumnChange.added`, `deleted`
 * and `modified`). That mapping is #509's, not built here. Values appear only in the structured
 * result, never in an error message.
 */
object RegulatoryParameterDiff {
    private const val DUPLICATE_KEY = "A version holds a parameter key twice."

    /**
     * Compares [before] and [after] key by key. A key given twice on one side is refused with an
     * [IllegalArgumentException] whose message names no key (a revision's keys are unique,
     * `uq_regulatory_parameter_key`). Values are compared as given: the diff trusts its caller to
     * pass catalogue output (a [ValidatedParameter] from `RegulatoryParameterCatalog.check`) and
     * does not canonicalise it again; [ofStored] is the path that canonicalises.
     */
    fun between(
        before: List<ValidatedParameter>,
        after: List<ValidatedParameter>,
    ): List<ParameterDifference> {
        val beforeByKey = indexByKey(before.map { it.parameterKey to it.toCited() })
        val afterByKey = indexByKey(after.map { it.parameterKey to it.toCited() })
        return (beforeByKey.keys + afterByKey.keys)
            .sorted()
            .mapNotNull { key -> differenceOf(key, beforeByKey[key], afterByKey[key]) }
    }

    /**
     * [between] over stored rows. Each row's `jsonb` text is re-canonicalised first, because the
     * database re-spaces and reorders object keys, so a stored value compares equal to the
     * canonical form it was written from. A row whose stored text is not valid JSON throws an
     * [IllegalArgumentException] (an invariant break, deliberately untyped), with a message that
     * names no part of the text.
     */
    fun ofStored(
        before: List<RegulatoryParameter>,
        after: List<RegulatoryParameter>,
    ): List<ParameterDifference> =
        between(before.map { it.toValidated() }, after.map { it.toValidated() })

    private fun indexByKey(entries: List<Pair<String, CitedValue>>): Map<String, CitedValue> {
        val out = sortedMapOf<String, CitedValue>()
        for ((key, value) in entries) {
            require(!out.containsKey(key)) { DUPLICATE_KEY }
            out[key] = value
        }
        return out
    }

    private fun differenceOf(
        key: String,
        before: CitedValue?,
        after: CitedValue?,
    ): ParameterDifference? =
        when {
            before == null -> ParameterDifference(key, ParameterChangeKind.ADDED, null, after)
            after == null -> ParameterDifference(key, ParameterChangeKind.REMOVED, before, null)
            before == after -> null
            else -> ParameterDifference(key, ParameterChangeKind.CHANGED, before, after)
        }

    private fun ValidatedParameter.toCited() =
        CitedValue(valueType, canonicalValueJson, sourceCitation)

    private fun RegulatoryParameter.toValidated() =
        ValidatedParameter(
            parameterKey = parameterKey,
            valueType = valueType,
            canonicalValueJson = CanonicalJson.canonicalizeStored(valueJson),
            sourceCitation = sourceCitation,
        )
}
