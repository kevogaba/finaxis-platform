package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.common.application.InvalidOperationException

/**
 * The named refusals of the regulatory parameter catalogue (#506, ADR 0060 D5 to D7). Each code is
 * stable so a client can act on it; a detail names the parameter key and the rule, never the
 * submitted value (decision J).
 */
object RegulatoryParameterErrors {
    /** A key the catalogue does not define. */
    const val KEY_UNKNOWN = "regulatory.parameter_key_unknown"

    /** A declared value type other than the catalogue's. */
    const val VALUE_TYPE_MISMATCH = "regulatory.parameter_value_type_mismatch"

    /** A value that is malformed, out of bounds or not canonical for its type. */
    const val VALUE_INVALID = "regulatory.parameter_value_invalid"

    /** A band table that is not contiguous, non-decreasing or open-ended in its final band. */
    const val BAND_TABLE_INVALID = "regulatory.parameter_band_table_invalid"

    /** A parameter with no source citation. */
    const val CITATION_MISSING = "regulatory.parameter_citation_missing"

    /** A citation longer than the 500 characters the schema allows. */
    const val CITATION_TOO_LONG = "regulatory.parameter_citation_too_long"

    /** A citation of a form the key does not accept (an owner decision for a prudential ratio). */
    const val CITATION_FORM_NOT_ALLOWED = "regulatory.parameter_citation_form_not_allowed"

    /** The same key given twice in one version. */
    const val KEY_DUPLICATE = "regulatory.parameter_key_duplicate"

    /** A key the licence class requires and the version does not carry. */
    const val REQUIRED_MISSING = "regulatory.parameter_required_missing"

    /** Two parameters of one version that contradict each other. */
    const val INCONSISTENT = "regulatory.parameters_inconsistent"
}

/**
 * One refusal found while checking a parameter or a version. [parameterKey] is null only for a
 * set-level rule that names no single key.
 */
data class ParameterViolation(
    val parameterKey: String?,
    val code: String,
    val detail: String,
)

/**
 * Throws [InvalidOperationException] for the first violation's code, with its detail and the count
 * of the rest, unless this list is empty. The list is already sorted, so the choice is stable.
 */
fun List<ParameterViolation>.requireNone() {
    val first = firstOrNull() ?: return
    val rest = size - 1
    val detail = if (rest == 0) first.detail else "${first.detail} (and $rest more)"
    throw InvalidOperationException(code = first.code, safeDetail = detail)
}
