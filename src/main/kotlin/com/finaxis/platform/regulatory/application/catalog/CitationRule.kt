package com.finaxis.platform.regulatory.application.catalog

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/**
 * The two forms a source citation takes (ADR 0060 Q3, decision E). An [INSTRUMENT] cites a
 * primary text (`GN 675 of 2019, reg 46(1)`); a [DECISION] cites an owner or architecture
 * decision (`ADR 0060 W7`, `ADR 0061 A5`, `owner decision 17-12-2026`). Only those two ADRs
 * name decisions a value may cite (#521).
 */
enum class CitationForm {
    /** A primary legal text. */
    INSTRUMENT,

    /** A recorded owner or architecture decision. */
    DECISION,
}

/**
 * The citation rule every parameter passes (#506, ADR 0060 Q3): a citation is non-blank, at most
 * 500 characters, and of a form its key accepts. A prudential value is therefore never cited to
 * an owner decision.
 */
object CitationRule {
    /** The longest citation the schema accepts, in code points. */
    const val MAXIMUM_LENGTH = 500

    private val claimsDecision =
        Regex("""\bowner\s+decision\b|\bADR[\s-]*\d{1,4}\b""", RegexOption.IGNORE_CASE)
    private val adrDecision = Regex("""^ADR (0060 [DWQ]|0061 [DWAB])[0-9]{1,2}\b""")
    private val ownerDecision = Regex("""^owner decision (\d{2}-\d{2}-\d{4})\b""")
    private val dayMonthYear: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(ResolverStyle.STRICT)

    /**
     * The form of a non-blank [citation]: a [CitationForm.DECISION] when it mentions an owner
     * decision or an ADR number anywhere, case-insensitively, even when it is not a valid decision
     * citation; otherwise an [CitationForm.INSTRUMENT]. Null when [citation] is blank.
     */
    fun formOf(citation: String): CitationForm? {
        val trimmed = citation.trim()
        if (trimmed.isEmpty()) return null
        return if (claimsDecision.containsMatchIn(trimmed)) {
            CitationForm.DECISION
        } else {
            CitationForm.INSTRUMENT
        }
    }

    /**
     * Returns the violation for a [citation] of [parameterKey] that is missing, longer than
     * [MAXIMUM_LENGTH] code points, holds a NUL character (PostgreSQL text cannot store one), a
     * decision that is not in a strict decision form, or of a form outside [accepted]; null when
     * it passes. The length is judged before the form, which is the cheaper test.
     */
    fun check(
        parameterKey: String,
        citation: String,
        accepted: Set<CitationForm>,
    ): ParameterViolation? =
        when {
            citation.trim().isEmpty() -> {
                ParameterViolation(
                    parameterKey,
                    RegulatoryParameterErrors.CITATION_MISSING,
                    "Parameter $parameterKey has no source citation.",
                )
            }

            citation.codePointCount(0, citation.length) > MAXIMUM_LENGTH -> {
                ParameterViolation(
                    parameterKey,
                    RegulatoryParameterErrors.CITATION_TOO_LONG,
                    "The citation of parameter $parameterKey is longer than " +
                        "$MAXIMUM_LENGTH characters.",
                )
            }

            citation.contains('\u0000') -> {
                ParameterViolation(
                    parameterKey,
                    RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED,
                    "The citation of parameter $parameterKey contains a character that is not " +
                        "allowed.",
                )
            }

            else -> {
                formViolation(parameterKey, citation, accepted)
            }
        }

    /** The form violation of a non-blank [citation], or null when its form is accepted. */
    private fun formViolation(
        parameterKey: String,
        citation: String,
        accepted: Set<CitationForm>,
    ): ParameterViolation? {
        // Non-blank here: check refused a blank citation first.
        val form = formOf(citation) ?: return null
        return when {
            form == CitationForm.DECISION && !isStrictDecision(citation.trim()) -> {
                ParameterViolation(
                    parameterKey,
                    RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED,
                    "The citation of parameter $parameterKey is not a valid decision citation.",
                )
            }

            form !in accepted -> {
                ParameterViolation(
                    parameterKey,
                    RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED,
                    "Parameter $parameterKey does not accept a ${form.name.lowercase()} citation.",
                )
            }

            else -> {
                null
            }
        }
    }

    private fun isStrictDecision(trimmed: String): Boolean {
        if (adrDecision.containsMatchIn(trimmed)) return true
        val match = ownerDecision.find(trimmed) ?: return false
        return try {
            LocalDate.parse(match.groupValues[1], dayMonthYear)
            true
        } catch (_: DateTimeParseException) {
            false
        }
    }
}
