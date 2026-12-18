package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.math.BigDecimal

/**
 * The value rule of every storage type (#506, ADR 0060 D5): [check] judges a parsed JSON value
 * against its key's definition and returns the canonical JSON text it is stored as. Every refusal
 * is [RegulatoryParameterErrors.VALUE_INVALID] with a detail that names the key and the rule, never
 * the submitted value (decision J). The decimal types are in [DecimalValueRules], the money type in
 * [MoneyRules] and the code and set types in [CodeValueRules].
 */
object ParameterValueRules {
    /**
     * Checks [value] against [definition]. An accepted value carries its canonical JSON text; a
     * refused one carries the named code and a detail such as `"<key> must be a JSON boolean."`.
     */
    fun check(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): ValueCheck {
        val canonical = canonicalValue(definition, value)
        return if (canonical != null) {
            ValueCheck.Accepted(canonical)
        } else {
            ValueCheck.Refused(
                RegulatoryParameterErrors.VALUE_INVALID,
                "${definition.key} must be ${describe(definition)}.",
            )
        }
    }

    /*
     * Both dispatches are exhaustive over [RegulatoryParameterValueType] with no `else`, so a new
     * storage type fails to compile here instead of being judged by another type's rule. Each
     * entry groups only types that share one rule.
     */
    private fun canonicalValue(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? =
        when (definition.valueType) {
            RegulatoryParameterValueType.BOOLEAN -> boolean(value)

            RegulatoryParameterValueType.INTEGER -> integer(definition, value)

            RegulatoryParameterValueType.DECIMAL,
            RegulatoryParameterValueType.PERCENT,
            -> DecimalValueRules.canonical(definition, value)

            RegulatoryParameterValueType.MONEY -> MoneyRules.canonical(definition, value)

            RegulatoryParameterValueType.MONTH_DAY -> CodeValueRules.monthDay(value)

            RegulatoryParameterValueType.LANGUAGE,
            RegulatoryParameterValueType.LANGUAGE_LIST,
            -> IdentifierRules.languages(definition, value)

            RegulatoryParameterValueType.CURRENCY -> IdentifierRules.currency(value)

            RegulatoryParameterValueType.TIMEZONE -> IdentifierRules.timezone(value)

            RegulatoryParameterValueType.ENUM -> EnumValueRules.canonical(definition, value)
        }

    private fun describe(definition: RegulatoryParameterDefinition): String =
        when (definition.valueType) {
            RegulatoryParameterValueType.BOOLEAN -> {
                "a JSON boolean"
            }

            RegulatoryParameterValueType.INTEGER -> {
                "a whole JSON number" + boundsText(definition.minimum, definition.maximum)
            }

            RegulatoryParameterValueType.DECIMAL,
            RegulatoryParameterValueType.PERCENT,
            -> {
                DecimalValueRules.describe(definition)
            }

            RegulatoryParameterValueType.MONEY -> {
                MoneyRules.describe(definition)
            }

            RegulatoryParameterValueType.MONTH_DAY -> {
                CodeValueRules.MONTH_DAY_DESCRIPTION
            }

            RegulatoryParameterValueType.LANGUAGE,
            RegulatoryParameterValueType.LANGUAGE_LIST,
            -> {
                IdentifierRules.describeLanguages(definition)
            }

            RegulatoryParameterValueType.CURRENCY -> {
                "an ISO 4217 code of a currency with minor units"
            }

            RegulatoryParameterValueType.TIMEZONE -> {
                "an IANA time zone identifier"
            }

            RegulatoryParameterValueType.ENUM -> {
                EnumValueRules.describe(definition)
            }
        }

    private fun boolean(value: JsonNode): String? =
        if (value.isBoolean) canonicalNode(value) else null

    private fun integer(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? {
        if (!value.isIntegralNumber) return null
        val number = BigDecimal(value.bigIntegerValue())
        return if (withinBounds(number, definition.minimum, definition.maximum)) {
            canonicalNode(value)
        } else {
            null
        }
    }

    /** Whether [number] lies in the inclusive range; an absent bound is open. */
    internal fun withinBounds(
        number: BigDecimal,
        minimum: BigDecimal?,
        maximum: BigDecimal?,
    ): Boolean = (minimum == null || number >= minimum) && (maximum == null || number <= maximum)

    /** The bounds as a refusal names them, empty when neither is set. */
    internal fun boundsText(
        minimum: BigDecimal?,
        maximum: BigDecimal?,
    ): String =
        when {
            minimum != null && maximum != null -> {
                " from ${minimum.toPlainString()} to ${maximum.toPlainString()} inclusive"
            }

            minimum != null -> {
                " of at least ${minimum.toPlainString()}"
            }

            maximum != null -> {
                " of at most ${maximum.toPlainString()}"
            }

            else -> {
                ""
            }
        }
}
