package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.math.BigDecimal

/**
 * One key of the regulatory parameter catalogue (#506, ADR 0060 D5): its storage type, unit,
 * owning epic, the citation forms it accepts and its validation bounds. [minimum] and [maximum]
 * apply to the numeric types only; [allowedValues] to [RegulatoryParameterValueType.ENUM] only, in
 * the order that is also the canonical order of a list. [minimumItems] and [maximumItems] bound a
 * [RegulatoryParameterValueType.LANGUAGE_LIST] and a list [RegulatoryParameterValueType.ENUM], and
 * stay at their 1 and 1 default on any other definition.
 *
 * Construction refuses an inconsistent shape, so a definition the catalogue builds is one every
 * rule can apply.
 */
data class RegulatoryParameterDefinition(
    val key: String,
    val valueType: RegulatoryParameterValueType,
    val unit: String,
    val owningEpic: String,
    val description: String,
    val citationForms: Set<CitationForm>,
    val requiredFor: Set<String> = emptySet(),
    val minimum: BigDecimal? = null,
    val maximum: BigDecimal? = null,
    val allowedValues: List<String> = emptyList(),
    val list: Boolean = false,
    val minimumItems: Int = 1,
    val maximumItems: Int = 1,
) {
    init {
        require(KEY_PATTERN.matches(key)) { "A parameter key is lower-case snake case." }
        require(EPIC_PATTERN.matches(owningEpic)) { "An owning epic is E0 to E9." }
        require(citationForms.isNotEmpty()) { "A parameter accepts at least one citation form." }
        require((valueType == RegulatoryParameterValueType.ENUM) == allowedValues.isNotEmpty()) {
            "Only an ENUM parameter names allowed values."
        }
        require(allowedValues.distinct().size == allowedValues.size) {
            "Allowed values are distinct."
        }
        require(!list || valueType == RegulatoryParameterValueType.ENUM) {
            "Only an ENUM parameter is a list of members."
        }
        require(0 <= minimumItems && minimumItems <= maximumItems) {
            "The item bounds are 0 <= minimum <= maximum."
        }
        require(
            list || valueType == RegulatoryParameterValueType.LANGUAGE_LIST ||
                (minimumItems == 1 && maximumItems == 1),
        ) { "Only a list parameter takes item bounds." }
        require(
            (minimum == null && maximum == null) || valueType in BOUNDED_TYPES,
        ) { "Only a numeric parameter takes bounds." }
        require(minimum == null || maximum == null || minimum <= maximum) {
            "The bounds are minimum <= maximum."
        }
    }

    /** The shape constants every definition is checked against. */
    companion object {
        /** The shape every parameter key takes: lower-case snake case, 2 to 64 characters. */
        internal val KEY_PATTERN = Regex("[a-z][a-z0-9_]{1,63}")
        private val EPIC_PATTERN = Regex("E[0-9]")
        private val BOUNDED_TYPES =
            setOf(
                RegulatoryParameterValueType.INTEGER,
                RegulatoryParameterValueType.DECIMAL,
                RegulatoryParameterValueType.PERCENT,
                RegulatoryParameterValueType.MONEY,
            )
    }
}

/**
 * The outcome of checking one value against its definition (#506). An accepted value carries the
 * canonical JSON text it is stored as; a refused one carries a named code and a detail that names
 * the key and the rule, never the submitted value (#506 decision J).
 */
sealed interface ValueCheck {
    /** The value passed, as canonical JSON text. */
    data class Accepted(
        val canonicalJson: String,
    ) : ValueCheck

    /** The value was refused under [code], explained by [detail]. */
    data class Refused(
        val code: String,
        val detail: String,
    ) : ValueCheck
}
