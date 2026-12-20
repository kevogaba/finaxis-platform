package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterDefinition.Companion.KEY_PATTERN
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses

/**
 * A whole version's check (#506, ADR 0060 D5 and W1): the accepted [parameters], sorted by key, and
 * every [violations] found, sorted by key (null first), then code, then detail. [parameters] is
 * empty whenever [violations] is not, so a caller can never persist a partly valid set.
 */
data class VersionCheck(
    /** The accepted parameters, sorted by key; empty when any violation was found. */
    val parameters: List<ValidatedParameter>,
    /** Every refusal found, sorted by key then code then detail. */
    val violations: List<ParameterViolation>,
) {
    /**
     * The parameters, or throws [com.finaxis.platform.common.application.InvalidOperationException]
     * for the first violation, its detail naming how many more there are (#506 decision G).
     */
    fun requireValid(): List<ValidatedParameter> {
        violations.requireNone()
        return parameters
    }
}

/**
 * The set-level rules of a version (#506, decision G): a key given twice, the keys a licence class
 * requires and the cross-key rules. Every parameter is judged first, by the caller's [judge], so a
 * set-level rule never reads a value that failed its own check.
 */
internal object ParameterSetRules {
    private const val DUPLICATE_DETAIL = "The parameter is given more than once in this version."

    private val ORDER: Comparator<ParameterViolation> =
        compareBy<ParameterViolation, String?>(nullsFirst<String>()) { it.parameterKey }
            .thenBy { it.code }
            .thenBy { it.detail }

    /**
     * Checks [parameters] for [licenceClass] against [definitions]: judges each with [judge], then
     * the duplicates, the required keys and the cross-key rules. A key that is present but refused
     * still counts as given, so it is not also reported as missing.
     */
    fun check(
        licenceClass: String,
        parameters: List<ProposedParameter>,
        definitions: List<RegulatoryParameterDefinition>,
        judge: (ProposedParameter) -> ParameterCheck,
    ): VersionCheck {
        val checks = parameters.map(judge)
        val submittedKeys = parameters.map { it.parameterKey }.toSet()
        val accepted = checks.mapNotNull { it.parameter }
        val violations =
            checks.flatMap { it.violations } +
                duplicates(parameters) +
                missing(licenceClass, submittedKeys, definitions) +
                ParameterCrossKeyRules.violations(accepted, submittedKeys)
        return if (violations.isEmpty()) {
            VersionCheck(accepted.sortedBy { it.parameterKey }, emptyList())
        } else {
            VersionCheck(emptyList(), violations.sortedWith(ORDER))
        }
    }

    private fun duplicates(parameters: List<ProposedParameter>): List<ParameterViolation> =
        parameters
            .groupingBy { it.parameterKey }
            .eachCount()
            .filterValues { it > 1 }
            .keys
            .sorted()
            .map { key ->
                ParameterViolation(
                    parameterKey = key.takeIf { KEY_PATTERN.matches(it) },
                    code = RegulatoryParameterErrors.KEY_DUPLICATE,
                    detail = DUPLICATE_DETAIL,
                )
            }

    /**
     * The definitions the class requires and the version does not carry. A key required for every
     * known class is required for an unknown one too; nothing else is (decision D2 makes classes
     * data, so an unknown class is not refused for a key only a known class needs).
     */
    private fun missing(
        licenceClass: String,
        submittedKeys: Set<String>,
        definitions: List<RegulatoryParameterDefinition>,
    ): List<ParameterViolation> =
        definitions
            .filter { isRequired(licenceClass, it) && it.key !in submittedKeys }
            .map { definition ->
                ParameterViolation(
                    parameterKey = definition.key,
                    code = RegulatoryParameterErrors.REQUIRED_MISSING,
                    detail = requiredDetail(licenceClass, definition.key),
                )
            }

    private fun isRequired(
        licenceClass: String,
        definition: RegulatoryParameterDefinition,
    ): Boolean =
        licenceClass in definition.requiredFor ||
            definition.requiredFor.containsAll(RegulatoryLicenceClasses.ALL)

    /** The class is named only when the catalogue knows it; a submitted text is never echoed. */
    private fun requiredDetail(
        licenceClass: String,
        key: String,
    ): String =
        if (licenceClass in RegulatoryLicenceClasses.ALL) {
            "$key is required for licence class $licenceClass."
        } else {
            "$key is required for every licence class."
        }
}
