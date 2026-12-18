package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.time.ZoneId
import java.util.Currency
import java.util.Locale

/**
 * The identifier rules (#506 decision I): a two-letter ISO 639 language, a list of them,
 * an ISO 4217 currency with minor units and an IANA time zone. Each accepts only an identifier from
 * the platform's own closed registry, never free text, and returns the text it is stored as.
 */
internal object IdentifierRules {
    private val CURRENCY_CODE = Regex("[A-Z]{3}")
    private val LANGUAGE_CODE = Regex("[a-z]{2}")
    private val LANGUAGES: Set<String> = Locale.getISOLanguages().toSet()
    private val ZONE_IDS: Set<String> = ZoneId.getAvailableZoneIds()

    /** The canonical text of a LANGUAGE value, or null when it is refused. */
    fun language(value: JsonNode): String? =
        value.textOrNull()?.takeIf(::isLanguage)?.let { quotedText(it) }

    /** The canonical text of a LANGUAGE or LANGUAGE_LIST value, judged by the key's type. */
    fun languages(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? =
        if (definition.valueType == RegulatoryParameterValueType.LANGUAGE_LIST) {
            languageList(definition, value)
        } else {
            language(value)
        }

    /** The refusal text of a LANGUAGE or LANGUAGE_LIST key. */
    fun describeLanguages(definition: RegulatoryParameterDefinition): String =
        if (definition.valueType == RegulatoryParameterValueType.LANGUAGE_LIST) {
            "an array of ${definition.minimumItems} to ${definition.maximumItems} distinct " +
                "ISO 639 two-letter language codes in lower case"
        } else {
            "an ISO 639 two-letter language code in lower case"
        }

    /** The canonical text of a LANGUAGE_LIST value: distinct codes in their given order. */
    fun languageList(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? {
        val codes = value.textItems() ?: return null
        val valid =
            codes.size in definition.minimumItems..definition.maximumItems &&
                codes.distinct().size == codes.size &&
                codes.all(::isLanguage)
        return if (valid) arrayOfText(codes) else null
    }

    /**
     * The canonical text of a CURRENCY value, or null when it is refused. `java.util.Currency`
     * also accepts withdrawn ISO 4217 codes (for example HRK), so one may be accepted here; that
     * is an open item (ERD open item 6), not a check this rule makes.
     */
    fun currency(value: JsonNode): String? =
        value.textOrNull()?.takeIf { currencyMinorDigits(it) != null }?.let { quotedText(it) }

    /** The canonical text of a TIMEZONE value, or null when it is refused. */
    fun timezone(value: JsonNode): String? =
        value.textOrNull()?.takeIf { it in ZONE_IDS }?.let { quotedText(it) }

    /**
     * The minor-unit digits of ISO 4217 [code], or null when it is not a three-letter upper-case
     * code of a currency that has minor units.
     */
    fun currencyMinorDigits(code: String): Int? {
        if (!CURRENCY_CODE.matches(code)) return null
        return try {
            Currency.getInstance(code).defaultFractionDigits.takeIf { it >= 0 }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun isLanguage(code: String): Boolean = LANGUAGE_CODE.matches(code) && code in LANGUAGES
}
